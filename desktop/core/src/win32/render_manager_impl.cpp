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

#ifdef _WINDOWS

#include "render_manager.hpp"
#include "audio_manager.hpp"

#include <spdlog/spdlog.h>
#include <wil/com.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <future>
#include <mutex>
#include <thread>
#include <vector>

#include <initguid.h>
#include <Mmdeviceapi.h>
#include <Functiondiscoverykeys_devpkey.h>
#include <Audioclient.h>
#include <avrt.h>
#include <soxr.h>

#pragma comment(lib, "avrt.lib")

#ifdef min
#undef min
#endif
#ifdef max
#undef max
#endif

namespace {

struct wave_format_block {
    std::vector<uint8_t> bytes;
    WAVEFORMATEX* get() { return reinterpret_cast<WAVEFORMATEX*>(bytes.data()); }
};

/** 48 kHz / 16-bit / `channels` PCM block used only for the AUTOCONVERTPCM fallback path. */
wave_format_block make_pcm(int sample_rate, int channels, int bits)
{
    wave_format_block out;
    const uint16_t block_align = (uint16_t)(channels * bits / 8);
    if (channels == 2) {
        out.bytes.resize(sizeof(WAVEFORMATEXTENSIBLE));
        auto* ext = reinterpret_cast<WAVEFORMATEXTENSIBLE*>(out.bytes.data());
        std::memset(&ext->Format, 0, sizeof(WAVEFORMATEX));
        ext->Format.wFormatTag = WAVE_FORMAT_EXTENSIBLE;
        ext->Format.nChannels = (WORD)channels;
        ext->Format.nSamplesPerSec = (DWORD)sample_rate;
        ext->Format.wBitsPerSample = (WORD)bits;
        ext->Format.nBlockAlign = block_align;
        ext->Format.nAvgBytesPerSec = (DWORD)sample_rate * block_align;
        ext->Format.cbSize = sizeof(WAVEFORMATEXTENSIBLE) - sizeof(WAVEFORMATEX);
        ext->Samples.wValidBitsPerSample = (WORD)bits;
        ext->dwChannelMask = SPEAKER_FRONT_LEFT | SPEAKER_FRONT_RIGHT;
        ext->SubFormat = KSDATAFORMAT_SUBTYPE_PCM;
    } else {
        out.bytes.resize(sizeof(WAVEFORMATEX));
        auto* f = reinterpret_cast<WAVEFORMATEX*>(out.bytes.data());
        std::memset(f, 0, sizeof(WAVEFORMATEX));
        f->wFormatTag = WAVE_FORMAT_PCM;
        f->nChannels = (WORD)channels;
        f->nSamplesPerSec = (DWORD)sample_rate;
        f->wBitsPerSample = (WORD)bits;
        f->nBlockAlign = block_align;
        f->nAvgBytesPerSec = (DWORD)sample_rate * block_align;
        f->cbSize = 0;
    }
    return out;
}

void assign_format(std::vector<uint8_t>& dst, const WAVEFORMATEX* src)
{
    const size_t n = sizeof(WAVEFORMATEX) + (src->wFormatTag == WAVE_FORMAT_EXTENSIBLE && src->cbSize >= 22
                                                  ? sizeof(WAVEFORMATEXTENSIBLE) - sizeof(WAVEFORMATEX)
                                                  : src->cbSize);
    dst.assign(reinterpret_cast<const uint8_t*>(src), reinterpret_cast<const uint8_t*>(src) + n);
}

struct MmcssGuard {
    HANDLE handle = nullptr;
    MmcssGuard(const wchar_t* name, DWORD* task)
    {
        handle = AvSetMmThreadCharacteristicsW(name, task);
        if (!handle) {
            spdlog::warn("render: AvSetMmThreadCharacteristicsW failed: {}", GetLastError());
        }
    }
    ~MmcssGuard()
    {
        if (handle) {
            AvRevertMmThreadCharacteristics(handle);
        }
    }
};

class render_manager_impl : public render_manager {
public:
    render_manager_impl() = default;
    ~render_manager_impl() override { close(); }

    bool open(const config& cfg) override
    {
        close();

        if (cfg.channels != 1 && cfg.channels != 2) {
            set_error("unsupported channel count");
            return false;
        }
        _src_channels = cfg.channels;
        _src_rate = cfg.sample_rate > 0 ? cfg.sample_rate : 48000;
        _src_block_align = (WORD)(_src_channels * 2); // uplink source is always 16-bit
        _device_id = cfg.device_id;
        _error.clear();
        _running.store(true);

        auto ready = std::make_shared<std::promise<bool>>();
        auto fut = ready->get_future();
        _thread = std::thread([this, ready] {
            bool ok = false;
            try {
                ok = thread_main(ready);
            } catch (const std::exception& e) {
                set_error(std::string("render thread failed: ") + e.what());
                ok = false;
            } catch (...) {
                set_error("render thread failed");
                ok = false;
            }
            if (!ok) {
                _running.store(false);
            }
            // thread_main signals true as soon as the stream is open (before entering the loop);
            // this second set is for the failure/early-exit path. A duplicate signal is harmless.
            try {
                ready->set_value(ok);
            } catch (const std::future_error&) {
            }
        });

        const bool ok = fut.get();
        if (!ok) {
            _running.store(false);
            if (_thread.joinable()) {
                _thread.join();
            }
            return false;
        }
        spdlog::info("render opened: dev {} Hz / {} ch / {} bit ({}), src {} Hz / {} ch, ring {} ms",
                     _dev_rate, _dev_channels, _dev_bits, _dev_is_float ? "float" : "pcm",
                     _src_rate, _src_channels, _ring_ms);
        return true;
    }

    void close() override
    {
        _running.store(false);
        // The render loop waits on the WASAPI event with a 50 ms timeout, so join returns quickly
        // even when the client does not fire. The thread releases every COM/WASAPI object itself
        // before CoUninitialize; this thread never touches them.
        if (_thread.joinable()) {
            _thread.join();
        }
        _event = nullptr;
        _render_client.reset();
        _client.reset();
        _device.reset();
        _enumerator.reset();
        _soxr_handle = nullptr;
        _soxr_pending.clear();
        _soxr_pending_off = 0;
        _opened.store(false);
    }

    bool is_open() const override { return _opened.load(); }

    void write(const uint8_t* data, size_t bytes) override
    {
        if (!data || bytes == 0 || !_running.load()) {
            return;
        }
        const size_t block = (size_t)_src_block_align;
        if (block == 0) {
            return;
        }
        bytes -= bytes % block;
        if (bytes == 0) {
            return;
        }

        std::lock_guard<std::mutex> lock(_ring_mutex);
        if (_ring.empty()) {
            return;
        }
        const size_t cap = _ring.capacity();
        if (bytes > cap) {
            const size_t skip = bytes - cap;
            const size_t aligned = skip - (skip % block);
            data += aligned;
            bytes -= aligned;
        }
        if (_ring_size + bytes > cap) {
            size_t overflow = _ring_size + bytes - cap;
            overflow += (block - overflow % block) % block;
            _ring_head = (_ring_head + overflow) % cap;
            _ring_size -= overflow;
            _dropped_bytes += overflow;
        }
        const size_t tail = (_ring_head + _ring_size) % cap;
        const size_t first = std::min(bytes, cap - tail);
        std::memcpy(_ring.data() + tail, data, first);
        if (bytes > first) {
            std::memcpy(_ring.data(), data + first, bytes - first);
        }
        _ring_size += bytes;
    }

    std::string get_error() const override
    {
        std::lock_guard<std::mutex> lock(_error_mutex);
        return _error;
    }

    int actual_sample_rate() const override { return _dev_rate; }
    int actual_channels() const override { return _dev_channels; }

    int buffered_ms() const override
    {
        std::lock_guard<std::mutex> lock(_ring_mutex);
        if (_src_block_align == 0 || _src_rate == 0) {
            return 0;
        }
        const long long frames = (long long)_ring_size / _src_block_align;
        return (int)(frames * 1000 / _src_rate);
    }

private:
    bool init_com()
    {
        HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        if (SUCCEEDED(hr)) {
            _com_initialized = true;
            return true;
        }
        if (hr == RPC_E_CHANGED_MODE) {
            return true; // already initialized in another apartment on this thread
        }
        set_error("COM could not be initialised");
        return false;
    }

    bool activate_device(const std::string& device_id)
    {
        HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                                      IID_PPV_ARGS(&_enumerator));
        if (FAILED(hr) || !_enumerator) {
            set_error("the audio device enumerator could not be created");
            return false;
        }
        if (device_id.empty() || device_id == "default") {
            hr = _enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &_device);
            if (FAILED(hr) || !_device) {
                set_error("no default playback device is available");
                return false;
            }
        } else {
            hr = _enumerator->GetDevice(mbs_to_wchars(device_id).c_str(), &_device);
            if (FAILED(hr) || !_device) {
                set_error("the selected playback device is no longer available");
                return false;
            }
        }
        hr = _device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, (void**)&_client);
        if (FAILED(hr) || !_client) {
            set_error("the playback device could not be opened");
            return false;
        }
        return true;
    }

    bool parse_format(const WAVEFORMATEX* wfx)
    {
        if (!wfx || wfx->nChannels < 1 || wfx->nSamplesPerSec == 0 || wfx->nBlockAlign == 0) {
            return false;
        }
        _format.assign(reinterpret_cast<const uint8_t*>(wfx),
                       reinterpret_cast<const uint8_t*>(wfx) + sizeof(WAVEFORMATEX) + wfx->cbSize);
        _dev_rate = (int)wfx->nSamplesPerSec;
        _dev_channels = (int)wfx->nChannels;
        _dev_bits = (int)wfx->wBitsPerSample;
        _dev_block_align = wfx->nBlockAlign;
        _dev_is_float = wfx->wFormatTag == WAVE_FORMAT_IEEE_FLOAT;
        if (wfx->wFormatTag == WAVE_FORMAT_EXTENSIBLE && wfx->cbSize >= 22) {
            const auto* ext = reinterpret_cast<const WAVEFORMATEXTENSIBLE*>(wfx);
            _dev_is_float = ext->SubFormat.Data1 == 3;
        }
        return true;
    }

    /**
     * The writer (write_device_sample / the direct-copy path) only understands 32-bit float and
     * 16-bit PCM at a tightly packed stride. Anything else (packed 24-bit, 32-bit int, 64-bit
     * float, padded frames) must use the engine-converted fallback: writing int16 into a wider
     * frame produces loud noise.
     */
    bool native_format_supported() const
    {
        if (_dev_channels < 1 || _dev_rate <= 0) {
            return false;
        }
        if (_dev_is_float) {
            return _dev_bits == 32 && _dev_block_align == (WORD)(_dev_channels * 4);
        }
        return _dev_bits == 16 && _dev_block_align == (WORD)(_dev_channels * 2);
    }

    bool start_stream_native()
    {
        wil::unique_cotaskmem_ptr<WAVEFORMATEX> mix;
        HRESULT hr = _client->GetMixFormat(wil::out_param(mix));
        if (FAILED(hr) || !mix) {
            set_error("the playback device did not report a usable format");
            return false;
        }
        if (!parse_format(mix.get())) {
            set_error("the playback device reported an unusable format");
            return false;
        }

        REFERENCE_TIME default_period = 0;
        REFERENCE_TIME min_period = 0;
        hr = _client->GetDevicePeriod(&default_period, &min_period);
        if (FAILED(hr)) {
            set_error(str_win_err(HRESULT_CODE(hr)));
            return false;
        }
        const REFERENCE_TIME duration = min_period > 0 ? min_period * 4 : 0;

        // The render writer only understands 32-bit float and 16-bit PCM at a tightly packed
        // stride; any other mix format (packed 24-bit, 32-bit int, ...) goes to the engine-converted
        // fallback instead of being written as int16 into a wider frame.
        bool native_ok = native_format_supported();
        if (!native_ok) {
            spdlog::warn("render native mix format unsupported: {} Hz / {} ch / {} bit / block align {} -> AUTOCONVERTPCM",
                         mix->nSamplesPerSec, mix->nChannels, mix->wBitsPerSample, mix->nBlockAlign);
        }

        // Native mix format + event callback: zero engine conversion, lowest latency.
        if (native_ok) {
            hr = _client->Initialize(AUDCLNT_SHAREMODE_SHARED,
                                     AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_NOPERSIST,
                                     duration, 0, mix.get(), nullptr);
            if (FAILED(hr)) {
                spdlog::warn("render native Initialize failed hr={}; falling back to AUTOCONVERTPCM", hr);
                native_ok = false;
            }
        }
        if (!native_ok) {
            // Fall back to AUTOCONVERTPCM with our own 48 kHz / 16-bit source layout (the engine
            // then converts to whatever the device wants).
            wave_format_block fallback = make_pcm(_src_rate, _src_channels, 16);
            hr = _client->Initialize(AUDCLNT_SHAREMODE_SHARED,
                                     AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM |
                                         AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY | AUDCLNT_STREAMFLAGS_NOPERSIST,
                                     duration, 0, fallback.get(), nullptr);
            if (FAILED(hr)) {
                set_error(hr == AUDCLNT_E_DEVICE_IN_USE
                              ? "the playback device is in use by another application"
                              : str_win_err(HRESULT_CODE(hr)));
                spdlog::error("render Initialize failed hr={}", hr);
                return false;
            }
            assign_format(_format, fallback.get());
            _dev_rate = _src_rate;
            _dev_channels = _src_channels;
            _dev_bits = 16;
            _dev_block_align = fallback.get()->nBlockAlign;
            _dev_is_float = false;
        }

        hr = _client->GetBufferSize(&_dev_buffer_frames);
        if (FAILED(hr)) {
            set_error(str_win_err(HRESULT_CODE(hr)));
            return false;
        }
        hr = _client->GetService(__uuidof(IAudioRenderClient), (void**)&_render_client);
        if (FAILED(hr) || !_render_client) {
            set_error(str_win_err(HRESULT_CODE(hr)));
            return false;
        }

        // Event handle: automatic-reset, created before Start; SetEventHandle must be after
        // Initialize and before Start (documented WASAPI requirement).
        _event = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (!_event) {
            set_error("could not create the playback event");
            return false;
        }
        hr = _client->SetEventHandle(_event);
        if (FAILED(hr)) {
            set_error(str_win_err(HRESULT_CODE(hr)));
            return false;
        }

        _ring_ms = 120;
        const size_t frame_bytes = _src_block_align;
        size_t ring_bytes = (size_t)_src_rate * _ring_ms / 1000 * frame_bytes;
        ring_bytes = (ring_bytes / frame_bytes) * frame_bytes;
        _ring.assign(ring_bytes, 0);
        _ring_size = 0;
        _ring_head = 0;

        hr = _client->Start();
        if (FAILED(hr)) {
            set_error(str_win_err(HRESULT_CODE(hr)));
            return false;
        }
        return true;
    }

    bool thread_main(const std::shared_ptr<std::promise<bool>>& ready)
    {
        if (!init_com()) {
            return false;
        }
        struct ComGuard {
            bool& flag;
            ~ComGuard()
            {
                if (flag) {
                    CoUninitialize();
                }
            }
        } com_guard{ _com_initialized };

        DWORD mmcss_task = 0;
        MmcssGuard mmcss(L"Playback", &mmcss_task);

        bool ok = activate_device(_device_id) && start_stream_native();
        if (!ok) {
            cleanup_thread_objects();
            return false;
        }
        _opened.store(true);
        // Signal the waiter as soon as the stream is open: open() must NOT wait for the loop to
        // end (render_loop runs until close() flips _running, so set_value only after thread_main
        // returns would deadlock open()).
        ready->set_value(true);
        render_loop();
        cleanup_thread_objects();
        return true;
    }

    void cleanup_thread_objects()
    {
        if (_client) {
            _client->Stop();
        }
        _render_client.reset();
        _client.reset();
        _device.reset();
        _enumerator.reset();
        if (_event) {
            CloseHandle(_event);
            _event = nullptr;
        }
        if (_soxr_handle) {
            soxr_delete(_soxr_handle);
            _soxr_handle = nullptr;
        }
        _soxr_pending.clear();
        _soxr_pending_off = 0;
        _soxr_error_logged = false;
        _opened.store(false);
    }

    void render_loop()
    {
        std::vector<float> in_f32;
        std::vector<float> out_f32;
        while (_running.load()) {
            DWORD wait = WaitForSingleObject(_event, 50);
            if (!_running.load()) {
                break;
            }
            if (wait == WAIT_FAILED) {
                set_error("the playback event wait failed");
                break;
            }
            if (wait != WAIT_OBJECT_0) {
                continue; // timeout: re-check _running
            }

            UINT32 padding = 0;
            HRESULT hr = _client->GetCurrentPadding(&padding);
            if (FAILED(hr)) {
                set_error(hr == AUDCLNT_E_DEVICE_INVALIDATED
                              ? "the playback device was unplugged or disabled"
                              : str_win_err(HRESULT_CODE(hr)));
                break;
            }
            if (padding >= _dev_buffer_frames) {
                continue;
            }
            const UINT32 available = _dev_buffer_frames - padding;
            const size_t wanted = (size_t)available * _dev_block_align;

            BYTE* pdata = nullptr;
            hr = _render_client->GetBuffer(available, &pdata);
            if (FAILED(hr)) {
                set_error(hr == AUDCLNT_E_DEVICE_INVALIDATED
                              ? "the playback device was unplugged or disabled"
                              : str_win_err(HRESULT_CODE(hr)));
                break;
            }

            size_t produced = 0;
            {
                std::lock_guard<std::mutex> lock(_ring_mutex);
                produced = take_locked(pdata, available, in_f32, out_f32);
            }
            if (produced < wanted) {
                std::memset(pdata + produced, 0, wanted - produced);
                _starved_chunks++;
            }

            hr = _render_client->ReleaseBuffer(available, 0);
            if (FAILED(hr)) {
                set_error(hr == AUDCLNT_E_DEVICE_INVALIDATED
                              ? "the playback device was unplugged or disabled"
                              : str_win_err(HRESULT_CODE(hr)));
                break;
            }
        }
        _opened.store(false);
        spdlog::info("render loop stopped (starved {} times, dropped {} bytes)", _starved_chunks.load(),
                     _dropped_bytes.load());
    }

    inline void read_source_frame(size_t frame_index, int16_t& l, int16_t& r) const
    {
        const size_t src_frame = (size_t)_src_block_align;
        const size_t cap = _ring.capacity();
        const size_t base = (_ring_head + frame_index * src_frame) % cap;
        auto sample_at = [&](size_t off) -> int16_t {
            int16_t v = 0;
            size_t pos = base + off;
            if (pos >= cap) {
                pos -= cap;
            }
            std::memcpy(&v, _ring.data() + pos, 2);
            return v;
        };
        if (_src_channels == 1) {
            l = r = sample_at(0);
        } else {
            l = sample_at(0);
            r = sample_at(2);
        }
    }

    inline void write_device_sample(uint8_t* dst, size_t frame, int ch, float v) const
    {
        if (_dev_is_float) {
            auto* out = reinterpret_cast<float*>(dst);
            out[frame * _dev_channels + ch] = v;
        } else {
            // 16-bit PCM (AUTOCONVERT fallback / native 16-bit device)
            auto* out = reinterpret_cast<int16_t*>(dst);
            long q = std::lrintf(std::clamp(v, -1.0f, 1.0f) * 32767.0f);
            out[frame * _dev_channels + ch] = (int16_t)std::clamp<long>(q, -32768, 32767);
        }
    }

    /**
     * Fills up to `dev_frames` device frames into `dst` from the ring. Returns bytes written in the
     * device layout. Must be called with _ring_mutex held.
     */
    size_t take_locked(uint8_t* dst, UINT32 dev_frames, std::vector<float>& in_f32, std::vector<float>& out_f32)
    {
        const size_t src_frame = (size_t)_src_block_align;
        const size_t dev_frame = (size_t)_dev_block_align;
        const size_t cap = _ring.capacity();

        // ---- Path 1: device is 48 kHz and int16 in the same channel layout: direct copy.
        if (_dev_rate == _src_rate && !_dev_is_float && _dev_bits == 16 && _dev_channels == _src_channels) {
            const size_t src_frames = _ring_size / src_frame;
            const size_t frames = std::min<size_t>(src_frames, dev_frames);
            if (frames == 0) {
                return 0;
            }
            const size_t bytes = frames * src_frame;
            const size_t first = std::min(bytes, cap - _ring_head);
            std::memcpy(dst, _ring.data() + _ring_head, first);
            if (bytes > first) {
                std::memcpy(dst + first, _ring.data(), bytes - first);
            }
            _ring_head = (_ring_head + bytes) % cap;
            _ring_size -= bytes;
            return bytes;
        }

        // ---- Path 2: 48 kHz (no rate conversion), channel mapping + int16 -> device sample.
        if (_dev_rate == _src_rate) {
            const size_t src_frames = _ring_size / src_frame;
            const size_t frames = std::min<size_t>(src_frames, dev_frames);
            if (frames == 0) {
                return 0;
            }
            for (size_t i = 0; i < frames; i++) {
                int16_t l = 0, r = 0;
                read_source_frame(i, l, r);
                if (_dev_channels == 1) {
                    const float m = ((int)l + (int)r) * (0.5f / 32768.0f);
                    write_device_sample(dst, i, 0, m);
                } else {
                    const float fl = l / 32768.0f;
                    const float fr = r / 32768.0f;
                    write_device_sample(dst, i, 0, fl);
                    for (int c = 1; c < _dev_channels; c++) {
                        write_device_sample(dst, i, c, c == 1 ? fr : 0.0f);
                    }
                }
            }
            const size_t consumed = frames * src_frame;
            _ring_head = (_ring_head + consumed) % cap;
            _ring_size -= consumed;
            return frames * dev_frame;
        }

        // ---- Path 3: device rate differs from 48 kHz -> soxr resampling (float32 interleaved).
        if (!ensure_soxr()) {
            // Last resort: no resampling possible -> silence.
            return 0;
        }
        size_t written_frames = 0;
        size_t need = dev_frames;

        // Drain pending resampled frames first.
        const size_t pending_frames = (_soxr_pending.size() / _dev_channels) - _soxr_pending_off;
        if (pending_frames > 0 && need > 0) {
            const size_t take = std::min(need, pending_frames);
            for (size_t i = 0; i < take; i++) {
                const size_t base = (_soxr_pending_off + i) * _dev_channels;
                for (int c = 0; c < _dev_channels; c++) {
                    write_device_sample(dst, written_frames + i, c, _soxr_pending[base + c]);
                }
            }
            _soxr_pending_off += take;
            written_frames += take;
            need -= take;
            if (_soxr_pending_off * _dev_channels >= _soxr_pending.size()) {
                _soxr_pending.clear();
                _soxr_pending_off = 0;
            }
        }

        if (need > 0) {
            const size_t src_frames_avail = _ring_size / src_frame;
            if (src_frames_avail > 0) {
                // Feed slightly more than needed to cover the resampler filter delay.
                size_t in_frames = (size_t)std::ceil((double)need * (double)_src_rate / (double)_dev_rate) + 64;
                in_frames = std::min(in_frames, src_frames_avail);
                in_f32.resize(in_frames * _dev_channels);
                for (size_t i = 0; i < in_frames; i++) {
                    int16_t l = 0, r = 0;
                    read_source_frame(i, l, r);
                    if (_dev_channels == 1) {
                        in_f32[i] = ((int)l + (int)r) * (0.5f / 32768.0f);
                    } else {
                        in_f32[i * _dev_channels] = l / 32768.0f;
                        for (int c = 1; c < _dev_channels; c++) {
                            in_f32[i * _dev_channels + c] = c == 1 ? r / 32768.0f : 0.0f;
                        }
                    }
                }
                const size_t out_cap = need + in_frames + 512;
                out_f32.resize(out_cap * _dev_channels);
                size_t idone = 0;
                size_t odone = 0;
                soxr_error_t err = soxr_process(_soxr_handle, in_f32.data(), in_frames, &idone,
                                                out_f32.data(), out_cap, &odone);
                if (err) {
                    if (!_soxr_error_logged) {
                        _soxr_error_logged = true;
                        spdlog::error("render: soxr_process failed: {}; dropping input and playing silence", err);
                    }
                    // Drop what was fed instead of retrying the same input on every callback forever.
                    const size_t drop = in_frames * src_frame;
                    _ring_head = (_ring_head + drop) % cap;
                    _ring_size -= drop;
                }
                if (!err && idone > 0) {
                    const size_t consumed = idone * src_frame;
                    _ring_head = (_ring_head + consumed) % cap;
                    _ring_size -= consumed;
                }
                if (!err && odone > 0) {
                    const size_t take = std::min(need, odone);
                    for (size_t i = 0; i < take; i++) {
                        for (int c = 0; c < _dev_channels; c++) {
                            write_device_sample(dst, written_frames + i, c,
                                                out_f32[i * _dev_channels + c]);
                        }
                    }
                    written_frames += take;
                    need -= take;
                    if (odone > take) {
                        if (_soxr_pending_off > 0) {
                            _soxr_pending.erase(_soxr_pending.begin(),
                                                _soxr_pending.begin() + _soxr_pending_off * _dev_channels);
                            _soxr_pending_off = 0;
                        }
                        _soxr_pending.insert(_soxr_pending.end(), out_f32.begin() + take * _dev_channels,
                                             out_f32.begin() + odone * _dev_channels);
                    }
                }
            }
        }
        return written_frames * dev_frame;
    }

    bool ensure_soxr()
    {
        if (_soxr_handle) {
            return true;
        }
        soxr_error_t err = nullptr;
        soxr_io_spec_t io = soxr_io_spec(SOXR_FLOAT32_I, SOXR_FLOAT32_I);
        soxr_quality_spec_t q = soxr_quality_spec(SOXR_HQ, 0);
        _soxr_handle = soxr_create(_src_rate, _dev_rate, (unsigned)_dev_channels, &err, &io, &q, nullptr);
        if (!_soxr_handle) {
            set_error("the playback resampler could not be created");
            return false;
        }
        return true;
    }

    void set_error(const std::string& message)
    {
        std::lock_guard<std::mutex> lock(_error_mutex);
        if (_error.empty()) {
            _error = message;
        }
        spdlog::error("render: {}", message);
    }

    // COM / WASAPI objects (created, used and released on the render thread)
    bool _com_initialized = false;
    wil::com_ptr<IMMDeviceEnumerator> _enumerator;
    wil::com_ptr<IMMDevice> _device;
    wil::com_ptr<IAudioClient> _client;
    wil::com_ptr<IAudioRenderClient> _render_client;
    HANDLE _event = nullptr;

    // Device format
    std::vector<uint8_t> _format;
    int _dev_rate = 0;
    int _dev_channels = 0;
    int _dev_bits = 16;
    bool _dev_is_float = false;
    WORD _dev_block_align = 0;
    UINT32 _dev_buffer_frames = 0;

    // Source format (from the phone)
    int _src_rate = 48000;
    int _src_channels = 1;
    WORD _src_block_align = 2;
    std::string _device_id;

    // Ring buffer (source layout, 16-bit)
    mutable std::mutex _ring_mutex;
    std::vector<uint8_t> _ring;
    size_t _ring_head = 0;
    size_t _ring_size = 0;
    int _ring_ms = 120;
    std::atomic<uint64_t> _dropped_bytes{ 0 };
    std::atomic<uint64_t> _starved_chunks{ 0 };

    // Resampler state (render thread only)
    soxr_t _soxr_handle = nullptr;
    std::vector<float> _soxr_pending;
    size_t _soxr_pending_off = 0;
    bool _soxr_error_logged = false;

    // Lifetime
    std::atomic<bool> _running{ false };
    std::atomic<bool> _opened{ false };
    std::thread _thread;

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

#endif // _WINDOWS
