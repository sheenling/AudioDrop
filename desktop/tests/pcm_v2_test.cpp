// Unit tests for pcm_v2 header / TPDF dither / framer carry / jitter buffer.
// Built as the optional pcm_v2_test target (not installed).

#include "pcm_v2.hpp"
#include "uplink_jitter.hpp"
#include "opus_codec.hpp"

#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>

static pcm_v2::native_format native_pcm(int rate, int channels, int bits, bool is_float = false)
{
    pcm_v2::native_format f;
    f.sample_rate = rate;
    f.channels = channels;
    f.bits = bits;
    f.block_align = channels * (bits / 8);
    f.is_float = is_float;
    return f;
}

static int g_failures = 0;

#define CHECK(cond)                                                       \
    do {                                                                  \
        if (!(cond)) {                                                    \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
            ++g_failures;                                                 \
        }                                                                 \
    } while (0)

static void test_header()
{
    uint8_t buf[14];
    uint8_t full[14 + 1440]{};
    pcm_v2::write_header(buf, 0, 0, 0, 1440);
    CHECK(buf[0] == 0x41 && buf[1] == 0x44);
    CHECK(buf[2] == 2);
    pcm_v2::write_header(buf, 0x12345678u, 0x9abcdef0u, pcm_v2::kFlagReset | pcm_v2::kFlagOpus, 1440);
    std::memcpy(full, buf, 14);
    pcm_v2::header h;
    CHECK(pcm_v2::parse_header(full, sizeof(full), h));
    CHECK(h.seq == 0x12345678u);
    CHECK(h.ts == 0x9abcdef0u);
    CHECK(h.flags == (pcm_v2::kFlagReset | pcm_v2::kFlagOpus));
    CHECK(h.payload_len == 1440);
    // bad magic / version / length
    full[0] = 0;
    CHECK(!pcm_v2::parse_header(full, sizeof(full), h));
    full[0] = 0x41;
    full[2] = 1;
    CHECK(!pcm_v2::parse_header(full, sizeof(full), h));
    full[2] = 2;
    pcm_v2::write_header(full, 1, 2, 0, 1441);
    CHECK(!pcm_v2::parse_header(full, sizeof(full), h));
    // seq wrap-around uses signed difference
    CHECK(pcm_v2::seq_newer(0u, 0xffffffffu));
    CHECK(!pcm_v2::seq_newer(0xffffffffu, 0u));
}

static void test_tpdf()
{
    uint32_t rng = 0x12345678u;
    // DC 0: dither stays inside ±1 LSB and produces both signs over time.
    int pos = 0, neg = 0;
    for (int i = 0; i < 100000; i++) {
        int16_t v = pcm_v2::float_to_s16_dither(0.0f, rng);
        CHECK(v >= -1 && v <= 1);
        if (v > 0) pos++;
        if (v < 0) neg++;
    }
    CHECK(pos > 10000 && neg > 10000);
    // Full-scale does not wrap.
    for (int i = 0; i < 1000; i++) {
        CHECK(pcm_v2::float_to_s16_dither(1.0f, rng) >= 32766);
        CHECK(pcm_v2::float_to_s16_dither(-1.0f, rng) <= -32766);
        CHECK(pcm_v2::float_to_s16_dither(4.0f, rng) >= 32766);
        CHECK(pcm_v2::float_to_s16_dither(-4.0f, rng) <= -32766);
    }
    // 1 kHz sine SNR should be near the theoretical 16-bit range.
    double sig = 0.0, noise = 0.0;
    for (int i = 0; i < 48000; i++) {
        double x = 0.5 * std::sin(2.0 * 3.14159265358979 * 1000.0 * i / 48000.0);
        int16_t q = pcm_v2::float_to_s16_dither((float)x, rng);
        double got = q / 32768.0;
        sig += x * x;
        noise += (got - x) * (got - x);
    }
    double snr = 10.0 * std::log10(sig / (noise + 1e-30));
    CHECK(snr > 85.0);
}

static void test_framer_carry()
{
    const auto wfx = native_pcm(48000, 2, 16);

    int frames = 0;
    uint32_t last_seq = 0;
    uint32_t last_ts = 0;
    bool first = true;
    size_t bad_len = 0;
    size_t payload_total = 0;

    pcm_v2::framer fr;
    bool ok = fr.configure(wfx, 48000, 2, 16, false, false, 75, 160000,
                           [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t flags) {
                               (void)pcm;
                               if (frame_len != 14 + 1440 || pcm_len != 1440) {
                                   bad_len++;
                               }
                               pcm_v2::header h;
                               if (!pcm_v2::parse_header(frame, frame_len, h)) {
                                   bad_len++;
                                   return;
                               }
                               if (first) {
                                   if (!(flags & pcm_v2::kFlagReset)) {
                                       bad_len++;
                                   }
                                   first = false;
                               }
                               if (last_seq + 1 != h.seq && frames > 0) {
                                   bad_len++;
                               }
                               if (last_ts + 360 != h.ts && frames > 0) {
                                   bad_len++;
                               }
                               last_seq = h.seq;
                               last_ts = h.ts;
                               frames++;
                               payload_total += pcm_len;
                           });
    CHECK(ok);
    // 100 blocks of 480 frames (10 ms) = 1 s = 133.33 frames of 360.
    std::vector<int16_t> block(480 * 2);
    for (int b = 0; b < 100; b++) {
        for (int i = 0; i < 480 * 2; i++) {
            block[i] = (int16_t)((b * 480 * 2 + i) & 0x7fff);
        }
        fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * 2, false);
    }
    CHECK(bad_len == 0);
    CHECK(frames == 133);
    CHECK(payload_total == 133u * 1440u);
    // One more block should produce the 134th (leftover 120 frames + 240 new).
    fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * 2, false);
    CHECK(frames == 134);

    // Silent blocks continue seq/ts and carry the silence flag.
    int silent_frames = 0;
    pcm_v2::framer fr2;
    CHECK(fr2.configure(wfx, 48000, 2, 16, false, false, 75, 160000,
                        [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t flags) {
                            (void)pcm;
                            (void)pcm_len;
                            pcm_v2::header h;
                            if (pcm_v2::parse_header(frame, frame_len, h) && (flags & pcm_v2::kFlagSilence)) {
                                silent_frames++;
                            }
                        }));
    for (int b = 0; b < 3; b++) {
        fr2.push(nullptr, 480 * 4, true);
    }
    CHECK(silent_frames == 4);
}

static void test_framer_resample()
{
    const auto wfx = native_pcm(44100, 2, 16);

    size_t payload_total = 0;
    pcm_v2::framer fr;
    CHECK(fr.configure(wfx, 48000, 2, 16, false, false, 75, 160000,
                       [&](const uint8_t*, size_t, const uint8_t*, size_t pcm_len, uint8_t) { payload_total += pcm_len; }));
    std::vector<int16_t> block(441 * 2, 1000); // 10 ms at 44.1 kHz
    for (int b = 0; b < 100; b++) {
        fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * 2, false);
    }
    // 1 s -> ~133 frames; tolerate filter delay not flushed at the tail.
    CHECK(payload_total >= 130u * 1440u && payload_total <= 134u * 1440u);
}

static void test_framer_bitdepths()
{
    // Frame-length fitting: 24-bit stereo fits 5 ms (240*6=1440), 32-bit/float stereo 3.5 ms
    // (168*8=1344); 16-bit clamps 10 ms to 7.5 ms; 8-bit leaves 10 ms.
    CHECK(pcm_v2::fit_frame_ms_x10(16, false, 2, 75) == 75);
    CHECK(pcm_v2::fit_frame_ms_x10(16, false, 2, 100) == 75);
    CHECK(pcm_v2::fit_frame_ms_x10(8, false, 2, 100) == 100);
    CHECK(pcm_v2::fit_frame_ms_x10(24, false, 2, 75) == 50);
    CHECK(pcm_v2::fit_frame_ms_x10(32, false, 2, 75) == 35);
    CHECK(pcm_v2::fit_frame_ms_x10(32, true, 2, 75) == 35);

    const auto wfx = native_pcm(48000, 2, 16);

    std::vector<int16_t> block(480 * 2, 16384); // +0.5 full-scale

    // 8-bit: 7.5 ms frames are 360 samples * 2 ch = 720 bytes; 0x80 is silence.
    int frames = 0, bad = 0, silent_flags = 0;
    size_t payload_len = 0;
    uint8_t first_payload[720]{};
    pcm_v2::framer fr8;
    CHECK(fr8.configure(wfx, 48000, 2, 8, false, false, 75, 160000,
                        [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t flags) {
                            pcm_v2::header h;
                            if (!pcm_v2::parse_header(frame, frame_len, h) || h.payload_len != 720 ||
                                pcm_len != 720 || frame_len != 14 + 720) {
                                bad++;
                            }
                            if (frames == 0) {
                                std::memcpy(first_payload, pcm, 720);
                            }
                            if (flags & pcm_v2::kFlagSilence) {
                                silent_flags++;
                            }
                            payload_len = pcm_len;
                            frames++;
                        }));
    CHECK(fr8.frame_ms_x10() == 75 && fr8.output_bytes() == 1 && fr8.frame_bytes() == 720);
    for (int b = 0; b < 3; b++) {
        fr8.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * 2, false);
    }
    CHECK(frames == 4 && bad == 0 && payload_len == 720);
    // +0.5 -> roughly 0.5*127 + 128 = 191.5 (dither ±1).
    CHECK(first_payload[0] >= 190 && first_payload[0] <= 193);
    CHECK(first_payload[1] >= 190 && first_payload[1] <= 193);

    // 8-bit silence payload must be 0x80, not 0x00.
    pcm_v2::framer fr8s;
    CHECK(fr8s.configure(wfx, 48000, 2, 8, false, false, 75, 160000,
                         [&](const uint8_t*, size_t, const uint8_t* pcm, size_t pcm_len, uint8_t flags) {
                             if (!(flags & pcm_v2::kFlagSilence) || pcm_len != 720) {
                                 bad++;
                                 return;
                             }
                             for (size_t i = 0; i < pcm_len; i++) {
                                 if (pcm[i] != 0x80) {
                                     bad++;
                                     return;
                                 }
                             }
                             silent_flags++;
                         }));
    silent_flags = 0;
    for (int b = 0; b < 3; b++) {
        fr8s.push(nullptr, 480 * 4, true);
    }
    CHECK(silent_flags == 4 && bad == 0);

    // 24-bit: 5 ms frames (240 samples * 2 ch * 3 B = 1440 B), 1 s of 48 kHz input -> 240 frames.
    frames = 0;
    pcm_v2::framer fr24;
    CHECK(fr24.configure(wfx, 48000, 2, 24, false, false, 75, 160000,
                         [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t) {
                             pcm_v2::header h;
                             if (!pcm_v2::parse_header(frame, frame_len, h) || h.payload_len != 1440 ||
                                 pcm_len != 1440 || frame_len != 14 + 1440) {
                                 bad++;
                                 return;
                             }
                             // +0.5 -> 0x400000 little-endian: 00 00 40
                             if (frames == 0) {
                                 CHECK(pcm[0] == 0x00 && pcm[1] == 0x00 && pcm[2] == 0x40);
                             }
                             frames++;
                         }));
    CHECK(fr24.frame_ms_x10() == 50 && fr24.frame_bytes() == 1440 && fr24.output_bits() == 24);
    for (int b = 0; b < 10; b++) { // 10 * 10 ms = 100 ms
        fr24.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * 2, false);
    }
    CHECK(frames == 20 && bad == 0);

    // 32-bit float: 3.5 ms frames (168 samples * 2 ch * 4 B = 1344 B); check exact 0.5f bytes.
    frames = 0;
    pcm_v2::framer frf;
    CHECK(frf.configure(wfx, 48000, 2, 32, true, false, 75, 160000,
                        [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t) {
                            pcm_v2::header h;
                            if (!pcm_v2::parse_header(frame, frame_len, h) || h.payload_len != 1344 ||
                                pcm_len != 1344 || frame_len != 14 + 1344) {
                                bad++;
                                return;
                            }
                            if (frames == 0) {
                                float v = 0;
                                std::memcpy(&v, pcm, sizeof(v));
                                CHECK(std::fabs(v - 0.5f) < 1e-6f);
                            }
                            frames++;
                        }));
    CHECK(frf.frame_ms_x10() == 35 && frf.output_float() && frf.frame_bytes() == 1344);
    frf.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * 2, false);
    CHECK(frames == 2 && bad == 0); // 480 input frames -> 2 x 168 + 144 carried

    // 32-bit int: same 3.5 ms framing, 0x40000000 for +0.5.
    frames = 0;
    pcm_v2::framer fr32;
    CHECK(fr32.configure(wfx, 48000, 2, 32, false, false, 75, 160000,
                         [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t) {
                             pcm_v2::header h;
                             if (!pcm_v2::parse_header(frame, frame_len, h) || h.payload_len != 1344 ||
                                 pcm_len != 1344) {
                                 bad++;
                                 return;
                             }
                             if (frames == 0) {
                                 CHECK(pcm[0] == 0x00 && pcm[1] == 0x00 && pcm[2] == 0x00 && pcm[3] == 0x40);
                             }
                             frames++;
                         }));
    CHECK(fr32.frame_ms_x10() == 35 && fr32.output_bits() == 32);
    fr32.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * 2, false);
    CHECK(frames == 2 && bad == 0);
}

static void test_framer_adaptive_drift()
{
    const auto wfx = native_pcm(48000, 2, 16);

    int frames = 0;
    size_t payload_total = 0;
    uint32_t last_seq = 0;
    bool first = true;
    int bad = 0;
    pcm_v2::framer fr;
    CHECK(fr.configure(wfx, 48000, 2, 16, false, false, 75, 160000,
                       [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t) {
                           pcm_v2::header h;
                           if (!pcm_v2::parse_header(frame, frame_len, h) || h.payload_len != 1440 ||
                               pcm_len != 1440) {
                               bad++;
                               return;
                           }
                           if (!first && h.seq != last_seq + 1) {
                               bad++;
                           }
                           first = false;
                           last_seq = h.seq;
                           frames++;
                           payload_total += pcm_len;
                       },
                       true));
    std::vector<int16_t> block(480 * 2);
    for (int i = 0; i < 480 * 2; i++) {
        block[i] = (int16_t)(8000.0 * std::sin(2.0 * 3.14159265358979 * 440.0 * (i / 2) / 48000.0));
    }
    // 1 s nominal; the variable-rate resampler has a small startup delay, so accept 128-134 frames.
    for (int b = 0; b < 100; b++) {
        fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * 2, false);
    }
    CHECK(bad == 0);
    CHECK(frames >= 128 && frames <= 134);
    CHECK(payload_total == (size_t)frames * 1440);

    // Changing drift ratio mid-stream must stay continuous (no handle recreation, consecutive seq).
    fr.set_drift_ppm(300);
    for (int b = 0; b < 100; b++) {
        fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * 2, false);
    }
    int mid = frames;
    CHECK(mid >= 256 && mid <= 268);
    fr.set_drift_ppm(-300);
    for (int b = 0; b < 100; b++) {
        fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * 2, false);
    }
    CHECK(frames > mid);
    CHECK(bad == 0);
    CHECK(payload_total == (size_t)frames * 1440);
}

static void test_framer_macos_float_and_large_slices()
{
    // 1) Float32 stereo at 48 kHz (ScreenCaptureKit / AUHAL native format) -> 16-bit stereo.
    {
        int frames = 0, bad = 0;
        int16_t first[4] = {};
        pcm_v2::framer fr;
        CHECK(fr.configure(native_pcm(48000, 2, 32, true), 48000, 2, 16, false, false, 75, 160000,
                           [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t) {
                               pcm_v2::header h;
                               if (!pcm_v2::parse_header(frame, frame_len, h) || h.payload_len != 1440 ||
                                   pcm_len != 1440) {
                                   bad++;
                                   return;
                               }
                               if (frames == 0) {
                                   std::memcpy(first, pcm, sizeof(first));
                               }
                               frames++;
                           }));
        std::vector<float> block(480 * 2);
        for (size_t i = 0; i < block.size(); i++) {
            block[i] = (i & 1) == 0 ? 0.5f : -0.5f;
        }
        for (int b = 0; b < 4; b++) { // 40 ms in 10 ms slices -> 5 x 7.5 ms + carry
            fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * sizeof(float), false);
        }
        CHECK(bad == 0);
        CHECK(frames == 5);
        // TPDF dither is at most +-1 LSB around 0.5 * 32767.
        CHECK(first[0] >= 16382 && first[0] <= 16385);
        CHECK(first[1] >= -16386 && first[1] <= -16382);
    }

    // 2) Float32 mono at 48 kHz -> both stereo channels identical.
    {
        int frames = 0, bad = 0;
        int16_t first[4] = {};
        pcm_v2::framer fr;
        CHECK(fr.configure(native_pcm(48000, 1, 32, true), 48000, 2, 16, false, false, 75, 160000,
                           [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t) {
                               pcm_v2::header h;
                               if (!pcm_v2::parse_header(frame, frame_len, h) || pcm_len != 1440) {
                                   bad++;
                                   return;
                               }
                               if (frames == 0) {
                                   std::memcpy(first, pcm, sizeof(first));
                               }
                               frames++;
                           }));
        std::vector<float> block(480, 0.25f);
        for (int b = 0; b < 3; b++) {
            fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * sizeof(float), false);
        }
        CHECK(bad == 0 && frames == 4);
        // Both channels carry the mono signal; TPDF dither is independent per sample (<= 2 LSB diff).
        CHECK(std::abs(first[0] - first[1]) <= 2);
        CHECK(std::abs(first[2] - first[3]) <= 2);
        CHECK(first[0] >= 8190 && first[0] <= 8194);
        CHECK(first[1] >= 8190 && first[1] <= 8194);
    }

    // 3) Multichannel float32 input (e.g. a 6-channel aggregate device): channels 0/1 go to L/R
    //    and the rest are ignored rather than shifting the interleave.
    {
        constexpr int kCh = 6;
        int frames = 0, bad = 0;
        int16_t first[4] = {};
        pcm_v2::framer fr;
        CHECK(fr.configure(native_pcm(48000, kCh, 32, true), 48000, 2, 16, false, false, 75, 160000,
                           [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t) {
                               pcm_v2::header h;
                               if (!pcm_v2::parse_header(frame, frame_len, h) || pcm_len != 1440) {
                                   bad++;
                                   return;
                               }
                               if (frames == 0) {
                                   std::memcpy(first, pcm, sizeof(first));
                               }
                               frames++;
                           }));
        std::vector<float> block(960 * kCh);
        for (size_t i = 0; i < 960; i++) {
            block[i * kCh + 0] = 0.25f;
            block[i * kCh + 1] = -0.25f;
            for (int c = 2; c < kCh; c++) {
                block[i * kCh + c] = 0.75f;
            }
        }
        fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * sizeof(float), false);
        CHECK(bad == 0 && frames == 2);
        CHECK(first[0] >= 8190 && first[0] <= 8194);
        CHECK(first[1] >= -8194 && first[1] <= -8190);
    }

    // 4) Float32 96 kHz -> 48 kHz: resampler active across many 10 ms slices.
    {
        int frames = 0, bad = 0;
        pcm_v2::framer fr;
        CHECK(fr.configure(native_pcm(96000, 2, 32, true), 48000, 2, 16, false, false, 75, 160000,
                           [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t) {
                               pcm_v2::header h;
                               if (!pcm_v2::parse_header(frame, frame_len, h) || h.payload_len != 1440 ||
                                   pcm_len != 1440) {
                                   bad++;
                                   return;
                               }
                               frames++;
                           }));
        CHECK(fr.output_rate() == 48000 && fr.frame_ms_x10() == 75);
        std::vector<float> block(960 * 2);
        for (size_t i = 0; i < block.size(); i += 2) {
            const float v = 0.3f * std::sin(6.283185307179586 * 440.0 * (double)(i / 2) / 96000.0);
            block[i] = v;
            block[i + 1] = v;
        }
        for (int b = 0; b < 100; b++) {
            fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * sizeof(float), false);
        }
        CHECK(bad == 0);
        CHECK(frames >= 128 && frames <= 134);
    }

    // 5) Larger slices (100 ms = 4800 frames) in one push: carry across frames stays exact and
    //    the preallocated buffers handle pushes far bigger than a normal 10 ms callback.
    {
        int frames = 0, bad = 0;
        pcm_v2::framer fr;
        CHECK(fr.configure(native_pcm(48000, 2, 32, true), 48000, 2, 16, false, false, 75, 160000,
                           [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t) {
                               pcm_v2::header h;
                               if (!pcm_v2::parse_header(frame, frame_len, h) || h.payload_len != 1440 ||
                                   pcm_len != 1440) {
                                   bad++;
                                   return;
                               }
                               frames++;
                           }));
        std::vector<float> block(4800 * 2, 0.1f);
        fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * sizeof(float), false);
        CHECK(frames == 13); // 4800 / 360 = 13 frames, 120 frames carried
        fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * sizeof(float), false);
        CHECK(frames == 26); // carry 120 + 4800 = 4920 -> 13 more, 240 carried
        CHECK(bad == 0);
    }

    // 6) Fixed 16-bit PCM fast path with 100 ms slices: index-based drain keeps carry exact.
    {
        int frames = 0, bad = 0;
        pcm_v2::framer fr;
        CHECK(fr.configure(native_pcm(48000, 2, 16), 48000, 2, 16, false, false, 75, 160000,
                           [&](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t) {
                               (void)pcm;
                               pcm_v2::header h;
                               if (!pcm_v2::parse_header(frame, frame_len, h) || pcm_len != 1440) {
                                   bad++;
                                   return;
                               }
                               frames++;
                           }));
        std::vector<int16_t> block(4800 * 2, 1234);
        fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * sizeof(int16_t), false);
        CHECK(frames == 13);
        fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * sizeof(int16_t), false);
        CHECK(frames == 26);
        // 3 more pushes of 4800 = 14400; carry 240 + 14400 = 14640 = 40 frames + 240 carry.
        for (int b = 0; b < 3; b++) {
            fr.push(reinterpret_cast<const uint8_t*>(block.data()), block.size() * sizeof(int16_t), false);
        }
        CHECK(frames == 26 + 40);
        CHECK(bad == 0);
    }
}

static void test_opus_roundtrip()
{
    opus_encoder enc;
    opus_decoder dec;
    CHECK(enc.create(48000, 2, 160000));
    CHECK(dec.create(48000, 2));
    std::vector<int16_t> pcm(480 * 2);
    for (int i = 0; i < 480; i++) {
        int16_t v = (int16_t)(8000.0 * std::sin(2.0 * 3.14159265358979 * 440.0 * i / 48000.0));
        pcm[i * 2] = v;
        pcm[i * 2 + 1] = v;
    }
    std::vector<uint8_t> packet(1440);
    int n = enc.encode(pcm.data(), 480, packet.data(), (int)packet.size());
    CHECK(n > 0 && n <= 1440);
    std::vector<int16_t> out(480 * 2, 0);
    int decoded = dec.decode(packet.data(), n, out.data(), 480);
    CHECK(decoded == 480);
    // PLC path (NULL packet) must also produce a frame.
    CHECK(dec.decode(nullptr, 0, out.data(), 480) == 480);

    // Framer in Opus mode: 3 x 10 ms blocks -> 3 frames flagged Opus, each decodable.
    const auto wfx = native_pcm(48000, 2, 16);
    int opus_frames = 0;
    int bad = 0;
    pcm_v2::framer fr;
    CHECK(fr.configure(wfx, 48000, 2, 16, false, true, 100, 160000,
                       [&](const uint8_t* frame, size_t frame_len, const uint8_t* pc, size_t pcm_len, uint8_t flags) {
                           pcm_v2::header h;
                           if (!(flags & pcm_v2::kFlagOpus) || !pcm_v2::parse_header(frame, frame_len, h) ||
                               h.payload_len == 0 || pcm_len != 480 * 4) {
                               bad++;
                               return;
                           }
                           std::vector<int16_t> decbuf(480 * 2, 0);
                           if (dec.decode(frame + 14, h.payload_len, decbuf.data(), 480) != 480) {
                               bad++;
                           }
                           opus_frames++;
                       }));
    for (int b = 0; b < 3; b++) {
        fr.push(reinterpret_cast<const uint8_t*>(pcm.data()), pcm.size() * 2, false);
    }
    CHECK(opus_frames == 3);
    CHECK(bad == 0);
}

static void test_jitter()
{
    uplink_jitter j;
    j.configure(48000, 1, 480, 10, 80);
    std::vector<int16_t> frame(480, 1000);
    std::vector<int16_t> out(480);
    bool plc = false;
    // push seq 0,2,1 and duplicate 1
    CHECK(j.push(0, reinterpret_cast<const uint8_t*>(frame.data()), frame.size() * 2) == 0);
    CHECK(j.push(2, reinterpret_cast<const uint8_t*>(frame.data()), frame.size() * 2) == 0);
    CHECK(j.push(1, reinterpret_cast<const uint8_t*>(frame.data()), frame.size() * 2) == 0);
    CHECK(j.push(1, reinterpret_cast<const uint8_t*>(frame.data()), frame.size() * 2) == 1);
    // pop starts after target (~10 ms) and returns seq 0,1,2 in order.
    int got = 0;
    for (int i = 0; i < 40 && got < 3; i++) {
        if (j.pop(out.data(), out.size(), plc) && !plc) {
            got++;
        }
    }
    CHECK(got == 3);
    CHECK(j.stats().late == 0);
    // late frame
    CHECK(j.push(0, reinterpret_cast<const uint8_t*>(frame.data()), frame.size() * 2) == 1);

    // Starvation / outage recovery on the uplink (same class as the phone-side fixes):
    // a frame beyond the window is accepted once the buffer is empty instead of being rejected
    // forever.
    CHECK(j.push(50, reinterpret_cast<const uint8_t*>(frame.data()), frame.size() * 2) == 0);
    bool popped = false;
    for (int i = 0; i < 40 && !popped; i++) {
        if (j.pop(out.data(), out.size(), plc) && !plc && out[0] == 1000) {
            popped = true;
        }
    }
    CHECK(popped);

    // Buffer empty: 5 concealment slots advance nextSeq on the PC clock (51 -> 56). Frames behind
    // by 3/2/1 arrive: the first two are counted late, the third re-anchors to the live stream.
    for (int i = 0; i < 5; i++) {
        const bool ok = j.pop(out.data(), out.size(), plc);
        CHECK(ok);
    }
    std::vector<int16_t> f53(480, 5300), f54(480, 5400), f55(480, 5500);
    CHECK(j.push(53, reinterpret_cast<const uint8_t*>(f53.data()), f53.size() * 2) == 1);
    CHECK(j.push(54, reinterpret_cast<const uint8_t*>(f54.data()), f54.size() * 2) == 1);
    CHECK(j.push(55, reinterpret_cast<const uint8_t*>(f55.data()), f55.size() * 2) == 0);
    bool got55 = false;
    for (int i = 0; i < 40 && !got55; i++) {
        if (j.pop(out.data(), out.size(), plc) && !plc && out[0] == 5500) {
            got55 = true;
        }
    }
    CHECK(got55);

    // 7.5 ms frames pace exactly (360 samples @ 48 kHz must not be truncated to 7 ms).
    {
        uplink_jitter j2;
        j2.configure(48000, 1, 360, 25, 80);
        std::vector<int16_t> f360(360, 100);
        CHECK(j2.push(0, reinterpret_cast<const uint8_t*>(f360.data()), f360.size() * 2) == 0);
        CHECK(j2.push(1, reinterpret_cast<const uint8_t*>(f360.data()), f360.size() * 2) == 0);
        CHECK(j2.buffered_ms() == 15); // 2 x 7.5 ms, not 2 x 7
    }

    // After the 40 ms concealment window the lane must stay silent: the fade must not restart
    // from the same stale frame while no new audio has arrived.
    {
        uplink_jitter j2;
        j2.configure(48000, 1, 480, 10, 80);
        std::vector<int16_t> f480(480, 1000);
        std::vector<int16_t> o480(480);
        bool p2 = false;
        CHECK(j2.push(0, reinterpret_cast<const uint8_t*>(f480.data()), f480.size() * 2) == 0);
        CHECK(j2.pop(o480.data(), o480.size(), p2));
        CHECK(!p2);
        int plc_count = 0;
        for (int i = 0; i < 20; i++) {
            CHECK(j2.pop(o480.data(), o480.size(), p2));
            if (p2) {
                plc_count++;
            }
        }
        CHECK(plc_count == 4); // 10/20/30/40 ms, then silence only
    }
}

int main()
{
    test_header();
    test_tpdf();
    test_framer_carry();
    test_framer_resample();
    test_framer_bitdepths();
    test_framer_adaptive_drift();
    test_framer_macos_float_and_large_slices();
    test_opus_roundtrip();
    test_jitter();
    if (g_failures == 0) {
        std::printf("pcm_v2_test: all passed\n");
        return 0;
    }
    std::printf("pcm_v2_test: %d failure(s)\n", g_failures);
    return 1;
}
