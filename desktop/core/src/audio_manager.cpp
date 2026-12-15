#include "audio_manager.hpp"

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