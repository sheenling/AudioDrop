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

#ifndef PCM_V2_HPP
#define PCM_V2_HPP

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <vector>

#ifdef _WINDOWS
typedef struct tWAVEFORMATEX WAVEFORMATEX;
#endif
class opus_encoder;

namespace pcm_v2 {

constexpr size_t kHeaderSize = 14;
constexpr uint16_t kMagic = 0x4441;
constexpr uint8_t kVersion = 2;
/** One datagram including the 14-byte header: 1492 MTU - 20 IP - 8 UDP = 1464 max payload, 10 B slack. */
constexpr size_t kMaxDatagram = 1454;
constexpr size_t kMaxPayload = kMaxDatagram - kHeaderSize; // 1440

enum : uint8_t {
    kFlagReset = 0x01,    // stream reset / first frame
    kFlagSilence = 0x02,  // all-zero payload
    kFlagFec = 0x04,      // redundant / FEC payload (reserved)
    kFlagOpus = 0x08,     // payload is an Opus packet
};

struct header {
    uint32_t seq = 0;
    uint32_t ts = 0;
    uint8_t flags = 0;
    uint16_t payload_len = 0;
};

/** Writes the 14-byte little-endian frame header. */
void write_header(uint8_t out[kHeaderSize], uint32_t seq, uint32_t ts, uint8_t flags, uint16_t payload_len);

/**
 * Validates and parses a frame header. Requires magic, version 2, payload_len <= 1440 and
 * 14 + payload_len <= 1454 (and <= len when len is a complete datagram; pass len = 14+payload_len
 * for a prefix parse).
 */
bool parse_header(const uint8_t* data, size_t len, header& out);

inline int32_t seq_diff(uint32_t a, uint32_t b)
{
    return (int32_t)(a - b);
}

inline bool seq_newer(uint32_t a, uint32_t b)
{
    return seq_diff(a, b) > 0;
}

/** Uniform [0, 1) xorshift32; state must be non-zero. */
inline float uniform01(uint32_t& rng)
{
    rng ^= rng << 13;
    rng ^= rng >> 17;
    rng ^= rng << 5;
    return (float)(rng >> 8) * (1.0f / 16777216.0f);
}

/**
 * Float [-1, 1] -> signed 16-bit with TPDF dither (triangular, ±1 LSB peak-to-peak, i.e.
 * (r1 - r2)). Adds the dither exactly once on the PC; the phone never quantises again.
 */
int16_t float_to_s16_dither(float f, uint32_t& rng);

/**
 * Clamps the requested PCM frame length (tenths of ms) so one encoded frame fits in a single
 * 1454-byte datagram (14-byte header + 1440 payload). Bit depths above 16-bit need smaller
 * frames: 24-bit stereo -> 5 ms, 32-bit/float stereo -> 3.5 ms (168 frames). Frame samples are
 * always exact for the returned value at 48 kHz. `out_bits` is 8/16/24/32 (float implies 32).
 */
int fit_frame_ms_x10(int out_bits, bool out_float, int out_channels,
                     int requested_ms_x10, int out_rate = 48000);

/**
 * Platform-neutral description of the native capture stream (interleaved little-endian PCM).
 * The capture backends on macOS (ScreenCaptureKit / AUHAL) and the unit tests describe their
 * input with this; the Windows WASAPI backend keeps its WAVEFORMATEX overload below.
 */
struct native_format {
    int sample_rate = 48000;
    int channels = 2;
    int bits = 32;
    int block_align = 8;   // 0 = derived from channels * bits / 8
    bool is_float = true;
};

/**
 * Turns native capture blocks (typically 10 ms) into fixed PCM v2 frames (7.5 ms default)
 * or 10 ms Opus frames. Handles native format conversion -> 48 kHz / 16-bit / stereo, channel
 * mapping, optional soxr resampling (rate mismatch or clock drift) and the sample carry across
 * capture-block boundaries.
 *
 * `push()` runs on the capture thread (or the platform's audio callback queue); the frame
 * callback is invoked synchronously on that thread. configure/reset are expected before the
 * capture thread starts.
 */
class framer {
public:
    using frame_cb = std::function<void(const uint8_t* frame, size_t frame_len,
                                        const uint8_t* pcm, size_t pcm_len, uint8_t flags)>;

    framer();
    ~framer();

    /** Platform-neutral setup (macOS backends, unit tests). */
    bool configure(const native_format& native, int out_rate, int out_channels,
                   int out_bits, bool out_float,
                   bool opus, int frame_ms_x10, int opus_bitrate, frame_cb cb,
                   bool adaptive_drift = false);
#ifdef _WINDOWS
    /** WASAPI setup: extracts the format fields from a WAVEFORMATEX and forwards to the above. */
    bool configure(const WAVEFORMATEX* native, int out_rate, int out_channels,
                   int out_bits, bool out_float,
                   bool opus, int frame_ms_x10, int opus_bitrate, frame_cb cb,
                   bool adaptive_drift = false);
#endif
    void push(const uint8_t* data, size_t bytes, bool silent);
    void set_drift_ppm(int ppm);
    void set_adaptive_drift(bool enabled);
    void reset();

    int frame_samples() const { return _frame_samples; }
    int frame_bytes() const { return _frame_bytes; }
    int frame_ms_x10() const { return _frame_ms_x10; }
    int output_rate() const { return _out_rate; }
    int output_channels() const { return _out_channels; }
    int output_bits() const { return _out_bits; }
    bool output_float() const { return _out_is_float; }
    int output_bytes() const { return _out_bytes; }

private:
    bool ensure_resampler(int drift_ppm);

    int _in_rate = 48000;
    int _in_channels = 2;
    int _in_bits = 32;
    int _in_block_align = 8;
    bool _in_is_float = true;
    bool _in_is_16 = false;
    int _in_subformat = 0;
    int _out_rate = 48000;
    int _out_channels = 2;
    int _out_bits = 16;
    bool _out_is_float = false;
    int _out_bytes = 2;
    int _frame_samples = 360;
    int _frame_bytes = 1440;
    int _frame_ms_x10 = 75;
    bool _opus = false;
    int _opus_bitrate = 160000;
    std::atomic<bool> _adaptive_drift{ false };

    frame_cb _cb;
    std::vector<uint8_t> _carry;
    size_t _carry_read = 0;
    std::vector<float> _f32_in;
    std::vector<float> _f32_out;
    std::vector<int16_t> _i16_tmp;

    struct soxr_state;
    std::unique_ptr<soxr_state> _soxr;
    std::unique_ptr<opus_encoder> _opus_enc;

    uint32_t _seq = 0;
    uint32_t _ts = 0;
    bool _first_frame = true;
    uint32_t _opus_errors = 0;
    std::atomic<int> _drift_ppm{ 0 };
    double _resampler_in_rate = 0.0;
    bool _resampler_vr = false;
    int _resampler_drift_ppm = 0;

    void emit_frame(const uint8_t* payload, size_t payload_len, const uint8_t* pcm, size_t pcm_len, uint8_t flags);
};

} // namespace pcm_v2

#endif // PCM_V2_HPP
