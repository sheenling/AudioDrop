/*
   Copyright 2022-2024 mkckr0 <https://github.com/mkckr0>

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
*/

// macOS playback backend for AudioDrop's uplink lanes (phone microphone / phone output -> PC).
//
// Same contract as the Windows WASAPI renderer: write() is called by the uplink jitter thread
// with interleaved 16-bit PCM (48 kHz, cfg.channels = 1 or 2), queues into a bounded lock-free
// SPSC ring that drops its oldest data when full, and an AUHAL output unit pulls from it on
// CoreAudio's real-time thread at the device's own pace. AUHAL's client format is float32
// interleaved at the device's nominal rate with all of its output channels; a soxr resampler
// (preallocated, only when the device is not at the source rate) converts to that rate. No
// allocation and no mutex lock happens in the callback; oversized slices are processed in chunks.

#ifdef __APPLE__

#include "render_manager.hpp"

#include <AudioToolbox/AudioToolbox.h>
#include <AudioUnit/AudioUnit.h>
#include <CoreAudio/CoreAudio.h>
#include <CoreFoundation/CoreFoundation.h>
#include <Foundation/Foundation.h>

#include <spdlog/fmt/fmt.h>
#include <spdlog/spdlog.h>
#include <soxr.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace {

AudioDeviceID default_output_device()
{
    AudioObjectPropertyAddress addr { kAudioHardwarePropertyDefaultOutputDevice, kAudioObjectPropertyScopeGlobal,
                                      kAudioObjectPropertyElementMain };
    AudioDeviceID dev = kAudioObjectUnknown;
    UInt32 size = sizeof(dev);
    if (AudioObjectGetPropertyData(kAudioObjectSystemObject, &addr, 0, nullptr, &size, &dev) != noErr) {
        return kAudioObjectUnknown;
    }
    return dev;
}

/** Resolves a stored output endpoint id (device UID) or "default"/empty to a live AudioDeviceID. */
AudioDeviceID resolve_output_device(const std::string& endpoint_id)
{
    if (endpoint_id.empty() || endpoint_id == "default") {
        return default_output_device();
    }
    CFStringRef cf = CFStringCreateWithCString(kCFAllocatorDefault, endpoint_id.c_str(), kCFStringEncodingUTF8);
    if (!cf) {
        return kAudioObjectUnknown;
    }
    AudioDeviceID dev = kAudioObjectUnknown;
    AudioValueTranslation tr { &cf, sizeof(cf), &dev, sizeof(dev) };
    UInt32 size = sizeof(tr);
    AudioObjectPropertyAddress addr { kAudioHardwarePropertyTranslateUIDToDevice, kAudioObjectPropertyScopeGlobal,
                                      kAudioObjectPropertyElementMain };
    const OSStatus st = AudioObjectGetPropertyData(kAudioObjectSystemObject, &addr, 0, nullptr, &size, &tr);
    CFRelease(cf);
    return st == noErr ? dev : kAudioObjectUnknown;
}

double output_nominal_rate(AudioDeviceID dev)
{
    Float64 rate = 0.0;
    UInt32 size = sizeof(rate);
    AudioObjectPropertyAddress addr { kAudioDevicePropertyNominalSampleRate, kAudioObjectPropertyScopeGlobal,
                                      kAudioObjectPropertyElementMain };
    if (AudioObjectGetPropertyData(dev, &addr, 0, nullptr, &size, &rate) != noErr) {
        return 0.0;
    }
    return (double)rate;
}

int output_channel_count(AudioDeviceID dev)
{
    AudioObjectPropertyAddress addr { kAudioDevicePropertyStreamConfiguration, kAudioObjectPropertyScopeOutput,
                                      kAudioObjectPropertyElementMain };
    UInt32 size = 0;
    if (AudioObjectGetPropertyDataSize(dev, &addr, 0, nullptr, &size) != noErr || size == 0) {
        return 0;
    }
    std::vector<uint8_t> storage(size);
    auto* list = reinterpret_cast<AudioBufferList*>(storage.data());
    if (AudioObjectGetPropertyData(dev, &addr, 0, nullptr, &size, list) != noErr) {
        return 0;
    }
    int total = 0;
    for (UInt32 i = 0; i < list->mNumberBuffers; i++) {
        total += (int)list->mBuffers[i].mNumberChannels;
    }
    return total;
}

class render_manager_impl : public render_manager {
public:
    render_manager_impl() = default;
    ~render_manager_impl() override
    {
        close();
    }

    bool open(const config& cfg) override
    {
        close();

        if (cfg.channels != 1 && cfg.channels != 2) {
            set_error("unsupported channel count");
            return false;
        }
        if (cfg.bytes_per_sample != 0 && cfg.bytes_per_sample != 2) {
            set_error("unsupported sample size");
            return false;
        }
        _src_channels = cfg.channels;
        _src_rate = cfg.sample_rate > 0 ? cfg.sample_rate : 48000;
        clear_error();

        const bool is_default = cfg.device_id.empty() || cfg.device_id == "default";
        const AudioDeviceID dev = resolve_output_device(cfg.device_id);
        if (dev == kAudioObjectUnknown) {
            set_error(is_default ? "no default playback device is available"
                                 : "the selected playback device is no longer available");
            return false;
        }
        const double rate = output_nominal_rate(dev);
        const int dev_channels = output_channel_count(dev);
        if (rate <= 0.0 || dev_channels <= 0) {
            set_error("the playback device did not report a usable format");
            return false;
        }
        _dev_rate = (int)std::lround(rate);
        _dev_channels = dev_channels;

        // ---- lock-free SPSC ring buffer (200 ms of source PCM). The capture/playback callback
        // only touches atomic slots and indices; write() (jitter thread) may advance the read
        // index to drop the oldest frames when full. Slots are atomics so a concurrent overflow
        // drop can never race a realtime read (worst case is one glitched frame at overflow).
        const size_t ring_cap = (size_t)(_src_rate / 5);
        _ring_read.store(0, std::memory_order_relaxed);
        _ring_write.store(0, std::memory_order_relaxed);
        _ring = std::make_unique<std::atomic<int16_t>[]>(ring_cap * (size_t)_src_channels);
        for (size_t i = 0; i < ring_cap * (size_t)_src_channels; i++) {
            _ring[i].store(0, std::memory_order_relaxed);
        }
        _ring_cap_frames.store(ring_cap, std::memory_order_release);

        // ---- converter state (soxr only when the device is not already at the source rate)
        _resample = _dev_rate != _src_rate;
        if (_resample) {
            soxr_error_t err = nullptr;
            _soxr = soxr_create((double)_src_rate, rate, 2, &err, nullptr, nullptr, nullptr);
            if (!_soxr || err) {
                if (_soxr) {
                    soxr_delete(_soxr);
                    _soxr = nullptr;
                }
                set_error("the playback resampler could not be created");
                return false;
            }
        }
        // Upper bound for one callback chunk; MaximumFramesPerSlice below asks CoreAudio for
        // slices no larger than this. Larger callbacks are processed in multiple chunks by
        // render_callback(), so this is a scratch-buffer size, not a truncation limit.
        _max_out_frames = 4096;
        _out_cap_frames = _max_out_frames + 256;
        _in_cap_frames = (size_t)std::ceil((double)_max_out_frames * (double)_src_rate / rate) + 64;
        _in_buf.assign(_in_cap_frames * 2, 0.0f);
        _out_buf.assign(_out_cap_frames * 2, 0.0f);
        _pending_cap_frames = _out_cap_frames + _max_out_frames;
        _pending.assign(_pending_cap_frames * 2, 0.0f);
        _pending_frames = 0;

        // ---- AUHAL output unit
        AudioComponentDescription desc {};
        desc.componentType = kAudioUnitType_Output;
        desc.componentSubType = kAudioUnitSubType_HALOutput;
        desc.componentManufacturer = kAudioUnitManufacturer_Apple;
        AudioComponent comp = AudioComponentFindNext(nullptr, &desc);
        if (!comp) {
            set_error("the audio output component is not available");
            release_converter();
            return false;
        }
        AudioUnit unit = nullptr;
        OSStatus st = AudioComponentInstanceNew(comp, &unit);
        if (st != noErr || !unit) {
            set_error(fmt::format("the playback device could not be opened ({})", (int)st));
            release_converter();
            return false;
        }

        // Output on element 0, input (element 1) off: output-only AUHAL unit on the chosen device.
        UInt32 enable = 1;
        UInt32 disable = 0;
        st = AudioUnitSetProperty(unit, kAudioOutputUnitProperty_EnableIO, kAudioUnitScope_Output, 0, &enable,
                                  sizeof(enable));
        if (st == noErr) {
            st = AudioUnitSetProperty(unit, kAudioOutputUnitProperty_EnableIO, kAudioUnitScope_Input, 1, &disable,
                                      sizeof(disable));
        }
        if (st == noErr) {
            st = AudioUnitSetProperty(unit, kAudioOutputUnitProperty_CurrentDevice, kAudioUnitScope_Global, 0, &dev,
                                      sizeof(dev));
        }
        if (st != noErr) {
            AudioComponentInstanceDispose(unit);
            set_error(fmt::format("the playback device could not be opened ({})", (int)st));
            release_converter();
            return false;
        }

        // Client format of the output element: interleaved float32, device nominal rate, all output
        // channels (so AUHAL never has to map channels; we fill channels 0/1 and zero the rest).
        AudioStreamBasicDescription fmt {};
        fmt.mSampleRate = rate;
        fmt.mFormatID = kAudioFormatLinearPCM;
        fmt.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
        fmt.mBitsPerChannel = 32;
        fmt.mChannelsPerFrame = (UInt32)_dev_channels;
        fmt.mFramesPerPacket = 1;
        fmt.mBytesPerFrame = (UInt32)(4 * _dev_channels);
        fmt.mBytesPerPacket = fmt.mBytesPerFrame;
        st = AudioUnitSetProperty(unit, kAudioUnitProperty_StreamFormat, kAudioUnitScope_Input, 0, &fmt, sizeof(fmt));
        if (st != noErr) {
            AudioComponentInstanceDispose(unit);
            set_error(fmt::format("the playback device refused the stream format ({})", (int)st));
            release_converter();
            return false;
        }

        UInt32 max_frames = (UInt32)_max_out_frames;
        const OSStatus mfst = AudioUnitSetProperty(unit, kAudioUnitProperty_MaximumFramesPerSlice,
                                                   kAudioUnitScope_Global, 0, &max_frames, sizeof(max_frames));
        if (mfst != noErr) {
            // Not fatal: render_callback() chunks any larger slice instead of truncating it.
            spdlog::warn("could not set playback MaximumFramesPerSlice ({}); callbacks will be chunked",
                         (int)mfst);
        }

        AURenderCallbackStruct cb {};
        cb.inputProc = &render_manager_impl::render_callback;
        cb.inputProcRefCon = this;
        st = AudioUnitSetProperty(unit, kAudioUnitProperty_SetRenderCallback, kAudioUnitScope_Input, 0, &cb, sizeof(cb));
        if (st != noErr) {
            AudioComponentInstanceDispose(unit);
            set_error(fmt::format("the playback callback could not be installed ({})", (int)st));
            release_converter();
            return false;
        }

        st = AudioUnitInitialize(unit);
        if (st != noErr) {
            AudioComponentInstanceDispose(unit);
            set_error(fmt::format("the playback device could not be initialised ({})", (int)st));
            release_converter();
            return false;
        }
        _unit = unit;
        st = AudioOutputUnitStart(unit);
        if (st != noErr) {
            _unit = nullptr;
            AudioUnitUninitialize(unit);
            AudioComponentInstanceDispose(unit);
            set_error(fmt::format("the playback device could not be started ({})", (int)st));
            release_converter();
            return false;
        }
        _opened.store(true, std::memory_order_release);
        spdlog::info("render opened: device {} Hz / {} ch, source {} Hz / {} ch{}", _dev_rate, _dev_channels,
                     _src_rate, _src_channels, _resample ? " (resampling)" : "");
        return true;
    }

    void close() override
    {
        _opened.store(false, std::memory_order_release);
        if (_unit) {
            AudioOutputUnitStop(_unit);
            AudioUnitUninitialize(_unit);
            AudioComponentInstanceDispose(_unit);
            _unit = nullptr;
        }
        release_converter();
        _ring_cap_frames.store(0, std::memory_order_release);
        _ring.reset();
        _ring_read.store(0, std::memory_order_relaxed);
        _ring_write.store(0, std::memory_order_relaxed);
        _pending_frames = 0;
        _in_buf.clear();
        _out_buf.clear();
        _pending.clear();
    }

    bool is_open() const override
    {
        return _opened.load(std::memory_order_acquire);
    }

    void write(const uint8_t* data, size_t bytes) override
    {
        if (!data || bytes < 2) {
            return;
        }
        const size_t cap = _ring_cap_frames.load(std::memory_order_acquire);
        if (cap == 0 || !_ring) {
            return;
        }
        const size_t channels = (size_t)_src_channels;
        const size_t frame_bytes = channels * 2;
        size_t frames = bytes / frame_bytes;
        if (frames == 0) {
            return;
        }
        const auto* src = reinterpret_cast<const int16_t*>(data);
        if (frames > cap) {
            // Keep only the newest cap frames: bounded latency, never unbounded growth.
            src += (frames - cap) * channels;
            frames = cap;
        }

        // Ensure room by dropping the oldest queued frames (CAS on the consumer-owned read
        // index; a concurrent realtime read may advance it too, so retry on mismatch).
        for (;;) {
            size_t r = _ring_read.load(std::memory_order_acquire);
            const size_t w = _ring_write.load(std::memory_order_relaxed);
            const size_t used = w - r;
            if (used + frames <= cap) {
                break;
            }
            const size_t drop = used + frames - cap;
            if (_ring_read.compare_exchange_weak(r, r + drop, std::memory_order_acq_rel,
                                                 std::memory_order_acquire)) {
                break;
            }
        }

        const size_t w = _ring_write.load(std::memory_order_relaxed);
        size_t pos = w % cap;
        size_t left = frames;
        while (left > 0) {
            const size_t n = std::min(left, cap - pos);
            for (size_t f = 0; f < n; f++) {
                for (size_t c = 0; c < channels; c++) {
                    _ring[(pos + f) * channels + c].store(src[f * channels + c],
                                                          std::memory_order_relaxed);
                }
            }
            src += n * channels;
            left -= n;
            pos = 0;
        }
        _ring_write.store(w + frames, std::memory_order_release);
    }

    std::string get_error() const override
    {
        std::lock_guard<std::mutex> lock(_error_mutex);
        return _error;
    }

    int actual_sample_rate() const override
    {
        return _dev_rate;
    }

    int actual_channels() const override
    {
        return _dev_channels;
    }

    int buffered_ms() const override
    {
        const size_t cap = _ring_cap_frames.load(std::memory_order_acquire);
        if (cap == 0 || _src_rate <= 0) {
            return 0;
        }
        const size_t w = _ring_write.load(std::memory_order_acquire);
        const size_t r = _ring_read.load(std::memory_order_acquire);
        if (w <= r) {
            return 0;
        }
        const size_t frames = std::min(w - r, cap);
        return (int)(frames * 1000 / (size_t)_src_rate);
    }

private:
    static OSStatus render_callback(void* ref, AudioUnitRenderActionFlags* /*flags*/, const AudioTimeStamp* /*ts*/,
                                    UInt32 /*bus*/, UInt32 frames, AudioBufferList* io)
    {
        auto* self = static_cast<render_manager_impl*>(ref);
        if (!self || !io || io->mNumberBuffers < 1) {
            return noErr;
        }
        auto* out = static_cast<float*>(io->mBuffers[0].mData);
        if (!out) {
            return noErr;
        }
        const size_t channels = (size_t)std::max(1, self->_dev_channels);
        size_t total = (size_t)frames;
        const size_t byte_cap = (size_t)io->mBuffers[0].mDataByteSize;
        if (byte_cap > 0) {
            // Never write past the buffer CoreAudio supplied.
            total = std::min(total, byte_cap / (channels * sizeof(float)));
        }
        // Process in chunks bounded by the preallocated converter scratch buffers. This honors
        // MaximumFramesPerSlice as a hint without truncating a larger callback; render_direct /
        // render_resampled zero-fill any underrun inside every chunk.
        size_t done = 0;
        while (done < total) {
            const size_t n = std::min(total - done, self->_max_out_frames);
            float* chunk = out + done * channels;
            if (self->_resample) {
                self->render_resampled(chunk, n);
            } else {
                self->render_direct(chunk, n);
            }
            done += n;
        }
        return noErr;
    }

    /** Writes one stereo frame into the device's interleaved layout (channels 0/1 used, rest zero). */
    void store_frame(float* out, size_t frame, float l, float r) const
    {
        if (_dev_channels == 1) {
            out[frame] = (l + r) * 0.5f;
            return;
        }
        float* dst = out + frame * (size_t)_dev_channels;
        dst[0] = l;
        dst[1] = r;
        for (int c = 2; c < _dev_channels; c++) {
            dst[c] = 0.0f;
        }
    }

    /** Advances the consumer read index to at least `wanted`, never past the producer's write. */
    void advance_read(size_t from, size_t consumed)
    {
        if (consumed == 0) {
            return;
        }
        size_t expected = from;
        const size_t wanted = from + consumed;
        while (!_ring_read.compare_exchange_weak(expected, wanted, std::memory_order_acq_rel,
                                                 std::memory_order_acquire)) {
            if (expected >= wanted) {
                return; // producer already dropped past what we consumed
            }
        }
    }

    /** Device rate == source rate: straight int16 -> float32 with channel mapping. */
    void render_direct(float* out, size_t frames)
    {
        const size_t cap = _ring_cap_frames.load(std::memory_order_acquire);
        if (cap == 0 || !_ring) {
            for (size_t i = 0; i < frames; i++) {
                store_frame(out, i, 0.0f, 0.0f);
            }
            return;
        }
        const size_t channels = (size_t)_src_channels;
        const size_t w = _ring_write.load(std::memory_order_acquire);
        const size_t r = _ring_read.load(std::memory_order_relaxed);
        const size_t avail = std::min(w - r, cap);
        size_t consumed = 0;
        size_t pos = (r % cap) * channels;
        for (size_t i = 0; i < frames; i++) {
            float l = 0.0f;
            float rv = 0.0f;
            if (consumed < avail) {
                if (channels == 1) {
                    l = rv = _ring[pos].load(std::memory_order_relaxed) * (1.0f / 32768.0f);
                } else {
                    l = _ring[pos].load(std::memory_order_relaxed) * (1.0f / 32768.0f);
                    rv = _ring[pos + 1].load(std::memory_order_relaxed) * (1.0f / 32768.0f);
                }
                pos += channels;
                if (pos >= cap * channels) {
                    pos = 0;
                }
                consumed++;
            }
            store_frame(out, i, l, rv);
        }
        advance_read(r, consumed);
    }

    /** Device rate != source rate: pull the exact source share from the ring, resample with soxr. */
    void render_resampled(float* out, size_t frames)
    {
        size_t in_need = (size_t)std::llround((double)frames * (double)_src_rate / (double)_dev_rate);
        if (in_need == 0) {
            in_need = 1;
        }
        if (in_need > _in_cap_frames) {
            in_need = _in_cap_frames;
        }
        const size_t cap = _ring_cap_frames.load(std::memory_order_acquire);
        size_t produced = 0;
        if (cap > 0 && _ring) {
            const size_t channels = (size_t)_src_channels;
            const size_t w = _ring_write.load(std::memory_order_acquire);
            const size_t r = _ring_read.load(std::memory_order_relaxed);
            const size_t avail = std::min(w - r, cap);
            size_t pos = (r % cap) * channels;
            for (; produced < in_need && produced < avail; produced++) {
                float l;
                float rv;
                if (channels == 1) {
                    l = rv = _ring[pos].load(std::memory_order_relaxed) * (1.0f / 32768.0f);
                } else {
                    l = _ring[pos].load(std::memory_order_relaxed) * (1.0f / 32768.0f);
                    rv = _ring[pos + 1].load(std::memory_order_relaxed) * (1.0f / 32768.0f);
                }
                pos += channels;
                if (pos >= cap * channels) {
                    pos = 0;
                }
                _in_buf[produced * 2] = l;
                _in_buf[produced * 2 + 1] = rv;
            }
            advance_read(r, produced);
        }
        if (produced < in_need) {
            std::memset(_in_buf.data() + produced * 2, 0, (in_need - produced) * 2 * sizeof(float));
        }

        size_t idone = 0;
        size_t odone = 0;
        soxr_process(_soxr, _in_buf.data(), in_need, &idone, _out_buf.data(), _out_cap_frames, &odone);

        if (odone > 0) {
            if (odone > _pending_cap_frames - _pending_frames) {
                // Should not happen with the preallocated sizes; keep the newest frames if it does.
                const size_t overflow = odone - (_pending_cap_frames - _pending_frames);
                const size_t drop = std::min(overflow, _pending_frames);
                if (drop > 0) {
                    std::memmove(_pending.data(), _pending.data() + drop * 2,
                                 (_pending_frames - drop) * 2 * sizeof(float));
                    _pending_frames -= drop;
                }
            }
            const size_t add = std::min(odone, _pending_cap_frames - _pending_frames);
            std::memcpy(_pending.data() + _pending_frames * 2, _out_buf.data(), add * 2 * sizeof(float));
            _pending_frames += add;
        }

        const size_t take = std::min(frames, _pending_frames);
        for (size_t i = 0; i < take; i++) {
            store_frame(out, i, _pending[i * 2], _pending[i * 2 + 1]);
        }
        if (take < frames) {
            for (size_t i = take; i < frames; i++) {
                store_frame(out, i, 0.0f, 0.0f);
            }
        }
        if (take > 0) {
            std::memmove(_pending.data(), _pending.data() + take * 2, (_pending_frames - take) * 2 * sizeof(float));
            _pending_frames -= take;
        }
    }

    void release_converter()
    {
        if (_soxr) {
            soxr_delete(_soxr);
            _soxr = nullptr;
        }
        _resample = false;
    }

    void set_error(const std::string& message)
    {
        std::lock_guard<std::mutex> lock(_error_mutex);
        _error = message;
    }

    void clear_error()
    {
        std::lock_guard<std::mutex> lock(_error_mutex);
        _error.clear();
    }

    // ---- source / device parameters (fixed after open)
    int _src_channels = 1;
    int _src_rate = 48000;
    int _dev_rate = 48000;
    int _dev_channels = 2;
    bool _resample = false;
    AudioUnit _unit = nullptr;
    soxr_t _soxr = nullptr;
    std::atomic_bool _opened { false };

    // ---- lock-free SPSC ring (producer: write(), consumer: render_callback()). Indices are
    // monotonically increasing frame counters modulo _ring_cap_frames; capacity is fixed while
    // open so buffered_ms() can read them without locking.
    static_assert(std::atomic<int16_t>::is_always_lock_free, "lock-free int16 ring slots required");
    std::unique_ptr<std::atomic<int16_t>[]> _ring;
    std::atomic<size_t> _ring_cap_frames { 0 };
    std::atomic<size_t> _ring_read { 0 };
    std::atomic<size_t> _ring_write { 0 };

    // ---- converter scratch space (callback thread only; allocated in open, freed in close)
    size_t _max_out_frames = 4096;
    size_t _out_cap_frames = 0;
    size_t _in_cap_frames = 0;
    std::vector<float> _in_buf;
    std::vector<float> _out_buf;
    std::vector<float> _pending;
    size_t _pending_cap_frames = 0;
    size_t _pending_frames = 0;

    mutable std::mutex _error_mutex;
    std::string _error;
};

} // namespace

namespace detail {

std::shared_ptr<render_manager> create_render_manager()
{
    return std::make_shared<render_manager_impl>();
}

} // namespace detail

#endif // __APPLE__
