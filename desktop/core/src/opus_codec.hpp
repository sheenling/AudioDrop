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

#ifndef OPUS_CODEC_HPP
#define OPUS_CODEC_HPP

#include <cstdint>

class opus_encoder {
public:
    opus_encoder() = default;
    ~opus_encoder();
    opus_encoder(const opus_encoder&) = delete;
    opus_encoder& operator=(const opus_encoder&) = delete;

    bool create(int sample_rate, int channels, int bitrate, bool fec = false);
    void destroy();
    /** Encodes `frame_samples` interleaved int16 frames. Returns bytes written or < 0. */
    int encode(const int16_t* pcm, int frame_samples, uint8_t* out, int out_cap);

private:
    void* enc_ = nullptr;
};

class opus_decoder {
public:
    opus_decoder() = default;
    ~opus_decoder();
    opus_decoder(const opus_decoder&) = delete;
    opus_decoder& operator=(const opus_decoder&) = delete;

    bool create(int sample_rate, int channels);
    void destroy();
    /** len == 0 performs packet-loss concealment. Returns samples decoded per channel or < 0. */
    int decode(const uint8_t* pkt, int len, int16_t* pcm, int frame_samples);

private:
    void* dec_ = nullptr;
};

#endif // OPUS_CODEC_HPP
