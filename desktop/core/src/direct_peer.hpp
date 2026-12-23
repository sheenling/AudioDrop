/*
   AudioDrop Direct LAN peer (ADP/1) — plain-TCP, server-less one-to-one audio link.

   Wire contract: docs/20-direct-lan.md, protos/relay.proto and docs/19-relay-protocol.md §3-§5.
   Reuses the ARP/1 framing helpers from relay_client.hpp: every frame is
   u32le len | u8 type | body[len-1] with 1 <= len <= 16384 (MEDIA <= 1500); control bodies are
   protobuf messages from protos/relay.proto; MEDIA bodies are
   u16le stream_id | 14-byte AudioDrop v2 header | Opus payload.

   There is no TLS: Direct LAN is plaintext on the local network and the 6-digit pairing code
   only gates joining (it is not authentication against an eavesdropper).

   One instance is either a host (listens on 0.0.0.0:port and accepts one guest at a time) or a
   guest (connects to host:port), never both. All network I/O runs on the object's own io thread,
   following relay_client's pimpl / io-thread / snapshot pattern.
*/

#ifndef DIRECT_PEER_HPP
#define DIRECT_PEER_HPP

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include <vector>

namespace direct {

class direct_peer {
public:
    enum class mode_t { off, host, guest };
    enum class state_t { idle, listening, connecting, authenticating, connected, failed };

    /** One RECEIVED remote stream (never our own published stream). */
    struct stream_info {
        uint32_t stream_id = 0;
        std::string identity;
        std::string label;
        std::string source_kind;
        uint32_t channels = 0;
        uint32_t frame_ms = 0;
        uint32_t bitrate_bps = 0;
    };

    struct snapshot_t {
        mode_t mode = mode_t::off;
        state_t state = state_t::idle;
        uint64_t state_seq = 0;       // bumped on every state transition (UI: react to a new failure once)
        std::string last_error;
        std::string last_publish_error;
        uint16_t listen_port = 0;     // host: bound port while the listener is up, else 0
        std::string peer_device;      // host: guest's AuthRequest.device; guest: "host" (not carried by WELCOME)
        std::string peer_identity;    // host: peer device name (or "guest"); guest: "host"
        uint64_t session_id = 0;
        int rtt_ms = -1;              // -1 until the first matching PONG
        uint64_t rx_bytes = 0;        // wire bytes received
        uint64_t tx_bytes = 0;        // wire bytes written
        uint64_t rx_media_frames = 0;
        uint64_t tx_media_frames = 0;
        uint64_t tx_dropped = 0;      // publish queue drop-oldest count
        uint64_t tx_ignored = 0;      // non-Opus / malformed frames ignored on the tap
        bool publish_requested = false;
        bool publish_in_flight = false;
        bool publishing = false;
        uint32_t own_stream_id = 0;   // id granted by the peer for OUR published stream
        uint32_t heartbeat_ms = 5000;
        std::vector<stream_info> streams; // RECEIVED remote streams only
    };

    /**
     * Media callback: one complete v2 frame (14-byte header + Opus payload) and its received
     * stream id. Invoked on the peer's io thread; must not block (relay_mixer only enqueues).
     */
    using media_cb = std::function<void(uint16_t stream_id, const uint8_t* v2_frame, size_t v2_frame_len)>;

    explicit direct_peer(std::string device_name);
    ~direct_peer();
    direct_peer(const direct_peer&) = delete;
    direct_peer& operator=(const direct_peer&) = delete;

    void set_media_callback(media_cb cb);

    /**
     * Host mode: bind 0.0.0.0:port and wait for one guest at a time. pairing_code must be exactly
     * 6 ASCII digits (see generate_pairing_code()). The listener stays up across guest
     * disconnects; a second guest is refused with ERROR{LIMIT_EXCEEDED} without disturbing the
     * active session. Bind failure -> state failed with last_error.
     */
    void start_host(uint16_t port, const std::string& pairing_code);

    /**
     * Guest mode: resolve/connect to host:port, send AUTH with pairing_code and wait for WELCOME.
     * One attempt per call; failure -> state failed with last_error (no auto-reconnect).
     */
    void connect(const std::string& host, uint16_t port, const std::string& pairing_code);

    /** Stop the host listener + guest session (or drop the guest attempt). Resets session state, keeps publish_requested. */
    void disconnect();
    /** Stop the io thread and release all sockets. Idempotent. */
    void shutdown();

    /** Desired publish state; persists across disconnects and is replayed on the next session. */
    void set_publish(bool enabled, const std::string& source_kind, const std::string& label);
    /** Capture-thread entry: queue one v2 Opus frame. No blocking, never throws. */
    void push_published_frame(const uint8_t* v2_frame, size_t v2_frame_len, uint8_t flags);

    snapshot_t snapshot() const;

    /** Cryptographically random 6-digit pairing code ("000000".."999999", leading zeros kept). */
    static std::string generate_pairing_code();
    /** True when code is exactly 6 ASCII digits. */
    static bool is_valid_pairing_code(const std::string& code);

private:
    struct impl;
    std::shared_ptr<impl> impl_;
};

} // namespace direct

#endif // DIRECT_PEER_HPP
