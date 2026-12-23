/*
   AudioDrop Direct LAN peer (ADP/1) — plain-TCP host/guest implementation.
   See direct_peer.hpp for the contract and docs/20-direct-lan.md for the frozen protocol.
*/

#include "direct_peer.hpp"
#include "relay_publish.hpp"

#include "pre_asio.hpp"
#include <asio.hpp>

#include "pcm_v2.hpp"
#include "relay_client.hpp"
#include "relay.pb.h"

#include <spdlog/spdlog.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <random>
#include <thread>
#include <utility>
#include <vector>

namespace direct {
namespace {

namespace rpb = audiodrop::relay::v1;

constexpr auto kTickInterval = std::chrono::milliseconds(100);
constexpr auto kAuthWindow = std::chrono::milliseconds(10000);
constexpr auto kIdleTimeout = std::chrono::milliseconds(relay::frame::kIdleTimeoutMs); // 20 s
constexpr auto kCloseFlushTimeout = std::chrono::milliseconds(2000);
constexpr size_t kMaxPending = 8; // unauthenticated host connections waiting for AUTH
// Connections flushing their ERROR frame are kept at most this many (each lives <= 2 s). Without
// a cap a LAN peer that opens connections in a loop (or fails AUTH repeatedly) could hold one
// socket per attempt for 2 s and exhaust the process fd limit.
constexpr size_t kMaxClosing = 32;
constexpr const char* kHostPeerName = "host";
constexpr const char* kGuestFallbackName = "guest";

// ---------------------------------------------------------------- small pure helpers
using relay::constant_time_equal;
using relay::frame::error_code_name;
using relay::media_queue;
using relay::parse_proto;
using relay::publish_cfg;
using relay::publish_state;
using relay::sanitize_device;
using relay::trim_ascii;
using relay::truncate_utf8_bytes;
using relay::valid_utf8;

uint64_t random_nonzero_u64()
{
    std::random_device rd;
    uint64_t v = 0;
    for (int i = 0; i < 2; ++i) {
        v = (v << 32) ^ static_cast<uint64_t>(rd());
    }
    v ^= static_cast<uint64_t>(std::chrono::steady_clock::now().time_since_epoch().count());
    // splitmix64 finaliser: a usable session id even if random_device were weak
    v += 0x9E3779B97F4A7C15ull;
    v = (v ^ (v >> 30)) * 0xBF58476D1CE4E5B9ull;
    v = (v ^ (v >> 27)) * 0x94D049BB133111EBull;
    v ^= v >> 31;
    return v == 0 ? 1 : v;
}

// Same validation and reasons as the Go relay server (relay/internal/server/conn.go).
std::string validate_publish_request(const rpb::PublishRequest& m)
{
    if (m.codec() != rpb::CODEC_OPUS) {
        return "unsupported codec (only CODEC_OPUS is supported)";
    }
    if (m.sample_rate() != 48000) {
        return "sample_rate must be 48000";
    }
    if (m.channels() != 1 && m.channels() != 2) {
        return "channels must be 1 or 2";
    }
    if (m.frame_ms() != 10 && m.frame_ms() != 20) {
        return "frame_ms must be 10 or 20";
    }
    if (m.bitrate_bps() < 6000 || m.bitrate_bps() > 256000) {
        return "bitrate_bps must be in [6000, 256000]";
    }
    return {};
}

} // namespace

// ================================================================ implementation
struct direct_peer::impl {
    using tcp = asio::ip::tcp;
    using steady_timer = asio::steady_timer;
    using clock = std::chrono::steady_clock;

    struct conn {
        explicit conn(asio::io_context& ioc) : socket(ioc), resolver(ioc) {}

        tcp::socket socket;
        tcp::resolver resolver;

        // inbound framing (io thread)
        std::array<uint8_t, 5> hdr{};
        std::vector<uint8_t> read_body;

        // role / lifecycle (io thread)
        bool host_side = false;
        bool connected = false; // handshake complete for this connection
        bool closing = false;   // ERROR queued / being flushed; close as soon as the writer drains
        bool graceful = false;  // ERROR flushed: FIN sent, draining inbound bytes before full close
        bool socket_closed = false;
        clock::time_point accepted_at{};

        // writer (io thread only; ctrl_q is only touched on the io thread)
        bool writing = false;
        std::deque<std::vector<uint8_t>> ctrl_q;

        // liveness + heartbeat (io thread)
        clock::time_point last_rx{};
        clock::time_point last_tx{};
        clock::time_point ping_sent_at{};
        uint64_t next_nonce = 1;
        uint64_t pending_ping_nonce = 0;
        bool have_pending_ping = false;

        // session info (io thread)
        std::string peer_device;
        uint64_t session_id = 0;
        uint32_t heartbeat_ms = relay::frame::kDefaultHeartbeatMs;
        uint32_t max_frame_len = relay::frame::kMaxFrameLen;
        bool granted_pub = false;
        uint32_t next_stream_id = 1;
    };
    using conn_ptr = std::shared_ptr<conn>;

    explicit impl(std::string device)
        : device_name_(std::move(device)), ioc_(), tick_timer_(ioc_)
    {
        tick_timer_.expires_after(kTickInterval);
        tick_timer_.async_wait([this](const asio::error_code& ec) {
            if (!ec) {
                tick();
            }
        });
        thread_ = std::thread([this] {
            try {
                ioc_.run();
            } catch (const std::exception& e) {
                spdlog::error("direct: io thread exception: {}", e.what());
            }
        });
    }

    ~impl()
    {
        stop_thread();
    }

    void stop_thread()
    {
        bool expected = false;
        if (!stopped_.compare_exchange_strong(expected, true)) {
            return;
        }
        stop_flag_.store(true, std::memory_order_release);
        asio::post(ioc_, [this] {
            do_shutdown_io();
            ioc_.stop();
        });
        if (thread_.joinable()) {
            if (thread_.get_id() == std::this_thread::get_id()) {
                thread_.detach();
            } else {
                thread_.join();
            }
        }
        // Safety net when the io thread had already stopped (posted handler never ran).
        do_shutdown_io();
        {
            std::lock_guard<std::mutex> lk(mu_);
            mode_ = mode_t::off;
            set_state_locked(state_t::idle);
            last_error_.clear();
            ps_.clear_last_error();
            listen_port_ = 0;
            clear_session_locked();
        }
    }

    // ---------------------------------------------------------- helpers
    static bool welcome_strings_valid(const rpb::Welcome& w)
    {
        for (const auto& s : w.streams()) {
            if (!valid_utf8(s.identity()) || !valid_utf8(s.label()) || !valid_utf8(s.source_kind())) {
                return false;
            }
        }
        for (const auto& p : w.peers()) {
            if (!valid_utf8(p.identity()) || !valid_utf8(p.device())) {
                return false;
            }
        }
        return true;
    }

    static std::string parse_peer_error(const uint8_t* body, size_t len)
    {
        rpb::Error err;
        if (!parse_proto(err, body, len) || !valid_utf8(err.message())) {
            return "peer error (malformed ERROR frame)";
        }
        std::string msg = std::string("peer error ") + error_code_name(static_cast<int>(err.code()));
        if (!err.message().empty()) {
            msg += ": " + err.message();
        }
        return msg;
    }

    static void close_conn_socket(const conn_ptr& c)
    {
        if (!c || c->socket_closed) {
            return;
        }
        c->socket_closed = true;
        asio::error_code ec;
        c->resolver.cancel();
        c->socket.shutdown(tcp::socket::shutdown_both, ec);
        ec.clear();
        c->socket.close(ec);
        c->writing = false;
        c->ctrl_q.clear();
    }

    bool is_pending(const conn_ptr& c) const
    {
        return std::find(pending_.begin(), pending_.end(), c) != pending_.end();
    }

    bool remove_pending(const conn_ptr& c)
    {
        auto it = std::find(pending_.begin(), pending_.end(), c);
        if (it == pending_.end()) {
            return false;
        }
        pending_.erase(it);
        return true;
    }

    bool is_current(const conn_ptr& c) const
    {
        return c && !c->socket_closed && !c->closing && (c == conn_ || is_pending(c));
    }

    // ---------------------------------------------------------- state mutators (mu_ held)
    void clear_session_locked()
    {
        session_id_ = 0;
        peer_device_.clear();
        peer_identity_.clear();
        rtt_ms_ = -1;
        streams_.clear();
        ps_.on_session_lost();
        heartbeat_ms_ = relay::frame::kDefaultHeartbeatMs;
    }

    // Every state transition goes through here (mu_ held) so snapshot().state_seq lets the UI
    // tell a stale "failed" snapshot (from before a retry was posted) from a fresh failure.
    void set_state_locked(state_t s)
    {
        if (state_ != s) {
            state_ = s;
            ++state_seq_;
        }
    }

    // ---------------------------------------------------------- control frame helpers (io thread)
    template <typename Msg>
    void enqueue_control(const conn_ptr& c, uint8_t type, const Msg& msg)
    {
        if (!c || c->socket_closed) {
            return;
        }
        std::string body;
        if (!msg.SerializeToString(&body)) {
            spdlog::warn("direct: failed to serialize control message type 0x{:02x}", type);
            return;
        }
        std::vector<uint8_t> wire;
        std::string err;
        if (!relay::frame::encode_frame(type, reinterpret_cast<const uint8_t*>(body.data()), body.size(), wire, &err)) {
            spdlog::warn("direct: failed to encode control frame type 0x{:02x}: {}", type, err);
            return;
        }
        c->ctrl_q.push_back(std::move(wire));
    }

    template <typename Msg>
    void send_control(const conn_ptr& c, uint8_t type, const Msg& msg)
    {
        if (!c || c->socket_closed) {
            return;
        }
        enqueue_control(c, type, msg);
        kick_writer(c);
    }

    void send_ping(const conn_ptr& c, clock::time_point now)
    {
        if (!c || c->socket_closed || !c->connected || c->closing) {
            return;
        }
        const uint64_t nonce = c->next_nonce++;
        if (c->next_nonce == 0) {
            c->next_nonce = 1;
        }
        c->pending_ping_nonce = nonce;
        c->have_pending_ping = true;
        c->ping_sent_at = now;
        rpb::Ping ping;
        ping.set_nonce(nonce);
        send_control(c, relay::frame::kTypePing, ping);
    }

    void send_unpublish(const conn_ptr& c, uint16_t stream_id)
    {
        rpb::Unpublish u;
        u.set_stream_id(stream_id);
        send_control(c, relay::frame::kTypeUnpublish, u);
    }

    void send_publish_result(const conn_ptr& c, bool ok, uint16_t stream_id, const std::string& reason)
    {
        rpb::PublishResult r;
        r.set_ok(ok);
        r.set_stream_id(stream_id);
        if (!reason.empty()) {
            r.set_reason(reason);
        }
        send_control(c, relay::frame::kTypePublishResult, r);
    }

    void send_publish_request_now(const conn_ptr& c, const publish_cfg& cfg)
    {
        if (!c || c->socket_closed || !c->connected || c->closing) {
            return;
        }
        rpb::PublishRequest req;
        req.set_codec(rpb::CODEC_OPUS);
        req.set_sample_rate(48000);
        req.set_channels(2);
        req.set_frame_ms(10);
        req.set_bitrate_bps(160000);
        req.set_label(cfg.label);
        req.set_source_kind(cfg.kind);
        send_control(c, relay::frame::kTypePublishReq, req);
        spdlog::info("direct: publish request opus 48000/2 10ms 160k source_kind={} label={}", cfg.kind, cfg.label);
    }

    // ---------------------------------------------------------- writer (io thread; one write in flight per conn)
    void kick_writer(const conn_ptr& c)
    {
        if (!c || c->socket_closed || c->writing) {
            return;
        }
        std::vector<uint8_t> wire;
        bool is_media = false;
        if (!c->ctrl_q.empty()) {
            wire = std::move(c->ctrl_q.front());
            c->ctrl_q.pop_front();
            is_media = wire.size() >= relay::frame::kHeaderBytes && wire[4] == relay::frame::kTypeMedia;
        } else if (!c->closing && c == conn_ && c->connected) {
            uint32_t sid = 0;
            {
                std::lock_guard<std::mutex> ml(mu_);
                sid = ps_.own_stream_id();
            }
            if (sid == 0) {
                media_q_.clear();
            } else {
                is_media = media_q_.pop_wire(static_cast<uint16_t>(sid), wire);
            }
        }
        if (wire.empty()) {
            if (c->closing) {
                finish_close(c);
            }
            return;
        }
        c->writing = true;
        auto buf = std::make_shared<std::vector<uint8_t>>(std::move(wire));
        asio::async_write(c->socket, asio::buffer(*buf),
                          [this, c, buf, is_media](const asio::error_code& ec, std::size_t n) {
                              c->writing = false;
                              if (c->socket_closed) {
                                  return;
                              }
                              if (ec) {
                                  if (c->closing) {
                                      finish_close(c);
                                  } else {
                                      fail_conn(c, "send failed: " + ec.message(), true);
                                  }
                                  return;
                              }
                              tx_bytes_.fetch_add(n, std::memory_order_relaxed);
                              if (is_media) {
                                  tx_media_frames_.fetch_add(1, std::memory_order_relaxed);
                              }
                              c->last_tx = clock::now();
                              kick_writer(c);
                          });
    }

    // ERROR frame was written: send FIN (half-close), then discard inbound bytes until the peer
    // closes (or the closing_ deadline expires) before releasing the socket. Closing a socket
    // that still has unread data queued sends RST, which on Windows can discard the ERROR frame
    // before the peer reads it (e.g. when the peer answered our PING in the same instant).
    void finish_close(const conn_ptr& c)
    {
        if (!c || c->socket_closed) {
            return;
        }
        if (c->graceful) {
            close_conn_socket(c);
            return;
        }
        c->graceful = true;
        asio::error_code ec;
        c->socket.shutdown(tcp::socket::shutdown_send, ec);
        if (ec) {
            close_conn_socket(c);
            return;
        }
        // Abort a read that may still be pending from start_read() (e.g. the 10 s AUTH timeout
        // fires while the header read is outstanding); its handler sees is_current(c) == false and
        // returns, so the drain read below is the only read on this socket.
        asio::error_code cec;
        c->socket.cancel(cec);
        start_drain(c, std::make_shared<std::array<uint8_t, 512>>());
    }

    void start_drain(const conn_ptr& c, const std::shared_ptr<std::array<uint8_t, 512>>& buf)
    {
        if (c->socket_closed) {
            return;
        }
        c->socket.async_read_some(asio::buffer(*buf), [this, c, buf](const asio::error_code& ec, std::size_t) {
            if (c->socket_closed) {
                return;
            }
            if (ec) {
                close_conn_socket(c); // peer closed (EOF/reset) or read error: safe to release now
                return;
            }
            start_drain(c, buf); // discard until the peer closes or the closing_ deadline fires
        });
    }

    // Queue ERROR (control frames are written first), flush it, then close the socket. The conn
    // must already be (or is about to be) detached from conn_/pending_; the writer and the closing_
    // list keep it alive until the flush finishes or kCloseFlushTimeout expires.
    void send_error_then_close(const conn_ptr& c, int code, const std::string& msg)
    {
        if (!c || c->socket_closed || c->closing) {
            return;
        }
        if (closing_.size() >= kMaxClosing) {
            // Too many connections already waiting to flush their ERROR: close this one at once
            // (the caller's detach_conn() then just releases the socket).
            close_conn_socket(c);
            return;
        }
        c->closing = true;
        rpb::Error err;
        err.set_code(static_cast<rpb::Error::Code>(code));
        err.set_message(msg);
        enqueue_control(c, relay::frame::kTypeError, err);
        closing_.emplace_back(c, clock::now() + kCloseFlushTimeout);
        kick_writer(c);
    }

    // Detaches c from the active session / pending set, updates the snapshot state, and closes
    // the socket unless c is flushing an ERROR (then the writer closes it).
    void detach_conn(const conn_ptr& c, bool keep_error, const std::string& error_text)
    {
        if (!c) {
            return;
        }
        const bool had_active = (conn_ == c);
        const bool was_pending = remove_pending(c);
        if (had_active) {
            conn_.reset();
            publish_active_.store(false, std::memory_order_release);
            media_q_.clear();
            bool host = false;
            bool guest = false;
            {
                std::lock_guard<std::mutex> lk(mu_);
                host = mode_ == mode_t::host;
                guest = mode_ == mode_t::guest;
                clear_session_locked();
                if (host) {
                    if (listening_ && acceptor_) {
                        set_state_locked(pending_.empty() ? state_t::listening : state_t::authenticating);
                        last_error_ = keep_error ? error_text : std::string();
                    } else {
                        mode_ = mode_t::off;
                        set_state_locked(state_t::idle);
                        last_error_.clear();
                    }
                } else if (guest) {
                    set_state_locked(state_t::failed);
                    last_error_ = error_text.empty() ? "connection closed" : error_text;
                } else {
                    set_state_locked(state_t::idle);
                }
            }
            if (keep_error) {
                spdlog::warn("direct: connection lost: {}", error_text);
            } else if (host) {
                spdlog::info("direct: guest left, listening again");
            } else if (guest) {
                spdlog::info("direct: disconnected");
            }
        } else if (was_pending) {
            std::lock_guard<std::mutex> lk(mu_);
            if (mode_ == mode_t::host && listening_ && acceptor_ && !conn_) {
                set_state_locked(pending_.empty() ? state_t::listening : state_t::authenticating);
                if (keep_error) {
                    last_error_ = error_text;
                }
            }
        }
        if (!c->closing) {
            close_conn_socket(c);
        }
    }

    void fail_conn(const conn_ptr& c, const std::string& reason, bool keep_error)
    {
        detach_conn(c, keep_error, reason);
    }

    // Sends ERROR{code, msg} and closes the connection after flushing it.
    void reject_conn(const conn_ptr& c, int code, const std::string& msg, bool keep_error = true)
    {
        const std::string reason = std::string(error_code_name(code)) + ": " + msg;
        send_error_then_close(c, code, msg);
        detach_conn(c, keep_error, reason);
    }

    // ---------------------------------------------------------- session teardown (io thread)
    void do_shutdown_io()
    {
        listening_ = false;
        if (acceptor_) {
            asio::error_code ec;
            acceptor_->close(ec);
            acceptor_.reset();
        }
        auto pend = pending_;
        pending_.clear();
        for (const auto& c : pend) {
            close_conn_socket(c);
        }
        if (conn_) {
            auto c = conn_;
            conn_.reset();
            close_conn_socket(c);
        }
        for (const auto& entry : closing_) {
            close_conn_socket(entry.first);
        }
        closing_.clear();
        publish_active_.store(false, std::memory_order_release);
        media_q_.clear();
    }

    // Closes the listener + every connection silently and resets the snapshot to off/idle.
    // Keeps the publish wish (ps_.on_session_lost).
    void stop_session_io()
    {
        do_shutdown_io();
        std::lock_guard<std::mutex> lk(mu_);
        mode_ = mode_t::off;
        set_state_locked(state_t::idle);
        last_error_.clear();
        ps_.clear_last_error();
        listen_port_ = 0;
        clear_session_locked();
    }

    // ---------------------------------------------------------- host: listener
    void start_accept()
    {
        if (!acceptor_ || !listening_) {
            return;
        }
        auto c = std::make_shared<conn>(ioc_);
        c->host_side = true;
        auto acc = acceptor_;
        acc->async_accept(c->socket, [this, c, acc](const asio::error_code& ec) {
            if (ec) {
                if (ec != asio::error::operation_aborted && listening_ && acceptor_ == acc) {
                    spdlog::debug("direct: accept failed: {}", ec.message());
                    start_accept();
                }
                return;
            }
            if (listening_ && acceptor_ == acc) {
                start_accept(); // keep accepting: a second guest may arrive while one is active
            }
            if (listening_ && acceptor_ == acc) {
                on_host_accept(c);
            } else {
                close_conn_socket(c);
            }
        });
    }

    void on_host_accept(const conn_ptr& c)
    {
        asio::error_code opt_ec;
        c->socket.set_option(tcp::no_delay(true), opt_ec);
        c->socket.set_option(asio::socket_base::send_buffer_size(16384), opt_ec);
        c->socket.set_option(asio::socket_base::receive_buffer_size(16384), opt_ec);
        c->socket.set_option(asio::socket_base::keep_alive(true), opt_ec);
        c->accepted_at = clock::now();
        c->last_rx = c->accepted_at;
        if (pending_.size() >= kMaxPending) {
            reject_conn(c, rpb::Error::LIMIT_EXCEEDED, "too many pending connections", false);
            return;
        }
        pending_.push_back(c);
        {
            std::lock_guard<std::mutex> lk(mu_);
            if (mode_ == mode_t::host && state_ == state_t::listening) {
                set_state_locked(state_t::authenticating);
            }
        }
        start_read(c);
    }

    // Host validation order (docs/20-direct-lan.md §3): every pending TCP connection gets its
    // own 10 s AUTH window and walks the checks in order; a second valid AUTH while a guest is
    // connected is refused with LIMIT_EXCEEDED and leaves the active session untouched.
    void handle_host_first_frame(const conn_ptr& c, uint8_t type, const uint8_t* body, size_t len)
    {
        using namespace relay::frame;
        if (type != kTypeAuth) {
            reject_conn(c, rpb::Error::PROTOCOL_ERROR, "first frame must be AUTH");
            return;
        }
        rpb::AuthRequest req;
        if (!parse_proto(req, body, len) || !valid_utf8(req.token()) || !valid_utf8(req.room()) ||
            !valid_utf8(req.identity()) || !valid_utf8(req.device())) {
            reject_conn(c, rpb::Error::BAD_REQUEST, "malformed AUTH");
            return;
        }
        if (req.proto_min() <= 0 || req.proto_max() <= 0 || req.proto_min() > req.proto_max()) {
            reject_conn(c, rpb::Error::BAD_REQUEST, "invalid protocol range");
            return;
        }
        if (req.proto_min() > kProtoMin || req.proto_max() < kProtoMax) {
            reject_conn(c, rpb::Error::UNSUPPORTED, "unsupported protocol version");
            return;
        }
        if (conn_) {
            // Active guest (or a session still winding down): refuse without touching it.
            reject_conn(c, rpb::Error::LIMIT_EXCEEDED, "host already has a guest");
            return;
        }
        if (!constant_time_equal(req.token(), pairing_code_)) {
            reject_conn(c, rpb::Error::AUTH_FAILED, "pairing code mismatch");
            return;
        }

        // Accepted: WELCOME first, then promote this connection to the active session.
        remove_pending(c);
        const uint64_t sid = random_nonzero_u64();
        rpb::Welcome w;
        w.set_session_id(sid);
        w.set_heartbeat_ms(kDefaultHeartbeatMs);
        w.set_max_frame_bytes(kMaxFrameLen);
        w.mutable_grants()->set_pub(true);
        w.mutable_grants()->set_sub(true);

        const auto now = clock::now();
        c->connected = true;
        c->peer_device = sanitize_device(req.device());
        c->session_id = sid;
        c->heartbeat_ms = kDefaultHeartbeatMs;
        c->max_frame_len = kMaxFrameLen;
        c->granted_pub = true;
        c->next_stream_id = 1;
        c->last_rx = now;
        c->last_tx = now;
        c->have_pending_ping = false;
        conn_ = c;

        bool need_publish = false;
        publish_cfg pub_cfg;
        {
            std::lock_guard<std::mutex> lk(mu_);
            clear_session_locked();
            set_state_locked(state_t::connected);
            last_error_.clear();
            ps_.clear_last_error();
            session_id_ = sid;
            peer_device_ = c->peer_device;
            peer_identity_ = c->peer_device.empty() ? kGuestFallbackName : c->peer_device;
            heartbeat_ms_ = kDefaultHeartbeatMs;
            need_publish = ps_.on_session_ready(true, pub_cfg);
        }
        publish_active_.store(false, std::memory_order_release);
        media_q_.clear();
        send_control(c, kTypeWelcome, w);
        spdlog::info("direct: guest joined device={} session={}",
                     c->peer_device.empty() ? "(unnamed)" : c->peer_device, sid);
        if (need_publish) {
            send_publish_request_now(c, pub_cfg);
        }
        send_ping(c, clock::now());
    }

    // ---------------------------------------------------------- guest: handshake
    void handle_guest_first_frame(const conn_ptr& c, uint8_t type, const uint8_t* body, size_t len)
    {
        using namespace relay::frame;
        if (type == kTypeError) {
            fail_conn(c, parse_peer_error(body, len), true);
            return;
        }
        if (type != kTypeWelcome) {
            reject_conn(c, rpb::Error::PROTOCOL_ERROR, "expected WELCOME");
            return;
        }
        rpb::Welcome w;
        if (!parse_proto(w, body, len) || !welcome_strings_valid(w)) {
            reject_conn(c, rpb::Error::BAD_REQUEST, "malformed WELCOME");
            return;
        }
        if (w.session_id() == 0) {
            reject_conn(c, rpb::Error::PROTOCOL_ERROR, "WELCOME has session_id 0");
            return;
        }
        const uint32_t hb = w.heartbeat_ms() ? std::clamp<uint32_t>(w.heartbeat_ms(), 500, 60000) : kDefaultHeartbeatMs;
        const uint32_t mf = w.max_frame_bytes() ? std::min<uint32_t>(w.max_frame_bytes(), kMaxFrameLen) : kMaxFrameLen;
        const bool gpub = w.has_grants() && w.grants().pub();
        std::vector<stream_info> initial;
        for (const auto& s : w.streams()) {
            if (s.stream_id() == 0 || s.stream_id() > 65535) {
                continue;
            }
            stream_info si;
            si.stream_id = s.stream_id();
            si.identity = s.identity();
            si.label = s.label();
            si.source_kind = s.source_kind();
            si.channels = s.channels();
            si.frame_ms = s.frame_ms();
            si.bitrate_bps = s.bitrate_bps();
            initial.push_back(std::move(si));
        }

        const auto now = clock::now();
        c->connected = true;
        c->peer_device = kHostPeerName;
        c->session_id = w.session_id();
        c->heartbeat_ms = hb;
        c->max_frame_len = mf;
        c->granted_pub = gpub;
        c->next_stream_id = 1;
        c->last_rx = now;
        c->last_tx = now;
        c->have_pending_ping = false;

        bool need_publish = false;
        publish_cfg pub_cfg;
        {
            std::lock_guard<std::mutex> lk(mu_);
            clear_session_locked();
            set_state_locked(state_t::connected);
            last_error_.clear();
            ps_.clear_last_error();
            session_id_ = w.session_id();
            peer_device_ = kHostPeerName;
            peer_identity_ = kHostPeerName;
            heartbeat_ms_ = hb;
            streams_ = std::move(initial);
            need_publish = ps_.on_session_ready(gpub, pub_cfg);
            if (ps_.requested() && !gpub) {
                ps_.set_last_error("host did not grant publish");
            }
        }
        publish_active_.store(false, std::memory_order_release);
        media_q_.clear();
        spdlog::info("direct: connected to host session={} heartbeat={} max_frame={}", w.session_id(), hb, mf);
        if (need_publish) {
            send_publish_request_now(c, pub_cfg);
        }
        send_ping(c, clock::now());
    }

    // ---------------------------------------------------------- inbound frames (connected)
    void handle_frame(const conn_ptr& c, uint8_t type, const uint8_t* body, size_t len)
    {
        using namespace relay::frame;
        const auto now = clock::now();
        c->last_rx = now; // any valid frame counts as liveness
        rx_bytes_.fetch_add(static_cast<uint64_t>(kHeaderBytes) + len, std::memory_order_relaxed);
        if (!c->connected) {
            if (c->host_side) {
                handle_host_first_frame(c, type, body, len);
            } else {
                handle_guest_first_frame(c, type, body, len);
            }
            return;
        }
        switch (type) {
        case kTypeAuth:
            reject_conn(c, rpb::Error::PROTOCOL_ERROR, "duplicate AUTH frame");
            break;
        case kTypeWelcome:
            reject_conn(c, rpb::Error::PROTOCOL_ERROR, "unexpected WELCOME frame");
            break;
        case kTypePublishReq:
            handle_publish_req(c, body, len);
            break;
        case kTypePublishResult:
            handle_publish_result(c, body, len);
            break;
        case kTypePing: {
            rpb::Ping ping;
            if (!parse_proto(ping, body, len)) {
                reject_conn(c, rpb::Error::BAD_REQUEST, "malformed Ping");
                return;
            }
            rpb::Pong pong;
            pong.set_nonce(ping.nonce());
            send_control(c, kTypePong, pong);
            break;
        }
        case kTypePong: {
            rpb::Pong pong;
            if (!parse_proto(pong, body, len)) {
                reject_conn(c, rpb::Error::BAD_REQUEST, "malformed Pong");
                return;
            }
            if (c->have_pending_ping && pong.nonce() == c->pending_ping_nonce) {
                const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(now - c->ping_sent_at).count();
                c->have_pending_ping = false;
                std::lock_guard<std::mutex> lk(mu_);
                rtt_ms_ = static_cast<int>(std::clamp<long long>(ms, 0, 60000));
            }
            break;
        }
        case kTypeError:
            // Peer closed after sending ERROR: surface its message, do not send anything back.
            fail_conn(c, parse_peer_error(body, len), true);
            break;
        case kTypeUnpublish:
            handle_unpublish(c, body, len);
            break;
        case kTypeMedia:
            handle_media(c, body, len);
            break;
        default:
            // SUBSCRIBE / STREAM_EVENT are unused in ADP/1; unknown non-media types are ignored.
            break;
        }
    }

    // Receiver side of PUBLISH_REQ: validate (non-fatal rejection), assign a receiver-local id
    // starting at 1, register the stream for the mixer and reply PUBLISH_RESULT.
    void handle_publish_req(const conn_ptr& c, const uint8_t* body, size_t len)
    {
        rpb::PublishRequest req;
        if (!parse_proto(req, body, len) || !valid_utf8(req.label()) || !valid_utf8(req.source_kind())) {
            reject_conn(c, rpb::Error::BAD_REQUEST, "malformed PublishRequest");
            return;
        }
        const std::string reason = validate_publish_request(req);
        if (!reason.empty()) {
            send_publish_result(c, false, 0, reason);
            spdlog::warn("direct: publish request rejected: {}", reason);
            return;
        }
        bool busy = false;
        {
            std::lock_guard<std::mutex> lk(mu_);
            busy = !streams_.empty();
        }
        if (busy) {
            // Non-fatal: the publisher must send UNPUBLISH before requesting another stream.
            send_publish_result(c, false, 0, "stream already active");
            spdlog::warn("direct: publish request rejected: stream already active");
            return;
        }
        const uint32_t sid = c->next_stream_id;
        c->next_stream_id = (sid >= 65535) ? 1 : sid + 1;
        stream_info si;
        si.stream_id = sid;
        si.identity = c->peer_device.empty() ? kGuestFallbackName : c->peer_device;
        si.label = req.label();
        si.source_kind = req.source_kind();
        si.channels = req.channels();
        si.frame_ms = req.frame_ms();
        si.bitrate_bps = req.bitrate_bps();
        {
            std::lock_guard<std::mutex> lk(mu_);
            streams_.push_back(si);
        }
        send_publish_result(c, true, static_cast<uint16_t>(sid), {});
        spdlog::info("direct: accepted publish stream_id={} source_kind={} label={} channels={} frame_ms={} bitrate={}",
                     sid, si.source_kind, si.label, si.channels, si.frame_ms, si.bitrate_bps);
    }

    // Publisher side of PUBLISH_RESULT.
    void handle_publish_result(const conn_ptr& c, const uint8_t* body, size_t len)
    {
        rpb::PublishResult r;
        if (!parse_proto(r, body, len) || !valid_utf8(r.reason())) {
            reject_conn(c, rpb::Error::BAD_REQUEST, "malformed PublishResult");
            return;
        }
        publish_state::result_plan plan;
        publish_cfg cfg_for_request;
        std::string err_text;
        std::string log_kind;
        std::string log_label;
        {
            std::lock_guard<std::mutex> lk(mu_);
            plan = ps_.on_result(r.ok(), r.stream_id(), r.reason());
            switch (plan.action) {
            case publish_state::result_plan::action_t::granted:
                log_kind = ps_.granted().kind;
                log_label = ps_.granted().label;
                break;
            case publish_state::result_plan::action_t::rejected:
                if (plan.invalid_stream_id) {
                    ps_.set_last_error("publish accepted but peer returned an invalid stream id");
                }
                err_text = ps_.last_error();
                break;
            case publish_state::result_plan::action_t::stale_release:
            case publish_state::result_plan::action_t::stale_retry:
                if (plan.send_request) cfg_for_request = ps_.sent();
                break;
            default:
                break;
            }
        }
        switch (plan.action) {
        case publish_state::result_plan::action_t::granted:
            // Drop anything queued before the stream id was known, then let the tap enqueue.
            media_q_.clear();
            publish_active_.store(true, std::memory_order_release);
            spdlog::info("direct: publishing stream={} source_kind={} label={}", plan.stream_id, log_kind, log_label);
            break;
        case publish_state::result_plan::action_t::rejected:
            publish_active_.store(false, std::memory_order_release);
            media_q_.clear();
            spdlog::warn("direct: publish rejected: {}", err_text);
            break;
        case publish_state::result_plan::action_t::stale_release:
            // Grant we no longer need (e.g. toggled off / source changed while the request was in
            // flight) or a duplicate: release it so the peer does not keep a dangling stream.
            publish_active_.store(false, std::memory_order_release);
            media_q_.clear();
            send_unpublish(c, static_cast<uint16_t>(plan.stream_id));
            spdlog::info("direct: released stale publish grant {}", plan.stream_id);
            if (plan.send_request) send_publish_request_now(c, cfg_for_request);
            break;
        case publish_state::result_plan::action_t::stale_retry:
            publish_active_.store(false, std::memory_order_release);
            media_q_.clear();
            if (plan.send_request) send_publish_request_now(c, cfg_for_request);
            break;
        default:
            break;
        }
    }

    void handle_unpublish(const conn_ptr& c, const uint8_t* body, size_t len)
    {
        rpb::Unpublish u;
        if (!parse_proto(u, body, len)) {
            reject_conn(c, rpb::Error::BAD_REQUEST, "malformed Unpublish");
            return;
        }
        bool removed = false;
        {
            std::lock_guard<std::mutex> lk(mu_);
            for (auto it = streams_.begin(); it != streams_.end(); ++it) {
                if (it->stream_id == u.stream_id()) {
                    streams_.erase(it);
                    removed = true;
                    break;
                }
            }
        }
        if (removed) {
            spdlog::info("direct: peer unpublished stream_id={}", u.stream_id());
        }
        // Unknown ids are ignored; no reply.
    }

    void handle_media(const conn_ptr& c, const uint8_t* body, size_t len)
    {
        uint16_t sid = 0;
        pcm_v2::header hdr;
        const uint8_t* opus = nullptr;
        size_t opus_len = 0;
        std::string err;
        if (!relay::frame::decode_media_body(body, len, sid, hdr, opus, opus_len, &err)) {
            reject_conn(c, rpb::Error::PROTOCOL_ERROR, "bad MEDIA frame: " + err);
            return;
        }
        bool known = false;
        {
            std::lock_guard<std::mutex> lk(mu_);
            for (const auto& s : streams_) {
                if (s.stream_id == sid) {
                    known = true;
                    break;
                }
            }
        }
        if (!known) {
            reject_conn(c, rpb::Error::PROTOCOL_ERROR,
                        "MEDIA references stream_id " + std::to_string(static_cast<unsigned>(sid)) +
                            " not granted by this side");
            return;
        }
        rx_media_frames_.fetch_add(1, std::memory_order_relaxed);
        media_cb cb;
        {
            std::lock_guard<std::mutex> lk(cb_mu_);
            cb = on_media_;
        }
        if (cb) {
            try {
                cb(sid, body + relay::frame::kMediaStreamIdBytes, len - relay::frame::kMediaStreamIdBytes);
            } catch (...) {
                spdlog::warn("direct: media callback threw");
            }
        }
    }

    // ---------------------------------------------------------- read loop (io thread)
    void start_read(const conn_ptr& c)
    {
        if (!is_current(c)) {
            return;
        }
        asio::async_read(c->socket, asio::buffer(c->hdr.data(), c->hdr.size()),
                         [this, c](const asio::error_code& ec, std::size_t) {
                             if (!is_current(c)) {
                                 return;
                             }
                             if (ec) {
                                 on_read_error(c, ec);
                                 return;
                             }
                             const uint32_t len = relay::frame::read_u32le(c->hdr.data());
                             const uint8_t type = c->hdr[4];
                             const uint32_t limit = c->max_frame_len
                                                        ? std::min<uint32_t>(c->max_frame_len, relay::frame::kMaxFrameLen)
                                                        : relay::frame::kMaxFrameLen;
                             if (len < 1 || len > limit) {
                                 reject_conn(c, rpb::Error::BAD_REQUEST, "invalid frame length");
                                 return;
                             }
                             if (type == relay::frame::kTypeMedia && len > relay::frame::kMaxMediaFrameLen) {
                                 reject_conn(c, rpb::Error::PROTOCOL_ERROR, "oversized MEDIA frame");
                                 return;
                             }
                             const size_t body_len = static_cast<size_t>(len) - 1;
                             if (body_len == 0) {
                                 handle_frame(c, type, nullptr, 0);
                                 if (is_current(c)) {
                                     start_read(c);
                                 }
                                 return;
                             }
                             c->read_body.resize(body_len);
                             asio::async_read(c->socket, asio::buffer(c->read_body.data(), c->read_body.size()),
                                              [this, c, type](const asio::error_code& ec2, std::size_t) {
                                                  if (!is_current(c)) {
                                                      return;
                                                  }
                                                  if (ec2) {
                                                      on_read_error(c, ec2);
                                                      return;
                                                  }
                                                  handle_frame(c, type, c->read_body.data(), c->read_body.size());
                                                  if (is_current(c)) {
                                                      start_read(c);
                                                  }
                                              });
                         });
    }

    void on_read_error(const conn_ptr& c, const asio::error_code& ec)
    {
        if (!is_current(c)) {
            return;
        }
        if (c == conn_) {
            if (c->host_side) {
                // Guest closed / vanished: back to listening, no error banner for a clean close.
                fail_conn(c, "connection closed by peer", false);
            } else {
                fail_conn(c, "connection closed by peer", true);
            }
            return;
        }
        // Pending host connection went away before sending AUTH: drop it silently.
        detach_conn(c, false, {});
        spdlog::debug("direct: pending connection closed: {}", ec.message());
    }

    // ---------------------------------------------------------- guest connect (io thread)
    void do_connect(std::string host, uint16_t port, std::string code)
    {
        if (stopped_.load(std::memory_order_acquire)) {
            return;
        }
        stop_session_io();
        host = trim_ascii(host);
        code = trim_ascii(code);
        auto fail_immediately = [this](const std::string& err) {
            {
                std::lock_guard<std::mutex> lk(mu_);
                mode_ = mode_t::guest;
                listen_port_ = 0;
                set_state_locked(state_t::failed);
                last_error_ = err;
            }
            spdlog::warn("direct: {}", err);
        };
        if (host.empty()) {
            fail_immediately("host is empty");
            return;
        }
        if (host.size() > 255) {
            fail_immediately("host name is too long");
            return;
        }
        if (port == 0) {
            fail_immediately("port must be 1..65535");
            return;
        }
        if (!is_valid_pairing_code(code)) {
            fail_immediately("pairing code must be 6 digits");
            return;
        }
        auto c = std::make_shared<conn>(ioc_);
        c->host_side = false;
        c->accepted_at = clock::now();
        c->last_rx = c->accepted_at;
        conn_ = c;
        {
            std::lock_guard<std::mutex> lk(mu_);
            mode_ = mode_t::guest;
            listen_port_ = 0;
            set_state_locked(state_t::connecting);
            last_error_.clear();
        }
        spdlog::info("direct: connecting to {}:{}", host, port);
        const std::string connect_host = relay::strip_ipv6_brackets(host);
        const std::string port_str = std::to_string(port);
        c->resolver.async_resolve(
            connect_host, port_str,
            [this, c, host, code](const asio::error_code& ec, tcp::resolver::results_type results) {
                if (c != conn_ || c->socket_closed || c->closing) {
                    return;
                }
                if (ec) {
                    fail_conn(c, "resolve failed for " + host + ": " + ec.message(), true);
                    return;
                }
                asio::async_connect(c->socket, results,
                                    [this, c, code](const asio::error_code& ec2, const tcp::endpoint&) {
                                        if (c != conn_ || c->socket_closed || c->closing) {
                                            return;
                                        }
                                        if (ec2) {
                                            fail_conn(c, "connect failed: " + ec2.message(), true);
                                            return;
                                        }
                                        asio::error_code opt_ec;
                                        c->socket.set_option(tcp::no_delay(true), opt_ec);
                                        c->socket.set_option(asio::socket_base::send_buffer_size(16384), opt_ec);
                                        c->socket.set_option(asio::socket_base::receive_buffer_size(16384), opt_ec);
                                        c->socket.set_option(asio::socket_base::keep_alive(true), opt_ec);
                                        {
                                            std::lock_guard<std::mutex> lk(mu_);
                                            if (state_ == state_t::connecting) {
                                                set_state_locked(state_t::authenticating);
                                            }
                                        }
                                        const auto now = clock::now();
                                        c->last_rx = now;
                                        c->last_tx = now;
                                        using namespace relay::frame;
                                        rpb::AuthRequest req;
                                        req.set_token(code);
                                        req.set_device(device_name_);
                                        req.set_proto_min(kProtoMin);
                                        req.set_proto_max(kProtoMax);
                                        req.set_caps(0);
                                        send_control(c, kTypeAuth, req);
                                        start_read(c);
                                    });
            });
    }

    // ---------------------------------------------------------- tick: auth window / heartbeat / idle timeout
    void tick()
    {
        if (stop_flag_.load(std::memory_order_acquire)) {
            return;
        }
        tick_timer_.expires_after(kTickInterval);
        tick_timer_.async_wait([this](const asio::error_code& ec) {
            if (!ec) {
                tick();
            }
        });
        const auto now = clock::now();

        // 1. Host pending connections: no AUTH within 10 s -> ERROR{AUTH_TIMEOUT} + close.
        if (!pending_.empty()) {
            std::vector<conn_ptr> expired;
            for (const auto& c : pending_) {
                if (now - c->accepted_at >= kAuthWindow) {
                    expired.push_back(c);
                }
            }
            for (const auto& c : expired) {
                if (is_pending(c)) {
                    reject_conn(c, rpb::Error::AUTH_TIMEOUT, "no AUTH within 10 s");
                }
            }
        }

        // 2. Guest handshake window: connect + AUTH + WELCOME within 10 s.
        if (conn_ && !conn_->connected && now - conn_->accepted_at >= kAuthWindow) {
            auto c = conn_;
            std::string msg = "connection timed out";
            {
                std::lock_guard<std::mutex> lk(mu_);
                if (state_ == state_t::authenticating) {
                    msg = "timed out waiting for WELCOME";
                }
            }
            fail_conn(c, msg, true);
        }

        // 3. Connected session: idle timeout 20 s, PING after heartbeat_ms (5 s) of not sending.
        if (conn_ && conn_->connected) {
            auto c = conn_;
            if (now - c->last_rx >= kIdleTimeout) {
                // Best-effort ERROR{TIMEOUT} (flushed with a 2 s cap), then report the timeout.
                reject_conn(c, rpb::Error::TIMEOUT, "heartbeat timeout: no traffic for 20 s");
            } else {
                const auto interval = std::chrono::milliseconds(std::max<uint32_t>(c->heartbeat_ms, 500));
                if (now - c->last_tx >= interval) {
                    send_ping(c, now);
                }
            }
        }

        // 4. Connections flushing ERROR: drop them when the flush deadline expires.
        if (!closing_.empty()) {
            for (auto it = closing_.begin(); it != closing_.end();) {
                if (it->first->socket_closed || now >= it->second) {
                    close_conn_socket(it->first);
                    it = closing_.erase(it);
                } else {
                    ++it;
                }
            }
        }
    }

    // ---------------------------------------------------------- host start / disconnect (io thread)
    void do_start_host(uint16_t port, const std::string& code)
    {
        if (stopped_.load(std::memory_order_acquire)) {
            return;
        }
        stop_session_io();
        auto fail_immediately = [this](const std::string& err) {
            {
                std::lock_guard<std::mutex> lk(mu_);
                mode_ = mode_t::host;
                set_state_locked(state_t::failed);
                listen_port_ = 0;
                last_error_ = err;
                ps_.clear_last_error();
            }
            spdlog::warn("direct: {}", err);
        };
        if (port == 0) {
            fail_immediately("port must be 1..65535");
            return;
        }
        if (!is_valid_pairing_code(code)) {
            fail_immediately("pairing code must be 6 digits");
            return;
        }
        auto acceptor = std::make_shared<tcp::acceptor>(ioc_);
        asio::error_code ec;
        const tcp::endpoint ep(asio::ip::address_v4::any(), port);
        acceptor->open(ep.protocol(), ec);
#if !defined(_WIN32)
        // On Windows SO_REUSEADDR lets a second socket steal a bound port, so only POSIX uses it
        // (to rebind quickly past TIME_WAIT).
        if (!ec) {
            acceptor->set_option(asio::socket_base::reuse_address(true), ec);
        }
#endif
        if (!ec) {
            acceptor->bind(ep, ec);
        }
        if (!ec) {
            acceptor->listen(asio::socket_base::max_listen_connections, ec);
        }
        if (ec) {
            const std::string err = "listen on port " + std::to_string(static_cast<unsigned>(port)) +
                                    " failed: " + ec.message();
            asio::error_code ig;
            acceptor->close(ig);
            fail_immediately(err);
            return;
        }
        acceptor_ = acceptor;
        listening_ = true;
        pairing_code_ = code;
        {
            std::lock_guard<std::mutex> lk(mu_);
            mode_ = mode_t::host;
            set_state_locked(state_t::listening);
            last_error_.clear();
            ps_.clear_last_error();
            listen_port_ = port;
            clear_session_locked();
        }
        spdlog::info("direct: host listening on 0.0.0.0:{} (pairing code hidden)", port);
        start_accept();
    }

    void do_disconnect()
    {
        if (stopped_.load(std::memory_order_acquire)) {
            return;
        }
        stop_session_io();
        spdlog::info("direct: disconnected");
    }

    // ---------------------------------------------------------- publish (thread-safe entries)
    void do_set_publish(bool enabled, std::string kind, std::string label)
    {
        const publish_cfg cfg =
            publish_state::normalize(enabled, std::move(kind), std::move(label), device_name_ + " audio");
        const conn_ptr active = conn_;
        publish_state::set_plan plan;
        publish_cfg req_cfg;
        {
            std::lock_guard<std::mutex> lk(mu_);
            const bool can_send = state_ == state_t::connected && active && active->connected &&
                                  active->granted_pub && !active->closing;
            plan = ps_.set_wanted(enabled, cfg, can_send);
            if (plan.send_request) req_cfg = ps_.sent();
        }
        if (plan.drop_media) {
            publish_active_.store(false, std::memory_order_release);
            media_q_.clear();
        }
        if (plan.unpublish_id != 0 && active) {
            send_unpublish(active, static_cast<uint16_t>(plan.unpublish_id));
        }
        if (plan.send_request) {
            send_publish_request_now(active, req_cfg);
        }
    }

    void push_published_frame(const uint8_t* v2, size_t len, uint8_t flags)
    {
        if (!publish_active_.load(std::memory_order_acquire)) {
            return;
        }
        if (!media_q_.push(v2, len, flags)) {
            return;
        }
        asio::post(ioc_, [this] { kick_writer(conn_); });
    }

    // ---------------------------------------------------------- snapshot
    snapshot_t snapshot() const
    {
        snapshot_t s;
        {
            std::lock_guard<std::mutex> lk(mu_);
            s.mode = mode_;
            s.state = state_;
            s.state_seq = state_seq_;
            s.last_error = last_error_;
            s.last_publish_error = ps_.last_error();
            s.listen_port = listen_port_;
            s.peer_device = peer_device_;
            s.peer_identity = peer_identity_;
            s.session_id = session_id_;
            s.rtt_ms = rtt_ms_;
            s.publish_requested = ps_.requested();
            s.publish_in_flight = ps_.in_flight();
            s.publishing = ps_.publishing();
            s.own_stream_id = ps_.own_stream_id();
            s.heartbeat_ms = heartbeat_ms_;
            s.streams = streams_;
        }
        s.rx_bytes = rx_bytes_.load(std::memory_order_relaxed);
        s.tx_bytes = tx_bytes_.load(std::memory_order_relaxed);
        s.rx_media_frames = rx_media_frames_.load(std::memory_order_relaxed);
        s.tx_media_frames = tx_media_frames_.load(std::memory_order_relaxed);
        s.tx_dropped = media_q_.dropped();
        s.tx_ignored = media_q_.ignored();
        return s;
    }

    // ---------------------------------------------------------- members
    std::string device_name_;
    asio::io_context ioc_;
    steady_timer tick_timer_;
    std::thread thread_;
    std::atomic<bool> stop_flag_{ false };
    std::atomic<bool> stopped_{ false };

    // io-thread-only session state
    bool listening_ = false;
    std::string pairing_code_; // host's current 6-digit code; never logged
    std::shared_ptr<tcp::acceptor> acceptor_;
    conn_ptr conn_;                     // active session conn (host: accepted guest; guest: the attempt)
    std::vector<conn_ptr> pending_;     // host: TCP connections waiting for their AUTH frame
    std::vector<std::pair<conn_ptr, clock::time_point>> closing_; // flushing ERROR, close by deadline

    // writer media queue (internally synchronized; ctrl queues are per-conn, io thread only)
    media_queue media_q_;

    // snapshot state: guarded by mu_
    mutable std::mutex mu_;
    mode_t mode_ = mode_t::off;
    state_t state_ = state_t::idle;
    uint64_t state_seq_ = 0; // bumped on every state transition
    std::string last_error_;
    publish_state ps_;
    uint16_t listen_port_ = 0;
    std::string peer_device_;
    std::string peer_identity_;
    uint64_t session_id_ = 0;
    int rtt_ms_ = -1;
    uint32_t heartbeat_ms_ = relay::frame::kDefaultHeartbeatMs;
    std::vector<stream_info> streams_;

    // capture-thread fast path
    std::atomic<bool> publish_active_{ false };

    // counters
    std::atomic<uint64_t> rx_bytes_{ 0 };
    std::atomic<uint64_t> tx_bytes_{ 0 };
    std::atomic<uint64_t> rx_media_frames_{ 0 };
    std::atomic<uint64_t> tx_media_frames_{ 0 };

    // callbacks
    std::mutex cb_mu_;
    media_cb on_media_;
};

// ================================================================ direct_peer facade
direct_peer::direct_peer(std::string device_name)
    : impl_(std::make_shared<impl>(std::move(device_name)))
{
}

direct_peer::~direct_peer()
{
    shutdown();
}

void direct_peer::shutdown()
{
    if (!impl_) {
        return;
    }
    // Keep impl_ alive (but stopped) so a racing capture-thread push_published_frame can never
    // dereference a reset pointer; the fast path sees publish_active_ == false after stop_thread.
    impl_->stop_thread();
}

void direct_peer::set_media_callback(media_cb cb)
{
    if (!impl_) {
        return;
    }
    std::lock_guard<std::mutex> lk(impl_->cb_mu_);
    impl_->on_media_ = std::move(cb);
}

void direct_peer::start_host(uint16_t port, const std::string& pairing_code)
{
    if (!impl_) {
        return;
    }
    impl* p = impl_.get();
    asio::post(p->ioc_, [p, port, pairing_code] { p->do_start_host(port, pairing_code); });
}

void direct_peer::connect(const std::string& host, uint16_t port, const std::string& pairing_code)
{
    if (!impl_) {
        return;
    }
    impl* p = impl_.get();
    asio::post(p->ioc_, [p, host, port, pairing_code] { p->do_connect(host, port, pairing_code); });
}

void direct_peer::disconnect()
{
    if (!impl_) {
        return;
    }
    impl* p = impl_.get();
    asio::post(p->ioc_, [p] { p->do_disconnect(); });
}

void direct_peer::set_publish(bool enabled, const std::string& source_kind, const std::string& label)
{
    if (!impl_) {
        return;
    }
    impl* p = impl_.get();
    asio::post(p->ioc_, [p, enabled, source_kind, label] { p->do_set_publish(enabled, source_kind, label); });
}

void direct_peer::push_published_frame(const uint8_t* v2_frame, size_t v2_frame_len, uint8_t flags)
{
    if (!impl_) {
        return;
    }
    impl_->push_published_frame(v2_frame, v2_frame_len, flags);
}

direct_peer::snapshot_t direct_peer::snapshot() const
{
    if (!impl_) {
        return {};
    }
    return impl_->snapshot();
}

std::string direct_peer::generate_pairing_code()
{
    std::random_device rd;
    std::uniform_int_distribution<uint32_t> dist(0, 999999);
    const uint32_t v = dist(rd);
    char buf[8];
    std::snprintf(buf, sizeof(buf), "%06u", static_cast<unsigned>(v));
    return std::string(buf);
}

bool direct_peer::is_valid_pairing_code(const std::string& code)
{
    if (code.size() != 6) {
        return false;
    }
    for (const unsigned char c : code) {
        if (c < '0' || c > '9') {
            return false;
        }
    }
    return true;
}

} // namespace direct
