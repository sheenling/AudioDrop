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

#ifndef NETWORK_MANAGER_HPP
#define NETWORK_MANAGER_HPP

#include <atomic>
#include <deque>
#include <memory>
#include <mutex>
#include <vector>
#include <string>
#include <map>

#include "pre_asio.hpp"
#include <asio.hpp>
#include <asio/use_awaitable.hpp>

#include "audio_manager.hpp"
#include "render_manager.hpp"

class network_manager : public std::enable_shared_from_this<network_manager>
{
    using default_token = asio::as_tuple_t<asio::use_awaitable_t<>>;
    using tcp_acceptor = default_token::as_default_on_t<asio::ip::tcp::acceptor>;
    using tcp_socket = default_token::as_default_on_t<asio::ip::tcp::socket>;
    using udp_socket = default_token::as_default_on_t<asio::ip::udp::socket>;
    using steady_timer = default_token::as_default_on_t<asio::steady_timer>;

    struct peer_info_t {
        int id = 0;
        asio::ip::udp::endpoint udp_peer;
        std::chrono::steady_clock::time_point last_tick;
        /**
         * Whether the phone currently wants audio.
         *
         * A connection and a stream are two different things: the user presses Connect to prove the
         * link works, then turns Receive on to actually hear something. `false` keeps the peer (and its
         * heartbeat) alive while broadcast_audio_data skips it, so turning the stream off costs
         * one command instead of a full reconnect.
         */
        bool playing = false;
        /**
         * True once the phone explicitly stated its intent (a cmd_play / cmd_pause was received).
         *
         * Older apps never send these commands; for them keep the legacy "play on connect"
         * behavior, or they go silent after a PC upgrade. See the compat fallback in fill_udp_peer.
         */
        bool saw_play_cmd = false;
    };

    using playing_peer_list_t = std::map<std::shared_ptr<tcp_socket>, std::shared_ptr<peer_info_t>>;

    /**
     * Outbound write state for one control connection.
     *
     * Why not on peer_info_t: `cmd_get_format` needs a protobuf reply at the very start of the
     * handshake, before the phone sends `cmd_start_play`, so the peer is not in
     * `_playing_peer_list` yet. Write state must live with the connection, not with a
     * registered playing peer.
     *
     * Why needed: `read_loop` (command replies) and `heartbeat_loop` (a heartbeat every 3s) are
     * separate coroutines writing one TCP stream. Per asio docs, overlapping `async_write` calls
     * on one socket interleave bytes arbitrarily (a strand serializes handlers, not composed
     * operations); a 4-byte heartbeat inside a "cmd + payload" frame makes the phone read
     * misaligned lengths — random disconnects or flaky commands.
     *
     * All writes go through this queue and a single drain coroutine writes them whole, in order.
     * No lock across co_await either — that deadlocks (waiters block the io thread, the holder
     * never wakes).
     */
    struct write_state_t {
        std::mutex mutex;
        std::deque<std::vector<uint8_t>> queue;
        bool writing = false;
        /** Whether the connection is still valid. close_session sets false; drain exits on it. */
        bool open = true;
    };
    using write_state_list_t = std::map<std::shared_ptr<tcp_socket>, std::shared_ptr<write_state_t>>;

    /**
     * One uplink lane from a phone.
     *
     * A phone can run two at once — its microphone and its own output — and they are two separate
     * peers, each with its own renderer, so they can be played on the same device or on two
     * different ones. `source` is 0 for the microphone lane and 1 for the output lane.
     *
     * `udp_peer` is only meaningful on the UDP path; over `adb reverse` the audio arrives on a
     * second TCP connection instead and this stays empty. `last_tick` is refreshed by arriving
     * audio, which is also the only liveness signal when the phone never started playback.
     */
    struct uplink_peer_t {
        int id = 0;
        int channels = 1;
        uint8_t source = 0;
        asio::ip::udp::endpoint udp_peer;
        std::chrono::steady_clock::time_point last_tick;
        std::shared_ptr<render_manager> render;
        std::atomic<uint64_t> bytes{ 0 };
    };

    using uplink_peer_list_t = std::map<int, std::shared_ptr<uplink_peer_t>>;

    enum class cmd_t : uint32_t {
        cmd_none = 0,
        cmd_get_format = 1,
        cmd_start_play = 2,
        cmd_heartbeat = 3,
        cmd_uplink_start = 4,
        cmd_uplink_stop = 5,
        cmd_error = 6,
        /**
         * Play/pause switches, no payload.
         *
         * The phone first sends `cmd_start_play` to get an id (and register its UDP endpoint),
         * then uses this pair to toggle the stream alone while the connection and heartbeats
         * stay up — hence Connect and Receive as two independent states.
         */
        cmd_play = 7,
        cmd_pause = 8,
    };

public:

    explicit network_manager(std::shared_ptr<audio_manager>& audio_manager);

    /**
     * Fallback join on destruction: a still-joinable `std::thread` calls std::terminate in its
     * destructor. Normal paths call stop_server() first, but early returns / exceptions may not.
     */
    ~network_manager()
    {
        if (_ioc) {
            _ioc->stop();
        }
        if (_net_thread.joinable()) {
            _net_thread.join();
        }
    }

    static std::vector<std::string> get_address_list();
    static std::string get_default_address();
private:
    static std::string select_default_address(const std::vector<std::string>& address_list);

public:
    void start_server(const std::string& host, uint16_t port, const audio_manager::capture_config& capture_config);
    void stop_server();
    void wait_server();
    bool is_running() const;
    int get_peer_count() const { return _peer_count.load(std::memory_order_relaxed); }

    /** Uplink: where the phone's microphone should be played. Empty = system default. */
    void set_uplink_device(const std::string& endpoint_id) {
        std::lock_guard<std::mutex> lock(_uplink_cfg_mutex);
        _uplink_device_id = endpoint_id;
    }
    std::string get_uplink_device() const {
        std::lock_guard<std::mutex> lock(_uplink_cfg_mutex);
        return _uplink_device_id;
    }

    /**
     * Second lane: phone output (what the app plays). Kept separate from the microphone lane;
     * may point at the same or a different device.
     */
    void set_uplink_playback_device(const std::string& endpoint_id) {
        std::lock_guard<std::mutex> lock(_uplink_cfg_mutex);
        _uplink_playback_device_id = endpoint_id;
    }
    std::string get_uplink_playback_device() const {
        std::lock_guard<std::mutex> lock(_uplink_cfg_mutex);
        return _uplink_playback_device_id;
    }

    /**
     * Per-lane volume and gain, indexed by source (0 = microphone, 1 = phone output).
     *
     * Both multiply the 16-bit PCM, so the final effect is their product: volume is "how loud",
     * gain is "how much the incoming signal is amplified"; kept as two fields so the user can
     * tune them separately. Above 1.0 clips — clamped straight to int16 range, no soft
     * limiting, which would silently alter the user's sound.
     *
     * Written by the UI thread, read by the network thread (feed_uplink): locking is required —
     * torn float reads don't crash on x86, but a std::string write frees the old buffer mid-read.
     */
    void set_uplink_volume(uint8_t source, float v) {
        if (source > 1) return;
        std::lock_guard<std::mutex> lock(_uplink_cfg_mutex);
        _uplink_volume[source] = v < 0 ? 0 : v;
    }
    void set_uplink_gain(uint8_t source, float v) {
        if (source > 1) return;
        std::lock_guard<std::mutex> lock(_uplink_cfg_mutex);
        _uplink_gain[source] = v < 0 ? 0 : v;
    }
    float get_uplink_volume(uint8_t source) const {
        if (source > 1) return 1.0f;
        std::lock_guard<std::mutex> lock(_uplink_cfg_mutex);
        return _uplink_volume[source];
    }
    float get_uplink_gain(uint8_t source) const {
        if (source > 1) return 1.0f;
        std::lock_guard<std::mutex> lock(_uplink_cfg_mutex);
        return _uplink_gain[source];
    }

    /** Snapshot for the UI: id + label per connected uplink. */
    std::vector<std::pair<int, std::string>> get_uplink_summary() const;
    int get_uplink_count() const { return _uplink_count.load(std::memory_order_relaxed); }

private:
    asio::awaitable<void> accept_tcp_loop(tcp_acceptor acceptor);
    asio::awaitable<void> read_loop(std::shared_ptr<tcp_socket> peer);
    asio::awaitable<void> heartbeat_loop(std::shared_ptr<tcp_socket> peer);
    asio::awaitable<void> accept_udp_loop();
    asio::awaitable<void> accept_uplink_udp_loop();
    asio::awaitable<void> accept_uplink_tcp_loop(tcp_acceptor acceptor);
    asio::awaitable<void> uplink_tcp_read_loop(std::shared_ptr<tcp_socket> peer, int id);
    asio::awaitable<void> uplink_guard_loop();

    playing_peer_list_t::iterator close_session(std::shared_ptr<tcp_socket>& peer);
    int add_playing_peer(std::shared_ptr<tcp_socket>& peer);
    playing_peer_list_t::iterator remove_playing_peer(std::shared_ptr<tcp_socket>& peer);
    void fill_udp_peer(int id, asio::ip::udp::endpoint udp_peer);

    asio::awaitable<void> send_error(std::shared_ptr<tcp_socket> peer, uint32_t reason);
    /**
     * Queue bytes on this peer's outbound queue and ensure exactly one drain coroutine is writing.
     *
     * All control-connection writes must go through here, or two coroutines' `async_write` calls
     * interleave on one socket (see write_state_t). Returns false if the connection is closed.
     */
    bool enqueue_write(std::shared_ptr<tcp_socket> peer, std::vector<uint8_t> bytes);
    /** The single write coroutine: writes queued frames whole in order, then exits and resets writing when empty. */
    asio::awaitable<void> drain_writes(std::shared_ptr<tcp_socket> peer);
    int add_uplink_peer(int channels, uint8_t source, asio::ip::udp::endpoint udp_peer);
    std::shared_ptr<uplink_peer_t> find_uplink(int id);
    void remove_uplink(int id);
    void remove_uplink_by_peer(std::shared_ptr<tcp_socket>& peer);
    void feed_uplink(int id, const uint8_t* data, size_t bytes);

public:
    void broadcast_audio_data(const char* data, size_t count, int block_align);
    
    std::shared_ptr<asio::io_context> _ioc;

private:
    std::shared_ptr<audio_manager> _audio_manager;
    std::thread _net_thread;
    std::unique_ptr<udp_socket> _udp_server;
    std::unique_ptr<udp_socket> _uplink_udp;

    playing_peer_list_t _playing_peer_list;
    /**
     * Outbound write queue per control connection. Keyed by the socket itself, present from
     * accept regardless of playing-peer registration — the first handshake reply
     * (`cmd_get_format`) must go through it too.
     */
    write_state_list_t _write_states;
    /** Guards insertion/erasure of _write_states itself (each queue has its own mutex). */
    mutable std::mutex _write_states_mutex;
    std::atomic_int _peer_count{ 0 };
    constexpr static auto _heartbeat_timeout = std::chrono::seconds(5);

    // Uplink state. One control connection can own two lanes (microphone + phone output), so this
    // maps a session to the list of uplink ids it is allowed to stop.
    uplink_peer_list_t _uplink_peer_list;
    std::map<std::shared_ptr<tcp_socket>, std::vector<int>> _uplink_id_of_peer;
    /** Guards _uplink_peer_list: UI thread iterates via get_uplink_summary(), network thread mutates in add/remove_uplink. */
    mutable std::mutex _uplink_mutex;
    /** Guards the config fields below: written by the UI thread, read by the network thread when building renderers / mixing. */
    mutable std::mutex _uplink_cfg_mutex;
    std::string _uplink_device_id;
    std::string _uplink_playback_device_id;
    // Indexed by source: 0 = microphone lane, 1 = phone output lane. Both default to 1.0.
    float _uplink_volume[2] = { 1.0f, 1.0f };
    float _uplink_gain[2] = { 1.0f, 1.0f };
    // Scratch space for the scaled copy in feed_uplink(). Only touched on the network thread.
    std::vector<uint8_t> _scale_buf;
    std::atomic_int _uplink_count{ 0 };
    constexpr static auto _uplink_timeout = std::chrono::seconds(3);
};

#endif // !NETWORK_MANAGER_HPP