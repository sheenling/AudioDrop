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

#include "opus_codec.hpp"

#include <opus.h>

#include <spdlog/spdlog.h>

opus_encoder::~opus_encoder()
{
    destroy();
}

bool opus_encoder::create(int sample_rate, int channels, int bitrate, bool fec)
{
    destroy();
    int err = 0;
    OpusEncoder* enc = opus_encoder_create(sample_rate, channels, OPUS_APPLICATION_AUDIO, &err);
    if (err != OPUS_OK || !enc) {
        spdlog::warn("opus_encoder_create failed: {}", opus_strerror(err));
        return false;
    }
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(bitrate));
    opus_encoder_ctl(enc, OPUS_SET_VBR(1));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(10));
    opus_encoder_ctl(enc, OPUS_SET_LSB_DEPTH(16));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_MUSIC));
    // Pure CELT music mode has no in-band FEC; only enable the CTL when explicitly requested
    // (Hybrid/SILK modes honour it). Default PCM path never touches this.
    if (fec) {
        opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(1));
        opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(10));
    }
    enc_ = enc;
    return true;
}

void opus_encoder::destroy()
{
    if (enc_) {
        opus_encoder_destroy(static_cast<OpusEncoder*>(enc_));
        enc_ = nullptr;
    }
}

int opus_encoder::encode(const int16_t* pcm, int frame_samples, uint8_t* out, int out_cap)
{
    if (!enc_ || !pcm || !out || frame_samples <= 0 || out_cap <= 0) {
        return -1;
    }
    return opus_encode(static_cast<OpusEncoder*>(enc_), pcm, frame_samples, out, out_cap);
}

opus_decoder::~opus_decoder()
{
    destroy();
}

bool opus_decoder::create(int sample_rate, int channels)
{
    destroy();
    int err = 0;
    OpusDecoder* dec = opus_decoder_create(sample_rate, channels, &err);
    if (err != OPUS_OK || !dec) {
        spdlog::warn("opus_decoder_create failed: {}", opus_strerror(err));
        return false;
    }
    dec_ = dec;
    return true;
}

void opus_decoder::destroy()
{
    if (dec_) {
        opus_decoder_destroy(static_cast<OpusDecoder*>(dec_));
        dec_ = nullptr;
    }
}

int opus_decoder::decode(const uint8_t* pkt, int len, int16_t* pcm, int frame_samples)
{
    if (!dec_ || !pcm || frame_samples <= 0) {
        return -1;
    }
    return opus_decode(static_cast<OpusDecoder*>(dec_), len > 0 ? pkt : nullptr, len > 0 ? len : 0,
                       pcm, frame_samples, 0);
}
