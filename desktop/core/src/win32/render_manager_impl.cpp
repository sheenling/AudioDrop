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

#include <atomic>
#include <chrono>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>

#include <initguid.h>
#include <Mmdeviceapi.h>
#include <Functiondiscoverykeys_devpkey.h>
#include <Audioclient.h>

// <windows.h> (pulled in by these headers) defines min/max as macros, which breaks every
// std::min / std::max below. The GUI target sets NOMINMAX; the command-line target does not, so
// the macro is cleared here rather than relying on the build flags.
#ifdef min
#undef min
#endif
#ifdef max
#undef max
#endif

namespace {

/**
 * Builds a 48 kHz / 16-bit format for `channels`.
 *
 * Mono is requested as plain WAVE_FORMAT_PCM: a single channel has no ambiguity, so the engine
 * accepts it directly and no conversion is inserted. Stereo is requested as WAVE_FORMAT_EXTENSIBLE
 * with the standard L/R mask, because many endpoints reject plain PCM stereo in shared mode but
 * accept the same thing once the channel mask says what the two channels are.
 */
struct wave_format_block {
    std::vector<uint8_t> bytes;
    WAVEFORMATEX* get() { return reinterpret_cast<WAVEFORMATEX*>(bytes.data()); }
};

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

/**
 * Copies `*src` into a self-owned byte block. The size must include the bytes after `cbSize`:
 * a WAVEFORMATEXTENSIBLE truncated to sizeof(WAVEFORMATEX) loses dwChannelMask and SubFormat, and
 * Initialize answers E_INVALIDARG for that.
 */
void assign_format(std::vector<uint8_t>& dst, const WAVEFORMATEX* src)
{
    const size_t n = sizeof(WAVEFORMATEX) + src->cbSize;
    dst.assign(reinterpret_cast<const uint8_t*>(src),
               reinterpret_cast<const uint8_t*>(src) + n);
}

class render_manager_impl : public render_manager {
public:
    render_manager_impl() = default;

    ~render_manager_impl() override { close(); }

    bool open(const config& cfg) override
    {
        close();

        std::lock_guard<std::mutex> lock(_api_mutex);
        _error.clear();

        if (cfg.channels != 1 && cfg.channels != 2) {
            _error = "unsupported channel count";
            return false;
        }
        _src_channels = cfg.channels;
        _src_rate = cfg.sample_rate > 0 ? cfg.sample_rate : 48000;
        _src_bytes_per_sample = 2;   // the uplink protocol is always 16-bit
        _src_block_align = (WORD)(_src_channels * _src_bytes_per_sample);

        if (!init_com()) {
            return false;
        }

        if (!activate_device(cfg.device_id)) {
            return false;
        }

        if (!negotiate_format()) {
            return false;
        }

        if (!start_stream()) {
            return false;
        }

        _running = true;
        _thread = std::thread([this] { render_loop(); });
        spdlog::info("render opened: dev {} Hz / {} ch, src {} Hz / {} ch",
                     _dev_rate, _dev_channels, _src_rate, _src_channels);
        return true;
    }

    void close() override
    {
        _running = false;
        if (_thread.joinable()) {
            _thread.join();
        }

        std::lock_guard<std::mutex> lock(_api_mutex);
        if (_client) {
            _client->Stop();
        }
        _render_client.reset();
        _client.reset();
        _device.reset();
        _enumerator.reset();
        _ring.clear();
        _ring_size = 0;
        _ring_head = 0;
        _opened = false;

        if (_com_initialized) {
            CoUninitialize();
            _com_initialized = false;
        }
    }

    bool is_open() const override { return _opened.load(); }

    void write(const uint8_t* data, size_t bytes) override
    {
        if (!data || bytes == 0 || !_running) {
            return;
        }
        // The ring holds the SOURCE layout; the conversion happens on the way out in take_locked().
        // Using the device block align here would silently halve the data whenever the device wants
        // stereo and the phone sends mono.
        const size_t block = (size_t)_src_block_align;
        if (block == 0) {
            return;
        }
        // Whole frames only: a half frame would shift every following sample.
        bytes -= bytes % block;
        if (bytes == 0) {
            return;
        }

        std::lock_guard<std::mutex> lock(_ring_mutex);

        // A single chunk can never be longer than the ring; keep the newest part.
        if (bytes > _ring.capacity()) {
            const size_t skip = bytes - _ring.capacity();
            const size_t aligned = skip - (skip % block);
            data += aligned;
            bytes -= aligned;
        }

        // Make room by discarding the oldest audio. The alternative — letting the ring grow —
        // converts a slow device into ever-increasing latency.
        if (_ring_size + bytes > _ring.capacity()) {
            size_t overflow = _ring_size + bytes - _ring.capacity();
            overflow += (block - overflow % block) % block;
            _ring_head = (_ring_head + overflow) % _ring.capacity();
            _ring_size -= overflow;
            _dropped_bytes += overflow;
        }

        // Write with wrap-around.
        const size_t cap = _ring.capacity();
        size_t tail = (_ring_head + _ring_size) % cap;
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
        // The ring stores source-layout frames, so the frame size comes from the source rate.
        if (_src_block_align == 0 || _src_rate == 0) {
            return 0;
        }
        const long long frames = (long long)_ring_size / _src_block_align;
        return (int)(frames * 1000 / _src_rate);
    }

private:
    bool init_com()
    {
        if (_com_initialized) {
            return true;
        }
        HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        if (SUCCEEDED(hr)) {
            _com_initialized = true;
            return true;
        }
        if (hr == RPC_E_CHANGED_MODE) {
            // Already initialised on this thread in another apartment by the host app. The
            // interfaces we hand to the render thread are MTA-friendly, so this is workable.
            return true;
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

    /**
     * Three tiers, cheapest first:
     *   1. the device takes 48 kHz / 16-bit / <src channels> natively   -> zero conversion
     *   2. it takes the other channel count natively                    -> we duplicate/downmix
     *   3. neither: initialise with AUTOCONVERTPCM and let the engine do it
     *
     * Shared mode does not convert by itself — Initialize returns AUDCLNT_E_UNSUPPORTED_FORMAT for
     * anything the engine will not take as-is — so tier 3 has to ask explicitly.
     */
    bool negotiate_format()
    {
        HRESULT hr = S_OK;

        // 1 + 2: 48 kHz / 16-bit, first with the source channel count, then the other one.
        const int order[2] = { _src_channels, _src_channels == 1 ? 2 : 1 };
        for (int ch : order) {
            wave_format_block fmt = make_pcm(_src_rate, ch, 16);
            WAVEFORMATEX* closest = nullptr;
            hr = _client->IsFormatSupported(AUDCLNT_SHAREMODE_SHARED, fmt.get(), &closest);
            if (closest) {
                CoTaskMemFree(closest);
            }
            if (hr == S_OK) {
                assign_format(_format, fmt.get());
                _dev_rate = _src_rate;
                _dev_channels = ch;
                _dev_bits = 16;
                _stream_flags = 0;
                spdlog::info("render format native: {} Hz / {} ch / 16 bit", _dev_rate, _dev_channels);
                return true;
            }
        }

        // 3: hand the engine our format and let it convert to whatever the device actually wants.
        wave_format_block fmt = make_pcm(_src_rate, _src_channels, 16);
        assign_format(_format, fmt.get());
        _dev_rate = _src_rate;
        _dev_channels = _src_channels;
        _dev_bits = 16;
        // SRC_DEFAULT_QUALITY only does anything together with AUTOCONVERTPCM, and without it the
        // engine picks its cheapest resampler — audible on a 44.1 kHz device fed with 48 kHz. The
        // cost is CPU on the audio engine, not a quality trade-off.
        _stream_flags = AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;
        spdlog::info("render format via AUTOCONVERTPCM: {} Hz / {} ch / 16 bit", _dev_rate, _dev_channels);
        return true;
    }

    bool start_stream()
    {
        auto* wfx = reinterpret_cast<WAVEFORMATEX*>(_format.data());
        _dev_block_align = wfx->nBlockAlign;
        if (_dev_block_align == 0) {
            set_error("the playback device reported an unusable format");
            return false;
        }

        REFERENCE_TIME default_period = 0;
        REFERENCE_TIME min_period = 0;
        HRESULT hr = _client->GetDevicePeriod(&default_period, &min_period);
        if (FAILED(hr)) {
            set_error(str_win_err(HRESULT_CODE(hr)));
            return false;
        }

        // Four device periods: enough slack for a late poll, far below the one-second allocation
        // that used to be requested (a second of audio is latency, not headroom).
        const REFERENCE_TIME duration = min_period * 4;
        hr = _client->Initialize(AUDCLNT_SHAREMODE_SHARED, (DWORD)_stream_flags, duration, 0, wfx, nullptr);
        if (FAILED(hr)) {
            set_error(hr == AUDCLNT_E_DEVICE_IN_USE
                          ? "the playback device is in use by another application"
                          : str_win_err(HRESULT_CODE(hr)));
            spdlog::error("render Initialize failed hr={}", hr);
            return false;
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

        // Ring: 250 ms of audio. Long enough to ride out a network hiccup, short enough that the
        // buffer itself never becomes the dominant delay (the UI shows this number).
        // Sized in SOURCE frames (that is what gets stored) and rounded to whole frames: `write()`
        // discards partial frames, so a ring that is not a multiple of the frame size would leave
        // permanently unusable tail bytes.
        const size_t frame_bytes = _src_block_align;
        const size_t ring_bytes = ((size_t)_src_rate * frame_bytes / 4 / frame_bytes) * frame_bytes;
        _ring.assign(ring_bytes, 0);
        _ring_size = 0;
        _ring_head = 0;

        hr = _client->Start();
        if (FAILED(hr)) {
            set_error(str_win_err(HRESULT_CODE(hr)));
            return false;
        }

        _opened = true;
        return true;
    }

    void render_loop()
    {
        const auto period = std::chrono::milliseconds(5);
        const size_t block = (size_t)_dev_block_align;
        std::vector<uint8_t> scratch;

        while (_running) {
            std::this_thread::sleep_for(period);
            if (!_running) {
                break;
            }

            UINT32 padding = 0;
            HRESULT hr = _client->GetCurrentPadding(&padding);
            if (hr == AUDCLNT_E_DEVICE_INVALIDATED) {
                set_error("the playback device was unplugged or disabled");
                _running = false;
                break;
            }
            if (FAILED(hr)) {
                set_error(str_win_err(HRESULT_CODE(hr)));
                _running = false;
                break;
            }

            if (padding >= _dev_buffer_frames) {
                continue;
            }
            const UINT32 available = _dev_buffer_frames - padding;
            const size_t wanted = (size_t)available * block;

            BYTE* pdata = nullptr;
            hr = _render_client->GetBuffer(available, &pdata);
            if (FAILED(hr)) {
                // Every failure has to reach the UI. The old code only reported
                // AUDCLNT_E_DEVICE_INVALIDATED and broke out silently for anything else, so a
                // renderer that died left the phone sending into a ring nobody drained, with no
                // error text anywhere.
                set_error(hr == AUDCLNT_E_DEVICE_INVALIDATED
                              ? "the playback device was unplugged or disabled"
                              : str_win_err(HRESULT_CODE(hr)));
                _running = false;
                break;
            }

            size_t produced = 0;
            {
                std::lock_guard<std::mutex> lock(_ring_mutex);
                produced = take_locked(pdata, wanted, block);
            }

            // Starved: the rest of the device buffer becomes silence. Leaving it un-released would
            // make the engine repeat whatever was there before.
            if (produced < wanted) {
                std::memset(pdata + produced, 0, wanted - produced);
                _starved_chunks++;
            }

            hr = _render_client->ReleaseBuffer(available, 0);
            if (FAILED(hr)) {
                // Same reasoning as GetBuffer above: silence here would hide a dead renderer.
                set_error(hr == AUDCLNT_E_DEVICE_INVALIDATED
                              ? "the playback device was unplugged or disabled"
                              : str_win_err(HRESULT_CODE(hr)));
                _running = false;
                break;
            }
        }

        _opened = false;
        spdlog::info("render loop stopped (starved {} times, dropped {} bytes)", _starved_chunks.load(),
                     _dropped_bytes.load());
    }

    /**
     * Moves up to `wanted` bytes from the ring into `dst`, converting the channel count on the way.
     * Must be called with _ring_mutex held.
     *
     * The ring always holds 16-bit PCM in the *source* channel layout; the device may want a
     * different one. Mono -> stereo is a copy, stereo -> mono is an average. Both are exact and
     * allocate nothing.
     */
    size_t take_locked(uint8_t* dst, size_t wanted, size_t /*block*/)
    {
        const int src_ch = _src_channels;
        const int dev_ch = _dev_channels;
        const size_t src_frame = (size_t)2 * src_ch;
        const size_t dev_frame = (size_t)2 * dev_ch;

        const size_t src_frames = _ring_size / src_frame;
        const size_t dev_frames = wanted / dev_frame;
        const size_t frames = std::min(src_frames, dev_frames);
        if (frames == 0) {
            return 0;
        }

        const size_t cap = _ring.capacity();
        auto* src = reinterpret_cast<const int16_t*>(_ring.data());
        auto* out = reinterpret_cast<int16_t*>(dst);

        if (src_ch == dev_ch) {
            // Fast path: two memcpys at most, no per-sample loop.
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

        for (size_t i = 0; i < frames; i++) {
            const size_t base = (_ring_head + i * src_frame) % cap;
            // Read samples one at a time so the wrap point needs no special case.
            auto sample_at = [&](size_t byte_off) -> int16_t {
                int16_t v = 0;
                std::memcpy(&v, _ring.data() + ((base + byte_off) % cap), sizeof(v));
                return v;
            };
            if (src_ch == 1 && dev_ch == 2) {
                const int16_t s = sample_at(0);
                out[i * 2 + 0] = s;
                out[i * 2 + 1] = s;
            } else if (src_ch == 2 && dev_ch == 1) {
                const int l = sample_at(0);
                const int r = sample_at(2);
                out[i] = (int16_t)((l + r) / 2);
            }
        }

        const size_t consumed = frames * src_frame;
        _ring_head = (_ring_head + consumed) % cap;
        _ring_size -= consumed;
        return frames * dev_frame;
    }

    void set_error(const std::string& message)
    {
        std::lock_guard<std::mutex> lock(_error_mutex);
        if (_error.empty()) {
            _error = message;
        }
        spdlog::error("render: {}", message);
    }

    // COM / WASAPI objects
    bool _com_initialized = false;
    wil::com_ptr<IMMDeviceEnumerator> _enumerator;
    wil::com_ptr<IMMDevice> _device;
    wil::com_ptr<IAudioClient> _client;
    wil::com_ptr<IAudioRenderClient> _render_client;

    // Negotiated device format
    std::vector<uint8_t> _format;   // full WAVEFORMATEX(+ext) block
    int _dev_rate = 0;
    int _dev_channels = 0;
    int _dev_bits = 16;
    WORD _dev_block_align = 0;
    UINT32 _dev_buffer_frames = 0;
    int _stream_flags = 0;

    // Source format (what the phone sends)
    int _src_rate = 48000;
    int _src_channels = 1;
    int _src_bytes_per_sample = 2;
    WORD _src_block_align = 2;

    // Ring buffer
    mutable std::mutex _ring_mutex;
    std::vector<uint8_t> _ring;
    size_t _ring_head = 0;
    size_t _ring_size = 0;
    std::atomic<uint64_t> _dropped_bytes{ 0 };
    std::atomic<uint64_t> _starved_chunks{ 0 };

    // Lifetime
    std::atomic<bool> _running{ false };
    std::atomic<bool> _opened{ false };
    std::thread _thread;
    std::mutex _api_mutex;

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
