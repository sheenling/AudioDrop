/*
   AudioDrop Relay client (ARP/1) — TLS/TCP transport for the optional cloud relay.

   Wire contract: protos/relay.proto and docs/18-server-relay-plan.md §4.
   Every frame is u32le len | u8 type | body[len-1] with 1 <= len <= 16384
   (MEDIA frames <= 1500). Control bodies are protobuf; MEDIA bodies are
   u16le stream_id | 14-byte AudioDrop v2 header | Opus payload.

   The pure framing / invite / token helpers are at the top of this header and
   have no socket or thread side effects, so relay_frame_test can exercise them.
*/

#ifndef RELAY_CLIENT_HPP
#define RELAY_CLIENT_HPP

#include <cstddef>
#include <cstdint>
#include <functional>
#include <map>
#include <memory>
#include <string>
#include <vector>

#include "pcm_v2.hpp"

namespace relay {

// ---------------------------------------------------------------- wire framing
namespace frame {

constexpr uint32_t kHeaderBytes = 5;        // u32le len + u8 type
constexpr uint32_t kMaxFrameLen = 16384;    // max value of the u32le length field
constexpr uint32_t kMaxMediaFrameLen = 1500;
constexpr uint32_t kMaxMediaBody = kMaxMediaFrameLen - 1; // len field is 1 (type) + body
constexpr uint32_t kMediaStreamIdBytes = 2;               // u16le stream_id prefix of a MEDIA body

constexpr uint8_t kTypeAuth = 0x01;
constexpr uint8_t kTypeWelcome = 0x02;
constexpr uint8_t kTypePublishReq = 0x03;
constexpr uint8_t kTypePublishResult = 0x04;
constexpr uint8_t kTypeSubscribe = 0x05;
constexpr uint8_t kTypeStreamEvent = 0x06;
constexpr uint8_t kTypePing = 0x07;
constexpr uint8_t kTypePong = 0x08;
constexpr uint8_t kTypeError = 0x09;
constexpr uint8_t kTypeUnpublish = 0x0A;
constexpr uint8_t kTypeMedia = 0x10;

constexpr uint32_t kProtoMin = 1;
constexpr uint32_t kProtoMax = 1;
constexpr uint32_t kDefaultHeartbeatMs = 5000;
constexpr uint32_t kIdleTimeoutMs = 20000;

// Publish metadata bounds (docs/19-relay-protocol.md §6.3); the server enforces the same values.
constexpr uint32_t kMaxLabelBytes = 255;
constexpr uint32_t kMaxSourceKindBytes = 64;

enum class parse_status { ok, need_more, invalid };

struct frame_view {
    uint8_t type = 0;
    const uint8_t* body = nullptr;
    size_t body_len = 0;
    size_t total_len = 0; // 4 + len
};

/** Encodes one complete wire frame (4-byte length + type + body). */
bool encode_frame(uint8_t type, const uint8_t* body, size_t body_len, std::vector<uint8_t>& out,
                  std::string* error = nullptr);

/** Incrementally parses one frame from the start of `data`. */
parse_status parse_frame(const uint8_t* data, size_t avail, frame_view& out, std::string* error = nullptr);

uint16_t read_u16le(const uint8_t* p);
uint32_t read_u32le(const uint8_t* p);
void write_u16le(uint8_t* p, uint16_t v);
void write_u32le(uint8_t* p, uint32_t v);

/**
 * MEDIA body: u16le stream_id | 14-byte AudioDrop v2 header | Opus payload.
 * The v2 frame must be a complete Opus frame (bit3 of flags set, payload_len 1..1440).
 */
bool encode_media_body(uint16_t stream_id, const uint8_t* v2_frame, size_t v2_frame_len,
                       std::vector<uint8_t>& out, std::string* error = nullptr);
bool decode_media_body(const uint8_t* body, size_t len, uint16_t& stream_id, pcm_v2::header& hdr,
                       const uint8_t*& opus, size_t& opus_len, std::string* error = nullptr);

/** Reconnect backoff: base 0.5/1/2/4/8 s, ±20 % jitter, never above 8 s. */
uint32_t reconnect_delay_ms(int attempt, float jitter01);

} // namespace frame

// ---------------------------------------------------------------- invite / token
struct token_payload {
    std::string room;
    std::string id;
    bool pub = false;
    bool sub = false;
    int64_t iat = 0;
    int64_t exp = 0;
};

struct invite_info {
    std::string host;              // IP literal or DNS name as shown in the invite
    uint16_t port = 443;
    std::string ca_b64;            // standard base64 (with padding) of the CA DER certificate
    std::vector<uint8_t> ca_der;   // decoded CA certificate (DER)
    std::string token;             // ad1.<payload>.<hmac>; treated as a credential, never logged
    token_payload payload;         // decoded token claims (display only, no HMAC check client-side)
};

/** Decodes an ad1 token payload (room / id / pub / sub / iat / exp). No signature check. */
bool parse_token(const std::string& token, token_payload& out, std::string* error = nullptr);

/** Parses an invite code: AD1.<b64url(JSON{v,host,port,ca,token})>. */
bool parse_invite(const std::string& text, invite_info& out, std::string* error = nullptr);

/** Rebuilds an invite from separately persisted settings fields (same validation as parse_invite). */
bool build_invite(const std::string& host, uint16_t port, const std::string& ca_b64,
                  const std::string& token, invite_info& out, std::string* error = nullptr);

/** SHA-256 of the DER certificate, 64 lowercase hex characters. */
std::string ca_fingerprint_hex(const std::vector<uint8_t>& der);
/** Groups a hex string in blocks of `group` characters separated by spaces. */
std::string format_hex_groups(const std::string& hex, size_t group = 8);

/** Credential-safe rendering for logs: never contains token material. */
std::string mask_token(const std::string& token);

/** True when host is an IPv4 or IPv6 literal (surrounding brackets allowed). */
bool is_ip_literal(const std::string& host);
std::string strip_ipv6_brackets(const std::string& host);

/** Standard base64 (with padding) and base64/base64url decoding (padding optional). */
std::string base64_encode(const uint8_t* data, size_t len);
bool base64_decode(const std::string& in, std::vector<uint8_t>& out, bool url = false,
                   std::string* error = nullptr);

// Minimal flat JSON object reader (string / integer / bool / null values) for the two
// small invite objects. Unknown value shapes (arrays / nested objects) are rejected.
struct json_scalar {
    enum kind_t { null_v, string_v, number_v, bool_v } kind = null_v;
    std::string str;
    double num = 0.0;
    bool b = false;

    bool as_int(int64_t& v) const;
};
bool parse_flat_json(const std::string& text, std::map<std::string, json_scalar>& out,
                     std::string* error = nullptr);

// ---------------------------------------------------------------- client
class relay_client {
public:
    enum class state_t { disconnected, connecting, authenticating, connected, reconnecting };

    struct stream_info {
        uint32_t stream_id = 0;
        std::string identity;
        std::string label;
        std::string source_kind;
        uint32_t channels = 0;
        uint32_t frame_ms = 0;
        uint32_t bitrate_bps = 0;
    };

    struct peer_info {
        std::string identity;
        std::string device;
        bool pub = false;
        bool sub = false;
    };

    struct snapshot_t {
        state_t state = state_t::disconnected;
        std::string last_error;
        std::string last_publish_error;
        bool publish_requested = false;
        bool publish_in_flight = false;
        bool publishing = false;
        uint32_t own_stream_id = 0;
        bool grants_pub = false;
        bool grants_sub = false;
        uint64_t session_id = 0;
        uint32_t heartbeat_ms = frame::kDefaultHeartbeatMs;
        int rtt_ms = -1;              // -1 until the first PONG
        uint64_t rx_bytes = 0;        // wire bytes received
        uint64_t tx_bytes = 0;        // wire bytes written
        uint64_t rx_media_frames = 0;
        uint64_t tx_media_frames = 0;
        uint64_t tx_dropped = 0;      // publish queue drop-oldest count
        uint64_t tx_ignored = 0;      // non-Opus / malformed frames ignored on the tap
        uint32_t reconnect_in_ms = 0; // delay currently being waited out (reconnecting)
        std::vector<stream_info> streams;
        std::vector<peer_info> peers;
    };

    /**
     * Media callback: one complete v2 frame (14-byte header + Opus payload) and its stream id.
     * Invoked on the client's io thread; must not block (relay_mixer only enqueues).
     */
    using media_cb = std::function<void(uint16_t stream_id, const uint8_t* v2_frame, size_t v2_frame_len)>;
    using stream_event_cb = std::function<void(bool joined, uint32_t stream_id)>;

    explicit relay_client(std::string device_name);
    ~relay_client();
    relay_client(const relay_client&) = delete;
    relay_client& operator=(const relay_client&) = delete;

    void set_media_callback(media_cb cb);
    void set_stream_event_callback(stream_event_cb cb);

    /** Starts (or replaces) the connection loop using the invite's CA, host, port and token. */
    void connect(const invite_info& invite);
    /** Stops the connection loop; keeps the object usable for a later connect(). */
    void disconnect();
    /** Stops the io thread and releases all sockets. Idempotent. */
    void shutdown();

    /** Publish local capture (Opus v2 frames from the network_manager tap). */
    void set_publish(bool enabled, const std::string& source_kind, const std::string& label);
    /** Capture-thread entry: queues one v2 Opus frame. No network I/O; safe to call concurrently. */
    void push_published_frame(const uint8_t* v2_frame, size_t v2_frame_len, uint8_t flags);

    /** Replaces the desired subscription set (diffed against the server and replayed on reconnect). */
    void set_subscriptions(const std::vector<uint32_t>& stream_ids);
    /** Incremental subscription update; both lists are merged into the desired set. */
    void subscribe(const std::vector<uint32_t>& add, const std::vector<uint32_t>& remove);

    snapshot_t snapshot() const;

private:
    struct impl;
    std::shared_ptr<impl> impl_;
};

} // namespace relay

#endif // RELAY_CLIENT_HPP
