#include "audio_manager.hpp"
#include "pcm_v2.hpp"

audio_manager::audio_manager()
{
    _format = std::make_unique<AudioFormat>();
}

audio_manager::~audio_manager() = default;

void audio_manager::start_loopback_recording(std::shared_ptr<network_manager> network_manager, const capture_config& config)
{
    // Overwriting a still-joinable _record_thread (restart without stop) makes
    // std::thread's destructor std::terminate. Join the old thread first.
    _stopped = true;
    if (_record_thread.joinable()) {
        _record_thread.join();
    }
    _stopped = false;
    {
        std::lock_guard<std::mutex> lock(_format_mutex);
        _config_codec = config.codec == codec_t::codec_opus ? 1 : 0;
        _config_encoding = (int)config.encoding;
        _config_frame_ms_x10 = config.frame_ms_x10 > 0 ? config.frame_ms_x10 : 75;
        _config_opus_bitrate = config.opus_bitrate > 0 ? config.opus_bitrate : 160000;
    }
    // New capture has no negotiated format yet: clear it so the phone doesn't keep the previous session's format/notice.
    _format_ready.store(false, std::memory_order_release);
    set_format_notice({});
    _record_thread = std::thread([network_manager = network_manager, config = config, self = shared_from_this()] {
        self->do_loopback_recording(network_manager, config);
    });
}

void audio_manager::stop()
{
    _stopped = true;
    if (_record_thread.joinable()) {
        _record_thread.join();
    }
}

std::string audio_manager::get_format_binary()
{
    // The capture thread may be rewriting fields in set_format(); SerializeAsString is not
    // atomic, and a torn read (new channels, old sample rate) makes the phone build a
    // pitch-shifted AudioTrack.
    std::lock_guard<std::mutex> lock(_format_mutex);
    return _format->SerializeAsString();
}

std::string audio_manager::get_format_v2_binary(int base_port, int codec_override, int frame_ms_override,
                                                int encoding_override)
{
    constexpr int kCapPcm = 1 << 0;
    constexpr int kCapOpusDecode = 1 << 1;
    constexpr int kCapOpusEncode = 1 << 2;
    constexpr int kCapTcpDownlink = 1 << 3;
    constexpr int kCapStats = 1 << 4;
    constexpr int kCapFec = 1 << 5;

    int codec = 0;
    int frame_ms_x10 = 75;
    int bitrate = 160000;
    int encoding = 4;
    {
        std::lock_guard<std::mutex> lock(_format_mutex);
        codec = codec_override >= 0 ? codec_override : _config_codec;
        frame_ms_x10 = frame_ms_override > 0 ? frame_ms_override : _config_frame_ms_x10;
        bitrate = _config_opus_bitrate;
        encoding = encoding_override >= 0 ? encoding_override : _config_encoding;
    }
    wire_pcm_format_t wire = wire_pcm_format((encoding_t)encoding);
    if (codec == 1) {
        // Opus carries compressed packets decoded to 16-bit PCM; bit depth does not apply.
        frame_ms_x10 = 100;
        wire = wire_pcm_format((encoding_t)encoding_t::encoding_s16);
    } else {
        if (frame_ms_x10 <= 0) {
            frame_ms_x10 = 75;
        }
        frame_ms_x10 = pcm_v2::fit_frame_ms_x10(wire.bits, wire.is_float, 2, frame_ms_x10, 48000);
    }

    AudioFormat fmt;
    fmt.set_encoding(wire.proto_encoding);
    fmt.set_channels(2);
    fmt.set_sample_rate(48000);
    fmt.set_proto_version(2);
    fmt.set_codec(codec == 1 ? AudioFormat::CODEC_OPUS : AudioFormat::CODEC_PCM);
    fmt.set_frame_ms_x10(frame_ms_x10);
    fmt.set_opus_bitrate(bitrate);
    int caps = kCapPcm | kCapTcpDownlink | kCapStats | kCapFec;
    if (codec == 1) {
        caps |= kCapOpusDecode | kCapOpusEncode;
    }
    fmt.set_capabilities(caps);
    fmt.set_downlink_tcp_port(base_port + 1);
    fmt.set_uplink_port(base_port + 2);
    return fmt.SerializeAsString();
}

bool audio_manager::has_format() const
{
    return _format_ready.load(std::memory_order_acquire);
}

std::string audio_manager::get_format_notice() const
{
    std::lock_guard<std::mutex> lock(_error_mutex);
    return _format_notice;
}

std::string audio_manager::get_capture_error() const
{
    std::lock_guard<std::mutex> lock(_error_mutex);
    return _capture_error;
}

void audio_manager::clear_capture_error()
{
    std::lock_guard<std::mutex> lock(_error_mutex);
    _capture_error.clear();
}

void audio_manager::set_capture_error(const std::string& message)
{
    std::lock_guard<std::mutex> lock(_error_mutex);
    _capture_error = message;
}

void audio_manager::set_format_notice(const std::string& message)
{
    std::lock_guard<std::mutex> lock(_error_mutex);
    _format_notice = message;
}