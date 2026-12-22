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
#include <windows.h>
#include <mmreg.h>
#endif

#include "pcm_v2.hpp"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>

#include "opus_codec.hpp"

#include <spdlog/spdlog.h>

#include <soxr.h>

namespace pcm_v2 {

static inline void put_u16(uint8_t* p, uint16_t v)
{
    p[0] = (uint8_t)(v & 0xFF);
    p[1] = (uint8_t)((v >> 8) & 0xFF);
}

static inline void put_u32(uint8_t* p, uint32_t v)
{
    p[0] = (uint8_t)(v & 0xFF);
    p[1] = (uint8_t)((v >> 8) & 0xFF);
    p[2] = (uint8_t)((v >> 16) & 0xFF);
    p[3] = (uint8_t)((v >> 24) & 0xFF);
}

static inline uint16_t get_u16(const uint8_t* p)
{
    return (uint16_t)(p[0] | ((uint16_t)p[1] << 8));
}

static inline uint32_t get_u32(const uint8_t* p)
{
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

void write_header(uint8_t out[kHeaderSize], uint32_t seq, uint32_t ts, uint8_t flags, uint16_t payload_len)
{
    put_u16(out + 0, kMagic);
    out[2] = kVersion;
    out[3] = flags;
    put_u32(out + 4, seq);
    put_u32(out + 8, ts);
    put_u16(out + 12, payload_len);
}

bool parse_header(const uint8_t* data, size_t len, header& out)
{
    if (!data || len < kHeaderSize) {
        return false;
    }
    if (get_u16(data) != kMagic || data[2] != kVersion) {
        return false;
    }
    header h;
    h.flags = data[3];
    h.seq = get_u32(data + 4);
    h.ts = get_u32(data + 8);
    h.payload_len = get_u16(data + 12);
    if (h.payload_len > kMaxPayload) {
        return false;
    }
    if ((size_t)kHeaderSize + h.payload_len > len) {
        return false;
    }
    out = h;
    return true;
}

int16_t float_to_s16_dither(float f, uint32_t& rng)
{
    if (rng == 0) {
        rng = 0x9e3779b9u;
    }
    const float clamped = std::clamp(f, -1.0f, 1.0f);
    const float r1 = uniform01(rng);
    const float r2 = uniform01(rng);
    const float v = clamped * 32767.0f + (r1 - r2);
    long q = std::lrintf(v);
    if (q < -32768) {
        q = -32768;
    } else if (q > 32767) {
        q = 32767;
    }
    return (int16_t)q;
}

int fit_frame_ms_x10(int out_bits, bool out_float, int out_channels,
                     int requested_ms_x10, int out_rate)
{
    const int bps = out_float ? 4 : std::clamp(out_bits / 8, 1, 4);
    const int channels = out_channels > 0 ? out_channels : 2;
    const int rate = out_rate > 0 ? out_rate : 48000;
    int ms = requested_ms_x10 > 0 ? requested_ms_x10 : 75;
    const int max_frames = (int)(kMaxPayload / (size_t)(channels * bps));
    // 0.5 ms steps keep frame_samples exact at 48 kHz (48 samples per 0.1 ms => x.5 ms = *240).
    if (ms % 5 != 0) {
        ms = (ms / 5) * 5;
    }
    if (ms <= 0) {
        ms = 5;
    }
    while (ms > 5 && (rate * ms) / 10000 > max_frames) {
        ms -= 5;
    }
    // Last resort for extreme layouts: the smallest step that still fits at least one frame.
    while (ms > 1 && (rate * ms) / 10000 > max_frames) {
        ms--;
    }
    return ms > 0 ? ms : 1;
}

struct framer::soxr_state {
    soxr_t handle = nullptr;
    ~soxr_state()
    {
        if (handle) {
            soxr_delete(handle);
        }
    }
};

framer::framer() = default;
framer::~framer() = default;

bool framer::configure(const native_format& native, int out_rate, int out_channels,
                       int out_bits, bool out_float,
                       bool opus, int frame_ms_x10, int opus_bitrate, frame_cb cb,
                       bool adaptive_drift)
{
    if (native.channels < 1 || native.sample_rate <= 0) {
        return false;
    }
    _in_rate = native.sample_rate;
    _in_channels = native.channels;
    _in_bits = native.bits;
    _in_block_align = native.block_align;
    if (_in_block_align <= 0) {
        _in_block_align = _in_channels * std::max(1, _in_bits / 8);
    }
    _in_is_float = native.is_float;
    _in_is_16 = false;
    if (!_in_is_float && _in_bits == 16) {
        _in_is_16 = true;
    }

    _out_rate = out_rate > 0 ? out_rate : 48000;
    _out_channels = out_channels > 0 ? out_channels : 2;
    _opus = opus;
    _opus_bitrate = opus_bitrate > 0 ? opus_bitrate : 160000;
    // Opus always encodes 16-bit PCM internally; bit-depth selection applies to PCM v2 only.
    _out_bits = _opus ? 16 : std::clamp(out_bits, 8, 32);
    _out_is_float = _opus ? false : out_float;
    if (!(_out_bits == 8 || _out_bits == 16 || _out_bits == 24 || _out_bits == 32) ||
        (_out_is_float && _out_bits != 32)) {
        return false;
    }
    _out_bytes = _out_bits / 8;
    _frame_ms_x10 = _opus
                        ? (frame_ms_x10 > 0 ? frame_ms_x10 : 100)
                        : fit_frame_ms_x10(_out_bits, _out_is_float, _out_channels,
                                           frame_ms_x10, _out_rate);
    _frame_samples = _out_rate * _frame_ms_x10 / 10000;
    if (_frame_samples <= 0) {
        return false;
    }
    _frame_bytes = _frame_samples * _out_channels * _out_bytes;
    // Opus frames carry a compressed packet (the carry holds 1920 B of PCM = 480 stereo
    // samples); only PCM mode puts frame_bytes directly into a 1454 B datagram.
    if (_frame_bytes <= 0 || (!_opus && (size_t)_frame_bytes > kMaxPayload)) {
        return false;
    }
    _cb = std::move(cb);
    // Pre-size every buffer push() can touch: the microphone callback runs on CoreAudio's
    // realtime thread, so its normal slice path must never resize a vector or create a soxr
    // handle. 32768 input frames (~0.68 s at 48 kHz) is far beyond any audio slice (slices are
    // typically 128-1024 frames; the mic backend requests MaximumFramesPerSlice 8192); an
    // unusually huge push still grows safely instead of being rejected.
    constexpr size_t kPreallocInFrames = 32768;
    const size_t out_reserve_frames =
        (size_t)std::ceil((double)kPreallocInFrames *
                          std::max(1.0, (double)_out_rate / (double)_in_rate)) +
        8192;
    _carry.reserve(kPreallocInFrames * (size_t)_out_channels * (size_t)_out_bytes +
                   (size_t)_frame_bytes * 4);
    _carry_read = 0;
    _f32_in.reserve(kPreallocInFrames * 2);
    _f32_out.reserve(out_reserve_frames * 2);
    _seq = 0;
    _ts = 0;
    _first_frame = true;
    _opus_errors = 0;
    _adaptive_drift.store(adaptive_drift, std::memory_order_relaxed);
    _soxr.reset();
    _resampler_in_rate = 0.0;
    _resampler_vr = false;
    _resampler_drift_ppm = 0;

    if (_opus) {
        _opus_enc = std::make_unique<opus_encoder>();
        if (!_opus_enc->create(_out_rate, _out_channels, _opus_bitrate, false)) {
            _opus_enc.reset();
            return false;
        }
    } else {
        _opus_enc.reset();
    }
    // Create the resampler here (control thread) whenever this configuration will need one.
    // push() still calls ensure_resampler() for drift/rate changes, but the usual v2 path never
    // enters soxr_create/delete on the audio thread.
    const int initial_drift = _drift_ppm.load(std::memory_order_relaxed);
    const bool need_resample = _adaptive_drift.load(std::memory_order_relaxed) ||
                               !(_in_rate == _out_rate && initial_drift == 0);
    if (need_resample && !ensure_resampler(initial_drift)) {
        _soxr.reset();
        _opus_enc.reset();
        return false;
    }
    return true;
}

#ifdef _WINDOWS
bool framer::configure(const WAVEFORMATEX* wfx, int out_rate, int out_channels,
                       int out_bits, bool out_float,
                       bool opus, int frame_ms_x10, int opus_bitrate, frame_cb cb,
                       bool adaptive_drift)
{
    if (!wfx) {
        return false;
    }
    native_format native;
    native.sample_rate = (int)wfx->nSamplesPerSec;
    native.channels = (int)wfx->nChannels;
    native.bits = (int)wfx->wBitsPerSample;
    native.block_align = (int)wfx->nBlockAlign;
    native.is_float = wfx->wFormatTag == WAVE_FORMAT_IEEE_FLOAT;
    if (wfx->wFormatTag == WAVE_FORMAT_EXTENSIBLE && wfx->cbSize >= 22) {
        const auto* ext = reinterpret_cast<const WAVEFORMATEXTENSIBLE*>(wfx);
        // KSDATAFORMAT_SUBTYPE_IEEE_FLOAT = 00000003-..., KSDATAFORMAT_SUBTYPE_PCM = 00000001-...
        // (GUID Data1 check avoids pulling ksmedia.h / INITGUID into this translation unit).
        if (ext->SubFormat.Data1 == 3) {
            native.is_float = true;
        } else if (ext->SubFormat.Data1 == 1) {
            native.is_float = false;
        }
    }
    return configure(native, out_rate, out_channels, out_bits, out_float, opus, frame_ms_x10,
                     opus_bitrate, std::move(cb), adaptive_drift);
}
#endif // _WINDOWS

void framer::reset()
{
    _seq = 0;
    _ts = 0;
    _first_frame = true;
    _opus_errors = 0;
    _carry.clear();
    _carry_read = 0;
    _soxr.reset();
    _resampler_in_rate = 0.0;
    _resampler_vr = false;
    _resampler_drift_ppm = 0;
}

void framer::set_drift_ppm(int ppm)
{
    _drift_ppm.store(std::clamp(ppm, -500, 500), std::memory_order_relaxed);
}

void framer::set_adaptive_drift(bool enabled)
{
    _adaptive_drift.store(enabled, std::memory_order_relaxed);
}

bool framer::ensure_resampler(int drift_ppm)
{
    if (!_soxr) {
        _soxr = std::make_unique<soxr_state>();
    }
    const double base_ratio = (double)_in_rate / (double)_out_rate;
    if (_adaptive_drift.load(std::memory_order_relaxed)) {
        // Variable-rate resampler: ratio changes are slewed in-place (no handle recreation,
        // no filter-state reset), so closed-loop clock-drift correction never clicks.
        if (!_soxr->handle || !_resampler_vr || _resampler_in_rate != (double)_in_rate) {
            if (_soxr->handle) {
                soxr_delete(_soxr->handle);
                _soxr->handle = nullptr;
            }
            soxr_error_t err = nullptr;
            soxr_quality_spec_t q = soxr_quality_spec(SOXR_HQ, SOXR_VR);
            // The create-time input/output ratio is the maximum I/O ratio: leave 600 ppm
            // headroom above nominal for the ±300..500 ppm correction range.
            _soxr->handle = soxr_create((double)_in_rate * 1.0006, (double)_out_rate,
                                        (unsigned)_out_channels, &err, nullptr, &q, nullptr);
            if (!_soxr->handle) {
                _resampler_in_rate = 0.0;
                _resampler_vr = false;
                return false;
            }
            _resampler_in_rate = _in_rate;
            _resampler_vr = true;
            _resampler_drift_ppm = drift_ppm;
            const double ratio = std::clamp(base_ratio * (1.0 + (double)drift_ppm / 1000000.0),
                                            base_ratio * 0.9990, base_ratio * 1.0006);
            soxr_set_io_ratio(_soxr->handle, ratio, 0);
        } else if (drift_ppm != _resampler_drift_ppm) {
            const double ratio = std::clamp(base_ratio * (1.0 + (double)drift_ppm / 1000000.0),
                                            base_ratio * 0.9990, base_ratio * 1.0006);
            // Slew over ~2048 output frames (~43 ms): smooth, inaudible pitch/latency nudge.
            soxr_set_io_ratio(_soxr->handle, ratio, 2048);
            _resampler_drift_ppm = drift_ppm;
        }
        return true;
    }
    const double in_rate = (double)_in_rate * (1.0 + (double)drift_ppm / 1000000.0);
    if (_soxr->handle && !_resampler_vr && std::abs(_resampler_in_rate - in_rate) < 1e-6) {
        return true;
    }
    if (_soxr->handle) {
        soxr_delete(_soxr->handle);
        _soxr->handle = nullptr;
    }
    soxr_error_t err = nullptr;
    // Defaults are SOXR_FLOAT32_I / SOXR_FLOAT32_I at SOXR_HQ quality.
    _soxr->handle = soxr_create(in_rate, (double)_out_rate, (unsigned)_out_channels, &err, nullptr, nullptr, nullptr);
    if (!_soxr->handle) {
        _resampler_in_rate = 0.0;
        _resampler_vr = false;
        return false;
    }
    _resampler_in_rate = in_rate;
    _resampler_vr = false;
    return true;
}

void framer::emit_frame(const uint8_t* payload, size_t payload_len, const uint8_t* pcm, size_t pcm_len, uint8_t flags)
{
    if (!_cb) {
        return;
    }
    if (_first_frame) {
        flags |= kFlagReset;
        _first_frame = false;
    }
    uint8_t frame[kMaxDatagram];
    write_header(frame, _seq, _ts, flags, (uint16_t)payload_len);
    if (payload_len > 0) {
        std::memcpy(frame + kHeaderSize, payload, payload_len);
    }
    _cb(frame, kHeaderSize + payload_len, pcm, pcm_len, flags);
    _seq++;
    _ts += (uint32_t)_frame_samples;
}

void framer::push(const uint8_t* data, size_t bytes, bool silent)
{
    if (!_cb || bytes == 0) {
        return;
    }
    if (!data && !silent) {
        return;
    }
    if (_in_block_align <= 0) {
        return;
    }
    const size_t in_frames = bytes / (size_t)_in_block_align;
    if (in_frames == 0) {
        return;
    }

    const int drift = _drift_ppm.load(std::memory_order_relaxed);
    const bool need_resample = _adaptive_drift.load(std::memory_order_relaxed) || !(_in_rate == _out_rate && drift == 0);

    // ---- Fast path: native 16-bit PCM, already 48 kHz, no drift, output 16-bit.
    if (_out_bits == 16 && !_out_is_float && _in_is_16 && !need_resample &&
        _out_channels == 2 && (_in_channels == 1 || _in_channels == 2)) {
        const auto* src = reinterpret_cast<const int16_t*>(data);
        const size_t out_bytes = in_frames * 2 * 2;
        const size_t old = _carry.size();
        _carry.resize(old + out_bytes);
        auto* dst = reinterpret_cast<int16_t*>(_carry.data() + old);
        if (silent || !src) {
            std::memset(dst, 0, out_bytes);
        } else if (_in_channels == 2) {
            std::memcpy(dst, src, out_bytes);
        } else {
            for (size_t i = 0; i < in_frames; i++) {
                dst[i * 2] = src[i];
                dst[i * 2 + 1] = src[i];
            }
        }
    } else {
        // ---- General path: decode native samples -> float32 stereo -> optional soxr -> int16.
        _f32_in.resize(in_frames * 2);
        float* fin = _f32_in.data();
        if (silent || !data) {
            std::memset(fin, 0, in_frames * 2 * sizeof(float));
        } else {
            const uint8_t* p = data;
            const int bps = _in_block_align / std::max(1, _in_channels);
            for (size_t i = 0; i < in_frames; i++) {
                float l = 0.0f;
                float r = 0.0f;
                for (int c = 0; c < _in_channels; c++) {
                    float v = 0.0f;
                    if (_in_is_float) {
                        if (_in_bits == 64) {
                            double d = 0;
                            std::memcpy(&d, p, sizeof(d));
                            v = (float)d;
                            p += 8;
                        } else {
                            std::memcpy(&v, p, sizeof(v));
                            p += 4;
                        }
                    } else if (_in_bits == 8) {
                        v = ((int)p[0] - 128) / 128.0f;
                        p += 1;
                    } else if (_in_bits == 16) {
                        int16_t s = 0;
                        std::memcpy(&s, p, sizeof(s));
                        v = s / 32768.0f;
                        p += 2;
                    } else if (_in_bits == 24) {
                        const uint8_t b0 = p[0], b1 = p[1], b2 = p[2];
                        int32_t s = (int32_t)(b0 | (b1 << 8) | (b2 << 16));
                        if (s & 0x800000) {
                            s |= ~0xFFFFFF;
                        }
                        v = s / 8388608.0f;
                        p += 3;
                    } else if (_in_bits == 32) {
                        int32_t s = 0;
                        std::memcpy(&s, p, sizeof(s));
                        v = s / 2147483648.0f;
                        p += 4;
                    } else {
                        p += bps;
                    }
                    if (c == 0) {
                        l = v;
                    } else if (c == 1) {
                        r = v;
                    }
                }
                if (_in_channels == 1) {
                    r = l;
                }
                fin[i * 2] = l;
                fin[i * 2 + 1] = r;
            }
        }

        const float* use = fin;
        size_t use_frames = in_frames;
        if (need_resample) {
            const double in_rate = (double)_in_rate * (1.0 + (double)drift / 1000000.0);
            // With a resampler active the output is EXACTLY what soxr produced this call; when
            // soxr is still filling its filter delay (odone == 0) output must be zero, not the
            // raw input (feeding fin again would duplicate audio and play 1.4x too fast).
            use_frames = 0;
            if (ensure_resampler(drift)) {
                const size_t out_cap_frames = (size_t)((double)in_frames * (double)_out_rate / in_rate) + 4096;
                _f32_out.resize(out_cap_frames * 2);
                size_t idone = 0;
                size_t odone = 0;
                soxr_error_t err = soxr_process(_soxr->handle, fin, in_frames, &idone,
                                                _f32_out.data(), out_cap_frames, &odone);
                if (!err && odone > 0) {
                    use = _f32_out.data();
                    use_frames = odone;
                }
            }
        }

        // Float -> selected PCM sample format (48 kHz stereo little-endian).
        const size_t samples = use_frames * (size_t)_out_channels;
        const size_t old = _carry.size();
        _carry.resize(old + samples * (size_t)_out_bytes);
        uint8_t* dst8 = _carry.data() + old;
        thread_local uint32_t rng = 0x9e3779b9u;
        if (_out_is_float) {
            auto* d = reinterpret_cast<float*>(dst8);
            for (size_t i = 0; i < samples; i++) {
                d[i] = silent ? 0.0f : std::clamp(use[i], -1.0f, 1.0f);
            }
        } else if (_out_bits == 16) {
            // 16-bit stereo (TPDF dither unless the source already was 16-bit at this rate).
            const bool skip_dither = _in_is_16 && !need_resample;
            auto* d = reinterpret_cast<int16_t*>(dst8);
            for (size_t i = 0; i < samples; i++) {
                if (silent) {
                    d[i] = 0;
                } else if (skip_dither) {
                    const float clamped = std::clamp(use[i], -1.0f, 1.0f);
                    long q = std::lrintf(clamped * 32767.0f);
                    d[i] = (int16_t)std::clamp<long>(q, -32768, 32767);
                } else {
                    d[i] = float_to_s16_dither(use[i], rng);
                }
            }
        } else if (_out_bits == 8) {
            // Unsigned 8-bit (0x80 = silence) with TPDF dither; audible hiss is the encoding,
            // half the bytes of 16-bit.
            for (size_t i = 0; i < samples; i++) {
                if (silent) {
                    dst8[i] = 0x80;
                } else {
                    const float clamped = std::clamp(use[i], -1.0f, 1.0f);
                    const float r1 = uniform01(rng);
                    const float r2 = uniform01(rng);
                    long q = std::lrintf(clamped * 127.0f + (r1 - r2));
                    q = std::clamp<long>(q, -128, 127);
                    dst8[i] = (uint8_t)(q + 128);
                }
            }
        } else if (_out_bits == 24) {
            for (size_t i = 0; i < samples; i++) {
                int32_t q = 0;
                if (!silent) {
                    const float clamped = std::clamp(use[i], -1.0f, 1.0f);
                    long v = std::lrintf(clamped * 8388607.0f);
                    q = (int32_t)std::clamp<long>(v, -8388608, 8388607);
                }
                const uint32_t u = (uint32_t)q;
                uint8_t* d = dst8 + i * 3;
                d[0] = (uint8_t)(u & 0xFF);
                d[1] = (uint8_t)((u >> 8) & 0xFF);
                d[2] = (uint8_t)((u >> 16) & 0xFF);
            }
        } else { // 32-bit signed PCM
            for (size_t i = 0; i < samples; i++) {
                int32_t q = 0;
                if (!silent) {
                    const double clamped = (double)std::clamp(use[i], -1.0f, 1.0f);
                    const long long v = std::llrint(clamped * 2147483647.0);
                    q = (int32_t)std::clamp<long long>(v, -2147483648LL, 2147483647LL);
                }
                const uint32_t u = (uint32_t)q;
                uint8_t* d = dst8 + i * 4;
                d[0] = (uint8_t)(u & 0xFF);
                d[1] = (uint8_t)((u >> 8) & 0xFF);
                d[2] = (uint8_t)((u >> 16) & 0xFF);
                d[3] = (uint8_t)((u >> 24) & 0xFF);
            }
        }
    }

    // ---- Drain the carry into whole frames. Frames are consumed with a read index and the
    // remaining tail is compacted once per push(): no erase/memmove per frame on this path.
    while (_carry.size() - _carry_read >= (size_t)_frame_bytes) {
        const auto* pcm_bytes = _carry.data() + _carry_read;
        const auto* pcm16 = reinterpret_cast<const int16_t*>(pcm_bytes);
        if (_opus) {
            if (_opus_enc) {
                uint8_t packet[kMaxPayload];
                const int n = _opus_enc->encode(pcm16, _frame_samples, packet, (int)sizeof(packet));
                if (n > 0) {
                    emit_frame(packet, (size_t)n, pcm_bytes, (size_t)_frame_bytes, (uint8_t)(kFlagOpus));
                } else if (++_opus_errors == 1 || (_opus_errors % 500) == 0) {
                    spdlog::warn("opus encode failed ({} times), dropping frame", _opus_errors);
                }
            }
        } else {
            uint8_t flags = 0;
            const uint8_t silence_byte = (_out_bits == 8 && !_out_is_float) ? 0x80 : 0x00;
            bool all_silence = true;
            for (size_t i = 0; i < (size_t)_frame_bytes; i++) {
                if (pcm_bytes[i] != silence_byte) {
                    all_silence = false;
                    break;
                }
            }
            if (all_silence) {
                flags |= kFlagSilence;
            }
            emit_frame(pcm_bytes, (size_t)_frame_bytes, pcm_bytes, (size_t)_frame_bytes, flags);
        }
        _carry_read += (size_t)_frame_bytes;
    }
    if (_carry_read > 0) {
        const size_t remain = _carry.size() - _carry_read;
        if (remain == 0) {
            _carry.clear();
        } else {
            std::memmove(_carry.data(), _carry.data() + _carry_read, remain);
            _carry.resize(remain);
        }
        _carry_read = 0;
    }
}

} // namespace pcm_v2
