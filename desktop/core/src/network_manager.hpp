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
#include <functional>
#include <memory>
#include <mutex>
#include <vector>
#include <string>
#include <map>

#include "pre_asio.hpp"
#include <asio.hpp>
#include <asio/use_awaitable.hpp>

#include "audio_manager.hpp"
#include "pcm_v2.hpp"
#include "render_manager.hpp"
#include "uplink_jitter.hpp"

class opus_decoder;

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

        // ---- v2 handshake / downlink state
        int proto_version = 1;
        int codec = 0; // 0 = PCM, 1 = Opus (final negotiated codec for this peer)
        int frame_ms_x10 = 75;
        bool need_reset_flag = false;
        /** Bumped every time a new TCP downlink socket is attached; stale drains compare it. */
        uint64_t downlink_gen = 0;
        bool downlink_tcp = false;
        std::shared_ptr<tcp_socket> downlink_sock;
        std::deque<std::shared_ptr<std::vector<uint8_t>>> downlink_queue;
        bool downlink_writing = false;
        std::mutex downlink_mutex;
        uint32_t stats[6]{};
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
        // ---- v2 negotiation state, guarded by `mutex` (copied into peer_info_t on registration).
        int proto_version = 1;
        int codec = 0;
        int frame_ms_x10 = 75;
        uint32_t peer_caps = 0;
        uint32_t last_stats[6]{};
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
        // ---- v2 uplink lane (jitter buffer + PLC live on the PC side)
        int proto_version = 1;
        int codec = 0;
        int frame_ms_x10 = 100;
        int sample_rate = 48000;
        int frame_samples = 480;
        std::shared_ptr<uplink_jitter> jitter;
        std::shared_ptr<opus_decoder> opus_dec;
        std::thread jitter_thread;
        std::atomic<bool> jitter_running{ false };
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
        // v2 (0.2.0), appended so v1 ordinals never change.
        cmd_get_format_v2 = 9,
        cmd_stats_report = 10,
        cmd_client_caps = 11,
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

    /**
     * Local IPv4 addresses, routed/best interface first. Link-local 169.254.x.x (APIPA, e.g. a
     * direct PC-to-PC Ethernet cable with no DHCP) is only listed when include_link_local is true
     * and is placed after every other address. Loopback is never listed.
     */
    static std::vector<std::string> get_address_list(bool include_link_local = false);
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

    /**
     * Protocol switch that takes effect on the next phone connection without restarting capture.
     * 2 = PCM v2 (default), 1 = legacy raw PCM (v2-aware phones fall back via CMD_ERROR
     * UNKNOWN_COMMAND). Codec / bit depth / frame length require stop+start because they change
     * the capture-side framer.
     */
    void set_protocol_version(int proto_version);

private:
    asio::awaitable<void> accept_tcp_loop(tcp_acceptor acceptor);
    asio::awaitable<void> accept_downlink_tcp_loop(tcp_acceptor acceptor);
    asio::awaitable<void> handle_downlink_tcp(std::shared_ptr<tcp_socket> sock);
    asio::awaitable<void> watch_downlink_tcp(std::shared_ptr<tcp_socket> sock, std::shared_ptr<peer_info_t> info);
    asio::awaitable<void> drain_downlink_tcp(std::shared_ptr<peer_info_t> info);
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
    /** Sets all handshake parameters at server start; called only by start_server. */
    void set_negotiation(int proto_version, int codec, int frame_ms_x10);
    /**
     * Queue bytes on this peer's outbound queue and ensure exactly one drain coroutine is writing.
     *
     * All control-connection writes must go through here, or two coroutines' `async_write` calls
     * interleave on one socket (see write_state_t). Returns false if the connection is closed.
     */
    bool enqueue_write(std::shared_ptr<tcp_socket> peer, std::vector<uint8_t> bytes);
    /** The single write coroutine: writes queued frames whole in order, then exits and resets writing when empty. */
    asio::awaitable<void> drain_writes(std::shared_ptr<tcp_socket> peer);
    int add_uplink_peer(int channels, uint8_t source, asio::ip::udp::endpoint udp_peer,
                        int proto_version = 1, int flags = 0, int frame_ms_x10 = 100, int codec = 0);
    void stop_uplink_thread(uplink_peer_t& info);
    std::shared_ptr<uplink_peer_t> find_uplink(int id);
    void remove_uplink(int id);
    void remove_uplink_by_peer(std::shared_ptr<tcp_socket>& peer);
    void feed_uplink(int id, const uint8_t* data, size_t bytes);
    void send_v2_frame_to_peer(const std::shared_ptr<peer_info_t>& info, const std::shared_ptr<std::vector<uint8_t>>& frame);
    void send_udp_chunks_to_peer(const std::shared_ptr<peer_info_t>& info, const std::shared_ptr<std::vector<uint8_t>>& data, size_t offset, size_t length);
    /** Updates `_drift_ppm` from a phone stats report (buffered level vs target). */
    void update_drift_feedback(const uint32_t stats[6]);

public:
    void broadcast_audio_data(const char* data, size_t count, int block_align);
    /** v2 capture-side entry: one complete 14-byte-header frame + its PCM payload (for v1 / PCM fallback). */
    void broadcast_v2_frame(const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len, uint8_t flags);

    /**
     * Optional tap for v2 capture frames (used by the cloud relay publisher). Called synchronously
     * on the capture thread before the frame is handed to the network thread; it must not block
     * or throw. Null by default, so LAN behaviour is unchanged when no tap is installed.
     */
    using v2_frame_tap_t = std::function<void(const uint8_t* frame, size_t frame_len, uint8_t flags)>;
    void set_v2_frame_tap(v2_frame_tap_t tap);
    /** Non-empty when the connected phone lacked Opus and the PC fell back to PCM. */
    std::string get_codec_notice() const;
    uint32_t get_peer_stats(int which) const;
    /** Drift correction in ppm requested by the phone's jitter-buffer feedback (0 = none). */
    int get_recommended_drift_ppm() const { return _drift_ppm.load(std::memory_order_relaxed); }
    bool get_drift_control_enabled() const { return _drift_control_enabled.load(std::memory_order_acquire); }
    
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

    // ---- v2 state
    uint16_t _base_port = 42730;
    // Read on the io thread at handshake time, written by the UI/start thread; atomics make a
    // change made while the server is running apply to the next connection immediately.
    std::atomic<int> _configured_proto_version{ 2 };
    std::atomic<int> _configured_codec{ 0 };
    std::atomic<int> _configured_frame_ms_x10{ 75 };
    // PCM fallback assembler (Opus frame -> 7.5 ms PCM v2 frames for v2 peers that negotiated PCM).
    // Only touched inside the io_context thread.
    std::vector<uint8_t> _pcm_fallback_carry;
    uint32_t _fb_seq = 0;
    uint32_t _fb_ts = 0;
    // Optional cloud-publish tap for v2 frames. Held as a shared_ptr so the capture thread can
    // take a local copy under the lock and run it without racing an unset on the UI thread.
    mutable std::mutex _v2_tap_mutex;
    std::shared_ptr<v2_frame_tap_t> _v2_tap;

    mutable std::mutex _notice_mutex;
    std::string _codec_notice;
    uint32_t _peer_stats_cache[6]{};
    std::atomic_int _drift_ppm{ 0 };
    /**
     * Whether the running capture framer was configured for variable-rate drift compensation
     * (started under v2). A server started in v1 mode and switched live to v2 keeps the non-VR
     * framer, so its stats reports must not move _drift_ppm — that would repeatedly rebuild a
     * fixed-rate resampler mid-stream and click. Restart is required to enable drift control.
     */
    std::atomic_bool _drift_control_enabled{ false };
};

#endif // !NETWORK_MANAGER_HPP