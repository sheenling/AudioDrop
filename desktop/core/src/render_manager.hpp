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

#ifndef RENDER_MANAGER_HPP
#define RENDER_MANAGER_HPP

#include <cstdint>
#include <memory>
#include <string>

/**
 * Plays PCM into a Windows render endpoint. This is the PC half of the uplink:
 * the phone's microphone arrives over the network, gets written here, and lands
 * on a speaker or a virtual cable that other apps record from.
 *
 * Design notes that matter:
 *  - `write()` never blocks the network thread. Incoming PCM goes into a bounded
 *    ring buffer and a dedicated thread feeds WASAPI at the device's own pace.
 *  - The ring drops its oldest data when full instead of growing. Growing turns
 *    a slow device into unbounded latency, which is the opposite of what this
 *    feature is for.
 *  - `open()` negotiates the format honestly: 48 kHz / 16-bit / mono, then
 *    stereo, then the device mix format with AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM.
 *    Shared-mode `Initialize` does NOT convert on its own.
 */
class render_manager : public std::enable_shared_from_this<render_manager> {
public:
    struct config {
        std::string device_id;        // empty or "default" = system default render endpoint
        int sample_rate = 48000;      // what the sender provides
        int channels = 1;             // what the sender provides (1 or 2)
        int bytes_per_sample = 2;     // 16-bit
    };

    static std::shared_ptr<render_manager> create();
    virtual ~render_manager() = default;

    /** Opens the device. Returns false and fills get_error() on failure; never exits the process. */
    virtual bool open(const config& cfg) = 0;
    virtual void close() = 0;
    virtual bool is_open() const = 0;

    /** Queues interleaved PCM (16-bit, cfg.channels). Returns immediately. */
    virtual void write(const uint8_t* data, size_t bytes) = 0;

    virtual std::string get_error() const = 0;

    /** Format the device actually accepted; may differ from config. */
    virtual int actual_sample_rate() const = 0;
    virtual int actual_channels() const = 0;

    /** Milliseconds of audio currently sitting in the ring (for the UI). */
    virtual int buffered_ms() const = 0;
};

#endif // !RENDER_MANAGER_HPP
