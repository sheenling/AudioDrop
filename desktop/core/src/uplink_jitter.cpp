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

#include "uplink_jitter.hpp"
#include "pcm_v2.hpp"

#include <algorithm>
#include <cstring>

void uplink_jitter::configure(int sample_rate, int channels, int frame_samples, int target_ms, int max_ms)
{
    std::lock_guard<std::mutex> lock(_mutex);
    _sample_rate = sample_rate > 0 ? sample_rate : 48000;
    _channels = std::clamp(channels, 1, 2);
    _frame_samples = frame_samples > 0 ? frame_samples : 480;
    _frame_bytes = _frame_samples * _channels * 2;
    _target_ms = std::max(0, target_ms);
    _max_ms = std::max(target_ms + 10, max_ms);
    _frame_us = std::max<long long>(1, (long long)_frame_samples * 1000000LL / _sample_rate);
    _max_frames = std::max(1, (int)((long long)_max_ms * 1000LL / _frame_us));
    _stop = false;
    _started = false;
    _play_started = false;
    _next_seq = 0;
    _consecutive_missing = 0;
    _empty_late = 0;
    _last_frame.clear();
    _frames.clear();
    _stats = {};
}

void uplink_jitter::reset()
{
    std::lock_guard<std::mutex> lock(_mutex);
    _started = false;
    _play_started = false;
    _next_seq = 0;
    _consecutive_missing = 0;
    _empty_late = 0;
    _last_frame.clear();
    _frames.clear();
    _stats = {};
    _cv.notify_all();
}

void uplink_jitter::request_stop()
{
    {
        std::lock_guard<std::mutex> lock(_mutex);
        _stop = true;
    }
    _cv.notify_all();
}

int uplink_jitter::push(uint32_t seq, const uint8_t* pcm, size_t bytes)
{
    if (!pcm || bytes == 0) {
        return -1;
    }
    std::unique_lock<std::mutex> lock(_mutex);
    if (_stop) {
        return -1;
    }
    const auto now = clock::now();
    if (!_started) {
        _started = true;
        _next_seq = seq;
        _play_at = now + std::chrono::milliseconds(_target_ms);
        _cv.notify_all();
    }
    const int diff = pcm_v2::seq_diff(seq, _next_seq);
    const bool empty = _frames.empty();
    if (diff < 0) {
        if (empty) {
            // The lane is starving: pop() has been generating time-based concealment and has
            // advanced _next_seq on the PC clock while the phone's sequence ran on its own clock.
            // After a long outage clock drift can leave the stream a few frames behind; rejecting
            // every frame forever would be permanent uplink silence. Require 3 consecutive behind
            // frames (rules out a stray late/duplicate packet) or an impossible offset, then
            // re-anchor to the live stream.
            if (-diff > _max_frames || ++_empty_late >= 3) {
                _next_seq = seq;
                _consecutive_missing = 0;
                _empty_late = 0;
            } else {
                _stats.late++;
                return 1;
            }
        } else {
            _stats.late++;
            return 1;
        }
    } else {
        _empty_late = 0;
        if (diff > _max_frames) {
            if (empty) {
                // Nothing buffered to protect: the phone jumped ahead (outage/reconnect burst).
                // Re-anchor instead of dropping all future frames as "too far ahead".
                _next_seq = seq;
                _consecutive_missing = 0;
            } else {
                _stats.dropped++;
                return -1;
            }
        }
    }
    for (const auto& f : _frames) {
        if (f.seq == seq) {
            return 1;
        }
    }

    frame_t frame;
    frame.seq = seq;
    frame.pcm.resize(bytes / 2);
    std::memcpy(frame.pcm.data(), pcm, frame.pcm.size() * 2);

    // Insert ordered by seq relative to _next_seq.
    auto pos = _frames.begin();
    while (pos != _frames.end() && pcm_v2::seq_diff(pos->seq, seq) < 0) {
        ++pos;
    }
    _frames.insert(pos, std::move(frame));

    while ((int)_frames.size() > _max_frames) {
        frame_t dropped = std::move(_frames.front());
        _frames.pop_front();
        _stats.dropped++;
        if (dropped.seq == _next_seq) {
            _next_seq++;
        }
    }
    _cv.notify_all();
    return 0;
}

bool uplink_jitter::pop(int16_t* out, size_t out_samples, bool& plc)
{
    plc = false;
    if (!out || out_samples == 0) {
        return false;
    }
    const size_t want = std::min(out_samples, (size_t)_frame_samples);
    const size_t out_values = want * _channels;

    std::unique_lock<std::mutex> lock(_mutex);
    if (_stop) {
        return false;
    }
    if (!_started) {
        _cv.wait_for(lock, std::chrono::milliseconds(50), [this] { return _stop || _started; });
        if (_stop) {
            return false;
        }
        if (!_started) {
            return false;
        }
    }
    if (!_play_started) {
        _cv.wait_until(lock, _play_at, [this] { return _stop; });
        if (_stop) {
            return false;
        }
        if (clock::now() < _play_at) {
            // Spurious / stop-free early return: treat as not due yet.
            return false;
        }
        _play_started = true;
        _next_due = clock::now();
        _consecutive_missing = 0;
    }

    if (clock::now() < _next_due) {
        _cv.wait_until(lock, _next_due, [this] { return _stop; });
        if (_stop) {
            return false;
        }
    }

    const auto frame_dur = std::chrono::microseconds(_frame_us);
    const auto now = clock::now();

    // Drop anything already older than the next slot (defensive: push() normally prevents this,
    // but leaving a stale front in place would fall through both branches below and return
    // true without writing `out`).
    while (!_frames.empty() && pcm_v2::seq_diff(_frames.front().seq, _next_seq) < 0) {
        _frames.pop_front();
        _stats.dropped++;
    }

    auto take_front = [&](frame_t& f) {
        const size_t n = std::min(out_values, f.pcm.size());
        std::memcpy(out, f.pcm.data(), n * 2);
        if (n < out_values) {
            std::memset(out + n, 0, (out_values - n) * 2);
        }
        _last_frame.resize(out_values);
        std::memcpy(_last_frame.data(), out, out_values * 2);
        _consecutive_missing = 0;
        _next_seq = f.seq + 1;
    };

    if (!_frames.empty() && _frames.front().seq == _next_seq) {
        frame_t f = std::move(_frames.front());
        _frames.pop_front();
        take_front(f);
    } else if (_frames.empty() || pcm_v2::seq_diff(_frames.front().seq, _next_seq) > 0) {
        // Missing frame(s): conceal with the previous waveform fading out, up to 40 ms; after that
        // output silence and resync to the next frame that actually arrived.
        _consecutive_missing++;
        _stats.missing++;
        const long long missing_us = (long long)_consecutive_missing * _frame_us;
        if (missing_us <= 40000 && !_last_frame.empty()) {
            _stats.plc++;
            plc = true;
            const float gain = std::max(0.25f, 1.0f - 0.15f * _consecutive_missing);
            const size_t n = std::min(out_values, _last_frame.size());
            for (size_t i = 0; i < n; i++) {
                out[i] = (int16_t)(_last_frame[i] * gain);
            }
            if (n < out_values) {
                std::memset(out + n, 0, (out_values - n) * 2);
            }
            _next_seq++;
        } else {
            std::memset(out, 0, out_values * 2);
            if (!_frames.empty()) {
                // Resync to the next frame that actually arrived; the following pop consumes it.
                _next_seq = _frames.front().seq;
            } else {
                _next_seq++;
            }
            _consecutive_missing = 0;
            // Do not let the fade restart from the same stale frame while the lane stays empty:
            // PLC may only resume after a real frame has been consumed (take_front refills it).
            _last_frame.clear();
            plc = false;
        }
    }

    _next_due += frame_dur;
    const auto after = clock::now();
    if (_next_due + std::chrono::milliseconds(100) < after) {
        _next_due = after;
    }
    return true;
}

int uplink_jitter::buffered_ms() const
{
    std::lock_guard<std::mutex> lock(_mutex);
    return (int)((long long)_frames.size() * _frame_us / 1000LL);
}

jitter_stats uplink_jitter::stats() const
{
    std::lock_guard<std::mutex> lock(_mutex);
    return _stats;
}
