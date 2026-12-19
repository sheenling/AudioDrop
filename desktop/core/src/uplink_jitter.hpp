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

#ifndef UPLINK_JITTER_HPP
#define UPLINK_JITTER_HPP

#include <chrono>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <mutex>
#include <vector>

struct jitter_stats {
    uint32_t late = 0;
    uint32_t missing = 0;
    uint32_t plc = 0;
    uint32_t dropped = 0;
};

/**
 * Adaptive jitter buffer for one PC-side uplink lane (phone microphone or phone output).
 *
 * Network thread calls push(); a dedicated consumer thread calls pop() and feeds the renderer at
 * the sound-card pace. pop() paces itself by wall clock (steady_clock), so the renderer ring stays
 * nearly empty instead of being filled ahead of real time.
 */
class uplink_jitter {
public:
    void configure(int sample_rate, int channels, int frame_samples, int target_ms, int max_ms);
    void reset();

    /** Returns 0 = accepted, 1 = duplicate/late, -1 = dropped (too far ahead / unwindowable). */
    int push(uint32_t seq, const uint8_t* pcm, size_t bytes);

    /**
     * Waits until the next frame is due. On return true, `out` holds `out_samples * channels`
     * interleaved int16 samples; `plc` true when concealment/zero fill was generated.
     * Returns false when stopped/should exit (never blocks forever).
     */
    bool pop(int16_t* out, size_t out_samples, bool& plc);

    int buffered_ms() const;
    jitter_stats stats() const;
    void request_stop();

private:
    using clock = std::chrono::steady_clock;

    struct frame_t {
        uint32_t seq = 0;
        std::vector<int16_t> pcm;
    };

    mutable std::mutex _mutex;
    std::condition_variable _cv;
    bool _stop = false;

    int _sample_rate = 48000;
    int _channels = 1;
    int _frame_samples = 480;
    int _frame_bytes = 960;
    int _target_ms = 25;
    int _max_ms = 80;
    /** Exact frame duration in microseconds (7.5 ms = 7500); pacing must not truncate to ms. */
    long long _frame_us = 10000;
    int _max_frames = 8;

    bool _started = false;
    bool _play_started = false;
    uint32_t _next_seq = 0;
    clock::time_point _first_arrival{};
    clock::time_point _play_at{};
    clock::time_point _next_due{};
    int _consecutive_missing = 0;
    /** Consecutive frames arriving behind _next_seq while nothing is buffered (drift probe). */
    int _empty_late = 0;
    std::vector<int16_t> _last_frame;
    std::deque<frame_t> _frames; // kept ordered by seq (relative to _next_seq)

    jitter_stats _stats;

    int index_in_window(uint32_t seq) const;
    void drop_oldest_locked();
};

#endif // UPLINK_JITTER_HPP
