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

#ifndef BASIC_AUDIO_MANAGER_HPP
#define BASIC_AUDIO_MANAGER_HPP

#ifdef _WINDOWS
#include "win32/audio_manager_impl.hpp"
#elif defined(__APPLE__)
#include "macos/audio_manager_impl.hpp"
#endif

#include <atomic>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>

#include "client.pb.h"

class network_manager;

class audio_manager : private detail::audio_manager_impl, public std::enable_shared_from_this<audio_manager> {
public:
    using endpoint_list_t = std::vector<std::pair<std::string, std::string>>;
    using AudioFormat = io::github::mkckr0::audio_share_app::pb::AudioFormat;

    enum class encoding_t {
        encoding_default = 0,
        encoding_invalid = 1,
        encoding_f32 = 2,
        encoding_s8 = 3,
        encoding_s16 = 4,
        encoding_s24 = 5,
        encoding_s32 = 6,
    };

    friend std::istream& operator>>(std::istream& is, encoding_t& e) {
        std::string s;
        is >> s;
        if (s == "default") {
            e = encoding_t::encoding_default;
        } else if (s == "f32") {
            e = encoding_t::encoding_f32;
        } else if (s == "s8") {
            e = encoding_t::encoding_s8;
        } else if (s == "s16") {
            e = encoding_t::encoding_s16;
        } else if (s == "s24") {
            e = encoding_t::encoding_s24;
        } else if (s == "s32") {
            e = encoding_t::encoding_s32;
        } else {
            e = encoding_t::encoding_invalid;
        }
        return is;
    }

    enum class codec_t {
        codec_pcm = 0,
        codec_opus = 1,
    };

    /** Selected wire PCM sample format (used by both the framer and AudioFormat). */
    struct wire_pcm_format_t {
        int bits = 16;
        bool is_float = false;
        AudioFormat::Encoding proto_encoding = AudioFormat::ENCODING_PCM_16BIT;
    };
    static wire_pcm_format_t wire_pcm_format(encoding_t enc)
    {
        switch (enc) {
        case encoding_t::encoding_f32:
            return { 32, true, AudioFormat::ENCODING_PCM_FLOAT };
        case encoding_t::encoding_s8:
            return { 8, false, AudioFormat::ENCODING_PCM_8BIT };
        case encoding_t::encoding_s24:
            return { 24, false, AudioFormat::ENCODING_PCM_24BIT };
        case encoding_t::encoding_s32:
            return { 32, false, AudioFormat::ENCODING_PCM_32BIT };
        default:
            return { 16, false, AudioFormat::ENCODING_PCM_16BIT };
        }
    }

    struct capture_config {
        std::string endpoint_id;
        encoding_t encoding = encoding_t::encoding_s16; // wire PCM bit depth (8/16/24/32/float)
        int channels = 0;      // legacy v1-only fields kept for settings.ini compatibility
        int sample_rate = 0;
        // true: capture what a render endpoint plays (WASAPI loopback, "system sound").
        // false: capture a recording endpoint (microphone / line-in).
        bool loopback = true;
        // v2: always 48 kHz / stereo; bit depth follows `encoding` (16-bit default), Opus is
        // always 16-bit PCM internally.
        codec_t codec = codec_t::codec_pcm;
        int frame_ms_x10 = 75;      // 75 = 7.5 ms, 50 = 5 ms; higher bit depths auto-fit the datagram
        int opus_bitrate = 160000;  // stereo music default
        // Wire protocol: 2 = PCM v2 (default framed + jitter buffer + PLC), 1 = legacy raw PCM.
        // v1 uses the same converted 48 kHz / stereo payload, without the 14-byte header.
        int proto_version = 2;
    };

    audio_manager();
    ~audio_manager();

    void start_loopback_recording(std::shared_ptr<network_manager> network_manager, const capture_config& config);
    void stop();
    void do_loopback_recording(std::shared_ptr<network_manager> network_manager, const capture_config& config);

    std::string get_format_binary();
    /**
     * v2 AudioFormat protobuf (proto_version=2, encoding/bit depth, codec, frame_ms_x10,
     * capabilities, ports). codec_override / frame_ms_override / encoding_override < 0 use the
     * capture configuration.
     */
    std::string get_format_v2_binary(int base_port, int codec_override = -1, int frame_ms_override = -1,
                                     int encoding_override = -1);

    /**
     * True once the capture thread has negotiated a real format (channels / sample rate set).
     *
     * The phone can connect and request a format right after bind, before `_format` exists;
     * sending an empty format makes it build a 0 Hz AudioTrack that fails ("connected but
     * silent"). Wait on this flag before the handshake.
     */
    bool has_format() const;

    /**
     * Set when the device rejected the selected format and fell back to the mix format
     * (empty = no fallback). Shown in the UI so the switch from "mono selected" to
     * "32-bit float stereo received" is never silent.
     */
    std::string get_format_notice() const;

    endpoint_list_t get_endpoint_list();
    endpoint_list_t get_input_endpoint_list();

    std::string get_default_endpoint();
    std::string get_input_default_endpoint();

    /**
     * Set by the capture thread when it stops for a reason the user can act on (device unplugged,
     * format refused, audio service restarted). Empty while capture is healthy. The UI polls this
     * instead of the process dying: WASAPI reports AUDCLNT_E_DEVICE_INVALIDATED as recoverable, and
     * exiting on it turned "unplug the headphones" into a crash of the whole app.
     */
    std::string get_capture_error() const;
    void clear_capture_error();
    void set_capture_error(const std::string& message);

    /** Description of the format actually used this capture; empty = the device accepted the user's selection as-is. */
    void set_format_notice(const std::string& message);

private:
    std::thread _record_thread;
    std::atomic_bool _stopped{ false };
    std::shared_ptr<AudioFormat> _format;
    std::atomic_bool _format_ready{ false };
    /**
     * Guards `_format`: the capture thread writes it field by field in `set_format()` while
     * the network/UI threads Serialize it in `get_format_binary()`. `_format_ready` only
     * guarantees ordering after the first write; a second start's renegotiation can still be
     * read half-written while ready is still true from the previous round.
     */
    mutable std::mutex _format_mutex;
    int _config_codec = 0;
    int _config_encoding = 4; // encoding_t, 4 = 16-bit
    int _config_frame_ms_x10 = 75;
    int _config_opus_bitrate = 160000;
    mutable std::mutex _error_mutex;
    std::string _capture_error;
    std::string _format_notice;
};

#endif // !BASIC_AUDIO_MANAGER_HPP