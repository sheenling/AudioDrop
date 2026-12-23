// Direct LAN (ADP/1) loopback test: real sockets on 127.0.0.1 drive two direct_peer instances
// (host + guest) through the full handshake, bidirectional publish / MEDIA / UNPUBLISH,
// heartbeat RTT, busy rejection and reconnect, plus a raw-socket peer for protocol-policy
// checks (wrong pairing code, bad AUTH, malformed/unknown MEDIA, invalid UTF-8, framing).
// Built as the optional direct_loopback_test target (not installed); no external network.

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#else
#include <arpa/inet.h>
#include <cerrno>
#include <fcntl.h>
#include <netinet/in.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

#include "direct_peer.hpp"
#include "opus_codec.hpp"
#include "pcm_v2.hpp"
#include "relay.pb.h"
#include "relay_client.hpp"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <vector>

static int g_failures = 0;
static int g_checks = 0;

#define CHECK(cond)                                                                 \
    do {                                                                            \
        ++g_checks;                                                                 \
        if (!(cond)) {                                                              \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);    \
            ++g_failures;                                                           \
        }                                                                           \
    } while (0)

using namespace direct;
using namespace relay;
namespace rpb = audiodrop::relay::v1;

#ifdef _WIN32
using sock_t = SOCKET;
static void close_sock(sock_t s) { closesocket(s); }
static bool set_nonblocking(sock_t s)
{
    u_long mode = 1;
    return ioctlsocket(s, FIONBIO, &mode) == 0;
}
static bool sock_valid(sock_t s) { return s != INVALID_SOCKET; }
static constexpr sock_t kInvalidSock = INVALID_SOCKET;
#else
using sock_t = int;
static void close_sock(sock_t s) { close(s); }
static bool set_nonblocking(sock_t s)
{
    int flags = fcntl(s, F_GETFL, 0);
    return flags >= 0 && fcntl(s, F_SETFL, flags | O_NONBLOCK) == 0;
}
static bool sock_valid(sock_t s) { return s >= 0; }
static constexpr sock_t kInvalidSock = -1;
#endif

template <typename F>
static bool wait_until(F cond, int timeout_ms)
{
    const auto end = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (std::chrono::steady_clock::now() < end) {
        if (cond()) return true;
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    return cond();
}

static bool fd_ready(sock_t fd, bool want_read, int timeout_ms)
{
    fd_set rfds;
    fd_set wfds;
    FD_ZERO(&rfds);
    FD_ZERO(&wfds);
    if (want_read) {
        FD_SET(fd, &rfds);
    } else {
        FD_SET(fd, &wfds);
    }
    timeval tv{ timeout_ms / 1000, (timeout_ms % 1000) * 1000 };
    const int r = select(static_cast<int>(fd) + 1, want_read ? &rfds : nullptr, want_read ? nullptr : &wfds, nullptr, &tv);
    return r > 0;
}

// ---------------------------------------------------------------- raw protocol peer (blocking-with-timeout TCP)
struct raw_sock {
    enum class rd_result { ok, timeout, closed };
    sock_t fd = kInvalidSock;

    ~raw_sock() { close_now(); }

    void close_now()
    {
        if (sock_valid(fd)) {
            close_sock(fd);
            fd = kInvalidSock;
        }
    }

    bool connect_to(uint16_t port)
    {
        close_now();
        fd = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        if (!sock_valid(fd)) return false;
        if (!set_nonblocking(fd)) {
            close_now();
            return false;
        }
        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        addr.sin_port = htons(port);
        const int r = ::connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr));
        if (r != 0) {
#ifdef _WIN32
            const bool in_progress = WSAGetLastError() == WSAEWOULDBLOCK;
#else
            const bool in_progress = errno == EINPROGRESS;
#endif
            if (!in_progress) {
                close_now();
                return false;
            }
            if (!fd_ready(fd, false, 3000)) {
                close_now();
                return false;
            }
            int soerr = 0;
            socklen_t sl = sizeof(soerr);
            if (getsockopt(fd, SOL_SOCKET, SO_ERROR, reinterpret_cast<char*>(&soerr), &sl) != 0 || soerr != 0) {
                close_now();
                return false;
            }
        }
        return true;
    }

    bool send_all(const uint8_t* data, size_t n, int timeout_ms = 3000)
    {
        if (!sock_valid(fd)) return false;
        size_t sent = 0;
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
        while (sent < n) {
            const int r = ::send(fd, reinterpret_cast<const char*>(data) + sent, static_cast<int>(n - sent), 0);
            if (r > 0) {
                sent += static_cast<size_t>(r);
                continue;
            }
#ifdef _WIN32
            const int e = WSAGetLastError();
            const bool would = e == WSAEWOULDBLOCK;
#else
            const int e = errno;
            const bool would = e == EAGAIN || e == EWOULDBLOCK || e == EINTR;
#endif
            if (!would) return false;
            if (std::chrono::steady_clock::now() >= deadline) return false;
            fd_ready(fd, false, 50);
        }
        return true;
    }

    bool send_raw_frame(uint8_t type, const std::vector<uint8_t>& body)
    {
        std::vector<uint8_t> wire;
        if (!frame::encode_frame(type, body.data(), body.size(), wire)) return false;
        return send_all(wire.data(), wire.size());
    }

    template <typename Msg>
    bool send_msg(uint8_t type, const Msg& msg)
    {
        std::string body;
        if (!msg.SerializeToString(&body)) return false;
        return send_raw_frame(type, std::vector<uint8_t>(body.begin(), body.end()));
    }

    rd_result read_exact(uint8_t* out, size_t n, int timeout_ms)
    {
        size_t got = 0;
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
        while (got < n) {
            const auto left = std::chrono::duration_cast<std::chrono::milliseconds>(deadline -
                                                                                   std::chrono::steady_clock::now())
                                  .count();
            if (left <= 0) return rd_result::timeout;
            if (!fd_ready(fd, true, static_cast<int>(std::min<long long>(left, 50)))) continue;
            const int r = ::recv(fd, reinterpret_cast<char*>(out) + got, static_cast<int>(n - got), 0);
            if (r > 0) {
                got += static_cast<size_t>(r);
                continue;
            }
            if (r == 0) return rd_result::closed;
#ifdef _WIN32
            const int e = WSAGetLastError();
            if (e == WSAEWOULDBLOCK) continue;
#else
            const int e = errno;
            if (e == EAGAIN || e == EWOULDBLOCK || e == EINTR) continue;
#endif
            return rd_result::closed;
        }
        return rd_result::ok;
    }

    rd_result read_frame(uint8_t& type, std::vector<uint8_t>& body, int timeout_ms)
    {
        uint8_t hdr[5];
        const rd_result r = read_exact(hdr, sizeof(hdr), timeout_ms);
        if (r != rd_result::ok) return r;
        const uint32_t len = frame::read_u32le(hdr);
        if (len < 1 || len > frame::kMaxFrameLen) return rd_result::closed;
        type = hdr[4];
        body.resize(len - 1);
        if (!body.empty()) {
            const rd_result r2 = read_exact(body.data(), body.size(), timeout_ms);
            if (r2 != rd_result::ok) return r2;
        }
        return rd_result::ok;
    }

    // Reads frames until `want` arrives. Host PINGs are answered with PONG automatically; an
    // unexpected ERROR is returned via err_code/err_msg and makes the call return false.
    bool wait_for(uint8_t want, std::vector<uint8_t>& out, int timeout_ms, int* err_code = nullptr,
                  std::string* err_msg = nullptr)
    {
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
        for (;;) {
            const auto left =
                std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
            if (left <= 0) return false;
            uint8_t type = 0;
            std::vector<uint8_t> body;
            const rd_result r = read_frame(type, body, static_cast<int>(left));
            if (r != rd_result::ok) return false;
            if (type == frame::kTypePing && want != frame::kTypePing) {
                rpb::Ping ping;
                if (!ping.ParseFromArray(body.data(), static_cast<int>(body.size()))) return false;
                rpb::Pong pong;
                pong.set_nonce(ping.nonce());
                // May fail if the host already sent ERROR and closed; the ERROR is still readable.
                (void)send_msg(frame::kTypePong, pong);
                continue;
            }
            if (type == want) {
                out = std::move(body);
                return true;
            }
            if (type == frame::kTypeError) {
                rpb::Error err;
                if (err.ParseFromArray(body.data(), static_cast<int>(body.size()))) {
                    if (err_code) *err_code = static_cast<int>(err.code());
                    if (err_msg) *err_msg = err.message();
                }
                out = std::move(body);
                return false;
            }
            return false;
        }
    }

    // Reads one ERROR frame and checks its code; returns the message.
    bool read_error(int& code, std::string& msg, int timeout_ms)
    {
        std::vector<uint8_t> body;
        if (!wait_for(frame::kTypeError, body, timeout_ms)) return false;
        rpb::Error err;
        if (!err.ParseFromArray(body.data(), static_cast<int>(body.size()))) return false;
        code = static_cast<int>(err.code());
        msg = err.message();
        return true;
    }

    // After an ERROR the sender must close the connection.
    bool wait_closed(int timeout_ms)
    {
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
        uint8_t buf[64];
        for (;;) {
            const auto left =
                std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
            if (left <= 0) return false;
            const rd_result r = read_exact(buf, 1, static_cast<int>(left));
            if (r == rd_result::closed) return true;
            if (r == rd_result::timeout) return false;
            // Extra bytes are unexpected after an ERROR.
            return false;
        }
    }
};

// ---------------------------------------------------------------- helpers
static uint16_t pick_free_port()
{
    sock_t s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (!sock_valid(s)) return 0;
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_ANY);
    addr.sin_port = 0;
    uint16_t port = 0;
    if (bind(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0) {
        socklen_t alen = sizeof(addr);
        if (getsockname(s, reinterpret_cast<sockaddr*>(&addr), &alen) == 0) {
            port = ntohs(addr.sin_port);
        }
    }
    close_sock(s);
    return port;
}

// Picks a free port and starts hosting; retries with another port if the bind raced with something.
static bool start_host_ready(direct_peer& host, uint16_t& port, const std::string& code)
{
    for (int attempt = 0; attempt < 8; ++attempt) {
        port = pick_free_port();
        if (port == 0) continue;
        const uint64_t seq = host.snapshot().state_seq;
        host.start_host(port, code);
        wait_until(
            [&] {
                const auto s = host.snapshot();
                return s.state == direct_peer::state_t::listening ||
                       (s.state == direct_peer::state_t::failed && s.state_seq != seq);
            },
            3000);
        if (host.snapshot().state == direct_peer::state_t::listening) return true;
    }
    return false;
}

struct media_log {
    struct item {
        uint16_t sid = 0;
        std::vector<uint8_t> v2;
    };
    mutable std::mutex mu;
    std::vector<item> items;

    void push(uint16_t sid, const uint8_t* v2, size_t len)
    {
        std::lock_guard<std::mutex> lk(mu);
        items.push_back(item{ sid, std::vector<uint8_t>(v2, v2 + len) });
    }
    size_t count()
    {
        std::lock_guard<std::mutex> lk(mu);
        return items.size();
    }
    std::vector<item> copy()
    {
        std::lock_guard<std::mutex> lk(mu);
        return items;
    }
};

// 10 ms stereo 48 kHz Opus frames in the 14-byte v2 header format used on the wire.
struct opus_gen {
    opus_encoder enc;
    uint32_t seq = 0;
    uint32_t ts = 0;
    bool ok = false;

    bool init() { ok = enc.create(48000, 2, 160000); return ok; }

    std::vector<uint8_t> next_frame()
    {
        int16_t pcm[480 * 2];
        for (int i = 0; i < 480; ++i) {
            const double t = static_cast<double>(seq * 480 + i) / 48000.0;
            const int16_t v = static_cast<int16_t>(8000.0 * std::sin(2.0 * 3.14159265358979 * 440.0 * t));
            pcm[2 * i] = v;
            pcm[2 * i + 1] = v;
        }
        uint8_t payload[4000];
        const int n = enc.encode(pcm, 480, payload, static_cast<int>(sizeof(payload)));
        if (n <= 0) return {};
        const uint8_t flags = static_cast<uint8_t>(pcm_v2::kFlagOpus | (seq == 0 ? pcm_v2::kFlagReset : 0));
        std::vector<uint8_t> v2(pcm_v2::kHeaderSize + static_cast<size_t>(n));
        pcm_v2::write_header(v2.data(), seq, ts, flags, static_cast<uint16_t>(n));
        std::memcpy(v2.data() + pcm_v2::kHeaderSize, payload, static_cast<size_t>(n));
        ++seq;
        ts += 480;
        return v2;
    }
};

static std::vector<uint8_t> make_small_v2_frame(uint32_t seq = 1)
{
    std::vector<uint8_t> v2(pcm_v2::kHeaderSize + 3);
    pcm_v2::write_header(v2.data(), seq, 480, pcm_v2::kFlagOpus, 3);
    v2[pcm_v2::kHeaderSize + 0] = 0xDE;
    v2[pcm_v2::kHeaderSize + 1] = 0xAD;
    v2[pcm_v2::kHeaderSize + 2] = 0xBE;
    return v2;
}

static rpb::AuthRequest make_auth(const std::string& code, const std::string& device)
{
    rpb::AuthRequest req;
    req.set_token(code);
    req.set_device(device);
    req.set_proto_min(1);
    req.set_proto_max(1);
    req.set_caps(0);
    return req;
}

static rpb::PublishRequest make_publish(const std::string& label, const std::string& kind)
{
    rpb::PublishRequest req;
    req.set_codec(rpb::CODEC_OPUS);
    req.set_sample_rate(48000);
    req.set_channels(2);
    req.set_frame_ms(10);
    req.set_bitrate_bps(160000);
    req.set_label(label);
    req.set_source_kind(kind);
    return req;
}

// Connects a raw peer and completes AUTH/WELCOME. Returns the WELCOME.
static bool raw_handshake(raw_sock& s, uint16_t port, const std::string& code, const std::string& device,
                          rpb::Welcome& welcome)
{
    if (!s.connect_to(port)) return false;
    if (!s.send_msg(frame::kTypeAuth, make_auth(code, device))) return false;
    std::vector<uint8_t> body;
    if (!s.wait_for(frame::kTypeWelcome, body, 4000)) return false;
    if (!welcome.ParseFromArray(body.data(), static_cast<int>(body.size()))) return false;
    return true;
}

int main()
{
#ifdef _WIN32
    WSADATA wsa{};
    if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) {
        std::fprintf(stderr, "WSAStartup failed\n");
        return 1;
    }
#endif
    using dp = direct_peer;
    using st_t = direct_peer::state_t;
    using md_t = direct_peer::mode_t;

    // ---------------------------------------------------------- pairing code helpers
    {
        std::set<std::string> distinct;
        for (int i = 0; i < 64; ++i) {
            const std::string c = dp::generate_pairing_code();
            CHECK(c.size() == 6);
            CHECK(dp::is_valid_pairing_code(c));
            for (char ch : c) {
                CHECK(ch >= '0' && ch <= '9');
            }
            distinct.insert(c);
        }
        CHECK(distinct.size() >= 2); // 64 draws of 1e6 values: virtually never all equal
        CHECK(dp::is_valid_pairing_code("000000"));
        CHECK(dp::is_valid_pairing_code("999999"));
        CHECK(!dp::is_valid_pairing_code(""));
        CHECK(!dp::is_valid_pairing_code("12345"));
        CHECK(!dp::is_valid_pairing_code("1234567"));
        CHECK(!dp::is_valid_pairing_code("12345a"));
        CHECK(!dp::is_valid_pairing_code("12 456"));
        CHECK(!dp::is_valid_pairing_code(" 12345"));
    }

    // ---------------------------------------------------------- host + guest loopback
    const std::string code = "042317";
    uint16_t port = 0;
    dp host("host test");
    media_log host_rx;
    host.set_media_callback([&](uint16_t sid, const uint8_t* v2, size_t len) { host_rx.push(sid, v2, len); });
    CHECK(start_host_ready(host, port, code));
    {
        const auto hs = host.snapshot();
        CHECK(hs.mode == md_t::host);
        CHECK(hs.state == st_t::listening);
        CHECK(hs.listen_port == port);
        CHECK(hs.last_error.empty());
        CHECK(hs.streams.empty());
    }

    // ---- 1. wrong pairing code -> guest failed with AUTH_FAILED, host back to listening
    {
        dp guest("guest wrong");
        guest.connect("127.0.0.1", port, "999999");
        CHECK(wait_until([&] { return guest.snapshot().state == st_t::failed; }, 4000));
        const auto gs = guest.snapshot();
        CHECK(gs.mode == md_t::guest);
        CHECK(gs.last_error.find("AUTH_FAILED") != std::string::npos);
        CHECK(gs.last_error.find("pairing code mismatch") != std::string::npos);
        CHECK(!gs.publishing && gs.streams.empty() && gs.session_id == 0);
        CHECK(wait_until([&] { return host.snapshot().state == st_t::listening; }, 3000));
        const auto hs = host.snapshot();
        CHECK(hs.state == st_t::listening);
        CHECK(hs.mode == md_t::host);
        CHECK(hs.last_error.find("AUTH_FAILED") != std::string::npos);
        guest.shutdown();
    }

    // ---- malformed local pairing code is rejected before any socket is opened
    {
        dp guest("guest badcode");
        guest.connect("127.0.0.1", port, "12345");
        CHECK(wait_until([&] { return guest.snapshot().state == st_t::failed; }, 2000));
        const auto gs = guest.snapshot();
        CHECK(gs.mode == md_t::guest);
        CHECK(gs.last_error.find("6 digits") != std::string::npos);
        CHECK(host.snapshot().state == st_t::listening);
        guest.shutdown();
    }

    // ---- 2. right code -> both connected; second guest rejected with LIMIT_EXCEEDED
    dp guest("guest one");
    media_log guest_rx;
    guest.set_media_callback([&](uint16_t sid, const uint8_t* v2, size_t len) { guest_rx.push(sid, v2, len); });
    guest.connect("127.0.0.1", port, code);
    CHECK(wait_until([&] { return guest.snapshot().state == st_t::connected; }, 4000));
    CHECK(wait_until([&] { return host.snapshot().state == st_t::connected; }, 4000));
    {
        const auto hs = host.snapshot();
        const auto gs = guest.snapshot();
        CHECK(hs.mode == md_t::host && hs.state == st_t::connected);
        CHECK(hs.peer_device == "guest one");
        CHECK(hs.peer_identity == "guest one");
        CHECK(hs.session_id != 0);
        CHECK(hs.heartbeat_ms == 5000);
        CHECK(gs.mode == md_t::guest && gs.state == st_t::connected);
        CHECK(gs.peer_device == "host");
        CHECK(gs.peer_identity == "host");
        CHECK(gs.session_id == hs.session_id);
        CHECK(gs.heartbeat_ms == 5000);
        CHECK(gs.listen_port == 0);
        CHECK(hs.streams.empty() && gs.streams.empty());
        CHECK(hs.last_error.empty() && gs.last_error.empty());
    }
    {
        dp second("guest two");
        second.connect("127.0.0.1", port, code);
        CHECK(wait_until([&] { return second.snapshot().state == st_t::failed; }, 4000));
        const auto ss = second.snapshot();
        CHECK(ss.mode == md_t::guest);
        CHECK(ss.last_error.find("LIMIT_EXCEEDED") != std::string::npos);
        CHECK(ss.last_error.find("host already has a guest") != std::string::npos);
        CHECK(ss.session_id == 0);
        // The active session is untouched.
        std::this_thread::sleep_for(std::chrono::milliseconds(150));
        CHECK(host.snapshot().state == st_t::connected);
        CHECK(host.snapshot().peer_device == "guest one");
        CHECK(host.snapshot().last_error.empty());
        CHECK(guest.snapshot().state == st_t::connected);
        CHECK(guest.snapshot().peer_device == "host");
        second.shutdown();
    }

    // ---- 3. guest publishes -> host receives MEDIA with the granted stream id
    opus_gen g_opus;
    CHECK(g_opus.init());
    guest.set_publish(true, "mic", "Guest mic");
    CHECK(wait_until([&] { return guest.snapshot().publishing; }, 3000));
    {
        const auto gs = guest.snapshot();
        CHECK(gs.own_stream_id == 1); // receiver-local counter starts at 1
        CHECK(gs.publish_requested && !gs.publish_in_flight);
        CHECK(gs.streams.empty()); // our own published stream is never in the received list
        CHECK(gs.last_publish_error.empty());
    }
    CHECK(wait_until([&] { return host.snapshot().streams.size() == 1; }, 3000));
    {
        const auto hs = host.snapshot();
        CHECK(hs.streams.size() == 1);
        const auto& si = hs.streams[0];
        CHECK(si.stream_id == 1);
        CHECK(si.identity == "guest one");
        CHECK(si.label == "Guest mic");
        CHECK(si.source_kind == "mic");
        CHECK(si.channels == 2);
        CHECK(si.frame_ms == 10);
        CHECK(si.bitrate_bps == 160000);
        CHECK(!hs.publishing && hs.own_stream_id == 0);
    }
    std::vector<std::vector<uint8_t>> g_sent;
    for (int i = 0; i < 3; ++i) {
        std::vector<uint8_t> v2 = g_opus.next_frame();
        CHECK(v2.size() > pcm_v2::kHeaderSize && v2.size() <= pcm_v2::kMaxDatagram);
        g_sent.push_back(v2);
        guest.push_published_frame(v2.data(), v2.size(), v2[3]);
    }
    {
        // A non-Opus (PCM) frame is ignored on the tap and never reaches the peer.
        std::vector<uint8_t> pcm(pcm_v2::kHeaderSize + 4, 0x11);
        pcm_v2::write_header(pcm.data(), 99, 0, pcm_v2::kFlagReset, 4);
        guest.push_published_frame(pcm.data(), pcm.size(), pcm[3]);
        guest.push_published_frame(nullptr, 0, 0);
        guest.push_published_frame(g_sent[0].data(), 5, g_sent[0][3]);
    }
    CHECK(wait_until([&] { return host_rx.count() >= 3; }, 3000));
    std::this_thread::sleep_for(std::chrono::milliseconds(80));
    {
        const auto items = host_rx.copy();
        CHECK(items.size() == 3);
        for (size_t i = 0; i < items.size() && i < 3; ++i) {
            CHECK(items[i].sid == 1);
            CHECK(items[i].v2 == g_sent[i]); // v2 frame bytes unchanged (header + Opus payload)
        }
    }
    CHECK(wait_until([&] { return guest.snapshot().tx_media_frames >= 3; }, 3000));
    CHECK(guest.snapshot().tx_ignored >= 3);
    CHECK(guest.snapshot().tx_dropped == 0);
    CHECK(guest.snapshot().tx_bytes > 0);
    CHECK(host.snapshot().rx_media_frames == 3);
    CHECK(host.snapshot().rx_bytes > 0);

    // ---- 4. host publishes while the guest is publishing -> bidirectional
    opus_gen h_opus;
    CHECK(h_opus.init());
    host.set_publish(true, "device", "Host audio");
    CHECK(wait_until([&] { return host.snapshot().publishing; }, 3000));
    {
        const auto hs = host.snapshot();
        CHECK(hs.own_stream_id == 1); // the guest's receiver-local counter also starts at 1
        CHECK(hs.publish_requested && !hs.publish_in_flight);
        CHECK(hs.streams.size() == 1); // guest's received stream only
        CHECK(hs.streams[0].stream_id == 1 && hs.streams[0].label == "Guest mic");
    }
    CHECK(wait_until([&] { return guest.snapshot().streams.size() == 1; }, 3000));
    {
        const auto gs = guest.snapshot();
        CHECK(gs.streams.size() == 1);
        const auto& si = gs.streams[0];
        CHECK(si.stream_id == 1);
        CHECK(si.identity == "host");
        CHECK(si.label == "Host audio");
        CHECK(si.source_kind == "device");
        CHECK(si.channels == 2);
        CHECK(si.frame_ms == 10);
        CHECK(si.bitrate_bps == 160000);
    }
    std::vector<std::vector<uint8_t>> h_sent;
    for (int i = 0; i < 2; ++i) {
        std::vector<uint8_t> v2 = h_opus.next_frame();
        h_sent.push_back(v2);
        host.push_published_frame(v2.data(), v2.size(), v2[3]);
    }
    CHECK(wait_until([&] { return guest_rx.count() >= 2; }, 3000));
    {
        const auto items = guest_rx.copy();
        CHECK(items.size() == 2);
        for (size_t i = 0; i < items.size() && i < 2; ++i) {
            CHECK(items[i].sid == 1);
            CHECK(items[i].v2 == h_sent[i]);
        }
    }
    CHECK(guest.snapshot().rx_media_frames == 2);
    CHECK(host.snapshot().tx_media_frames >= 2);
    // The guest can still publish after the host started: both directions alive at once.
    {
        std::vector<uint8_t> v2 = g_opus.next_frame();
        guest.push_published_frame(v2.data(), v2.size(), v2[3]);
        CHECK(wait_until([&] { return host_rx.count() >= 4; }, 3000));
        const auto items = host_rx.copy();
        CHECK(items.size() == 4 && items[3].sid == 1 && items[3].v2 == v2);
    }

    // ---- 5. descriptor change while publishing -> UNPUBLISH old + PUBLISH_REQ new
    guest.set_publish(true, "device", "Guest audio");
    CHECK(wait_until([&] {
        const auto s = guest.snapshot();
        return s.publishing && s.own_stream_id == 2;
    }, 3000));
    CHECK(wait_until([&] {
        const auto h = host.snapshot();
        return h.streams.size() == 1 && h.streams[0].stream_id == 2 && h.streams[0].label == "Guest audio" &&
               h.streams[0].source_kind == "device" && h.streams[0].identity == "guest one";
    }, 3000));
    {
        std::vector<uint8_t> v2 = g_opus.next_frame();
        guest.push_published_frame(v2.data(), v2.size(), v2[3]);
        CHECK(wait_until([&] { return host_rx.count() >= 5; }, 3000));
        const auto items = host_rx.copy();
        CHECK(items.size() == 5 && items[4].sid == 2 && items[4].v2 == v2);
    }
    // Host's own publish is unaffected by the guest's republish.
    CHECK(host.snapshot().publishing && host.snapshot().own_stream_id == 1);
    CHECK(guest.snapshot().streams.size() == 1 && guest.snapshot().streams[0].label == "Host audio");

    // ---- 6. UNPUBLISH removes the stream and re-publish works
    guest.set_publish(false, "", "");
    CHECK(wait_until([&] {
        const auto s = guest.snapshot();
        return !s.publishing && !s.publish_requested && !s.publish_in_flight && s.own_stream_id == 0 &&
               s.last_publish_error.empty();
    }, 3000));
    CHECK(wait_until([&] { return host.snapshot().streams.empty(); }, 3000));
    CHECK(host.snapshot().publishing && host.snapshot().own_stream_id == 1);
    guest.set_publish(true, "mic", "Guest mic again");
    CHECK(wait_until([&] {
        const auto s = guest.snapshot();
        return s.publishing && s.own_stream_id == 3;
    }, 3000));
    CHECK(wait_until([&] {
        const auto h = host.snapshot();
        return h.streams.size() == 1 && h.streams[0].stream_id == 3 && h.streams[0].label == "Guest mic again" &&
               h.streams[0].source_kind == "mic";
    }, 3000));

    // ---- 7. PING/PONG RTT on both sides (immediate PING after connect)
    CHECK(wait_until([&] { return guest.snapshot().rtt_ms >= 0; }, 3000));
    CHECK(wait_until([&] { return host.snapshot().rtt_ms >= 0; }, 3000));
    CHECK(guest.snapshot().rtt_ms >= 0 && guest.snapshot().rtt_ms < 5000);
    CHECK(host.snapshot().rtt_ms >= 0 && host.snapshot().rtt_ms < 5000);
    CHECK(guest.snapshot().session_id == host.snapshot().session_id);

    // ---- 8. guest leaves -> host returns to listening; new guest joins and publishes again
    const uint64_t old_session = host.snapshot().session_id;
    guest.disconnect();
    CHECK(wait_until([&] {
        const auto s = guest.snapshot();
        return s.state == st_t::idle && s.mode == md_t::off;
    }, 3000));
    CHECK(wait_until([&] { return host.snapshot().state == st_t::listening; }, 3000));
    {
        const auto hs = host.snapshot();
        CHECK(hs.mode == md_t::host && hs.state == st_t::listening);
        CHECK(hs.listen_port == port);
        CHECK(hs.streams.empty());
        CHECK(!hs.publishing && !hs.publish_in_flight && hs.own_stream_id == 0);
        CHECK(hs.peer_device.empty() && hs.peer_identity.empty());
        CHECK(hs.session_id == 0 && hs.rtt_ms == -1);
        CHECK(hs.last_error.empty());
        CHECK(hs.publish_requested); // publish_requested survives a disconnect
        CHECK(guest.snapshot().publish_requested); // ... on both sides
    }
    {
        dp guest3("guest three");
        media_log guest3_rx;
        guest3.set_media_callback([&](uint16_t sid, const uint8_t* v2, size_t len) { guest3_rx.push(sid, v2, len); });
        guest3.connect("127.0.0.1", port, code);
        CHECK(wait_until([&] { return guest3.snapshot().state == st_t::connected; }, 4000));
        CHECK(wait_until([&] { return host.snapshot().state == st_t::connected; }, 4000));
        const auto hs = host.snapshot();
        CHECK(hs.session_id != 0 && hs.session_id != old_session);
        CHECK(hs.peer_device == "guest three");
        CHECK(guest3.snapshot().session_id == hs.session_id);
        // The host's requested publish is replayed on the new session (new receiver-local id 1).
        CHECK(wait_until([&] {
            const auto s = host.snapshot();
            return s.publishing && s.own_stream_id == 1;
        }, 3000));
        CHECK(wait_until([&] {
            const auto s = guest3.snapshot();
            return s.streams.size() == 1 && s.streams[0].stream_id == 1 && s.streams[0].label == "Host audio" &&
                   s.streams[0].identity == "host";
        }, 3000));
        // New guest publishes: the host's receiver-local counter restarted at 1.
        guest3.set_publish(true, "mic", "Third mic");
        CHECK(wait_until([&] {
            const auto s = guest3.snapshot();
            return s.publishing && s.own_stream_id == 1;
        }, 3000));
        CHECK(wait_until([&] {
            const auto h = host.snapshot();
            return h.streams.size() == 1 && h.streams[0].stream_id == 1 && h.streams[0].label == "Third mic" &&
                   h.streams[0].identity == "guest three";
        }, 3000));
        {
            opus_gen opus3;
            CHECK(opus3.init());
            std::vector<uint8_t> v2 = opus3.next_frame();
            const size_t before = host_rx.count();
            guest3.push_published_frame(v2.data(), v2.size(), v2[3]);
            CHECK(wait_until([&] { return host_rx.count() >= before + 1; }, 3000));
            const auto items = host_rx.copy();
            CHECK(items.size() >= before + 1);
            if (items.size() >= before + 1) {
                CHECK(items[before].sid == 1);
                CHECK(items[before].v2 == v2);
            }
        }
        // Host stops hosting: listener closes, guest fails.
        host.disconnect();
        CHECK(wait_until([&] {
            const auto s = host.snapshot();
            return s.state == st_t::idle && s.mode == md_t::off;
        }, 3000));
        CHECK(host.snapshot().listen_port == 0);
        CHECK(wait_until([&] { return guest3.snapshot().state == st_t::failed; }, 3000));
        CHECK(guest3.snapshot().last_error.find("connection closed") != std::string::npos);
        guest3.shutdown();
    }
    // Nothing is listening now: a new guest fails with a readable connect error.
    {
        dp g4("guest four");
        g4.connect("127.0.0.1", port, code);
        CHECK(wait_until([&] { return g4.snapshot().state == st_t::failed; }, 5000));
        CHECK(g4.snapshot().last_error.find("connect failed") != std::string::npos);
        g4.shutdown();
    }
    // Both objects are reusable after disconnect: restart the host with a fresh code, reconnect
    // the same guest; both sides kept publish_requested and re-request automatically (ids restart at 1).
    CHECK(start_host_ready(host, port, "135790"));
    CHECK(host.snapshot().state == st_t::listening);
    guest.connect("127.0.0.1", port, "135790");
    CHECK(wait_until([&] { return guest.snapshot().state == st_t::connected; }, 4000));
    CHECK(wait_until([&] { return host.snapshot().state == st_t::connected; }, 4000));
    CHECK(wait_until([&] {
        const auto s = guest.snapshot();
        return s.publishing && s.own_stream_id == 1;
    }, 3000));
    CHECK(wait_until([&] {
        const auto h = host.snapshot();
        return h.streams.size() == 1 && h.streams[0].stream_id == 1 && h.streams[0].label == "Guest mic again" &&
               h.streams[0].identity == "guest one";
    }, 3000));
    CHECK(wait_until([&] {
        const auto s = host.snapshot();
        return s.publishing && s.own_stream_id == 1;
    }, 3000));
    CHECK(wait_until([&] {
        const auto s = guest.snapshot();
        return s.streams.size() == 1 && s.streams[0].stream_id == 1 && s.streams[0].label == "Host audio" &&
               s.streams[0].identity == "host";
    }, 3000));
    guest.disconnect();
    CHECK(wait_until([&] {
        const auto s = guest.snapshot();
        return s.state == st_t::idle && s.mode == md_t::off;
    }, 3000));
    CHECK(wait_until([&] { return host.snapshot().state == st_t::listening; }, 3000));
    host.shutdown();
    guest.shutdown();

    // ---------------------------------------------------------- raw-socket protocol policy
    const std::string raw_code = "654321";
    uint16_t raw_port = 0;
    dp raw_host("raw host");
    media_log raw_host_rx;
    raw_host.set_media_callback([&](uint16_t sid, const uint8_t* v2, size_t len) { raw_host_rx.push(sid, v2, len); });
    CHECK(start_host_ready(raw_host, raw_port, raw_code));
    {
        // A second host on the same port fails to bind -> failed with a readable error.
        dp dup("host dup");
        dup.start_host(raw_port, raw_code);
        CHECK(wait_until([&] { return dup.snapshot().state == st_t::failed; }, 3000));
        CHECK(dup.snapshot().mode == md_t::host);
        CHECK(dup.snapshot().last_error.find("listen on port") != std::string::npos);
        CHECK(raw_host.snapshot().state == st_t::listening);
        dup.shutdown();
    }

    // ---- wrong pairing code: ERROR{AUTH_FAILED} then close; host back to listening
    {
        raw_sock s;
        CHECK(s.connect_to(raw_port));
        CHECK(s.send_msg(frame::kTypeAuth, make_auth("000000", "raw wrong")));
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 3000));
        CHECK(ec == rpb::Error::AUTH_FAILED);
        CHECK(em == "pairing code mismatch");
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
        CHECK(raw_host.snapshot().last_error.find("AUTH_FAILED") != std::string::npos);
    }

    // ---- first frame not AUTH -> ERROR{PROTOCOL_ERROR} + close
    {
        raw_sock s;
        CHECK(s.connect_to(raw_port));
        rpb::Ping ping;
        ping.set_nonce(7);
        CHECK(s.send_msg(frame::kTypePing, ping));
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 3000));
        CHECK(ec == rpb::Error::PROTOCOL_ERROR);
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
    }

    // ---- framing: len == 0 -> ERROR{BAD_REQUEST} + close
    {
        raw_sock s;
        CHECK(s.connect_to(raw_port));
        const uint8_t zero_len[5] = { 0, 0, 0, 0, 0x07 };
        CHECK(s.send_all(zero_len, sizeof(zero_len)));
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 3000));
        CHECK(ec == rpb::Error::BAD_REQUEST);
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
    }

    // ---- malformed AUTH protobuf -> ERROR{BAD_REQUEST} + close
    {
        raw_sock s;
        CHECK(s.connect_to(raw_port));
        const std::vector<uint8_t> garbage = { 0xFF, 0xFF, 0xFF, 0xFF };
        CHECK(s.send_raw_frame(frame::kTypeAuth, garbage));
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 3000));
        CHECK(ec == rpb::Error::BAD_REQUEST);
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
    }

    // ---- bad protocol range (<= 0 or min > max) -> BAD_REQUEST; range without 1 -> UNSUPPORTED
    {
        raw_sock s;
        CHECK(s.connect_to(raw_port));
        rpb::AuthRequest req = make_auth(raw_code, "raw range");
        req.set_proto_min(2);
        req.set_proto_max(1);
        CHECK(s.send_msg(frame::kTypeAuth, req));
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 3000));
        CHECK(ec == rpb::Error::BAD_REQUEST);
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
    }
    {
        raw_sock s;
        CHECK(s.connect_to(raw_port));
        rpb::AuthRequest req = make_auth(raw_code, "raw old");
        req.set_proto_min(2);
        req.set_proto_max(2);
        CHECK(s.send_msg(frame::kTypeAuth, req));
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 3000));
        CHECK(ec == rpb::Error::UNSUPPORTED);
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
    }
    {
        raw_sock s;
        CHECK(s.connect_to(raw_port));
        rpb::AuthRequest req = make_auth(raw_code, "raw zero");
        req.set_proto_min(0);
        req.set_proto_max(0);
        CHECK(s.send_msg(frame::kTypeAuth, req));
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 3000));
        CHECK(ec == rpb::Error::BAD_REQUEST);
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
    }

    // ---- valid raw guest: WELCOME contents, PING/PONG, publish policy, busy reject
    {
        raw_sock s;
        rpb::Welcome w;
        CHECK(raw_handshake(s, raw_port, raw_code, "raw guest", w));
        CHECK(w.session_id() != 0);
        CHECK(w.heartbeat_ms() == 5000);
        CHECK(w.max_frame_bytes() == 16384);
        CHECK(w.has_grants() && w.grants().pub() && w.grants().sub());
        CHECK(w.streams_size() == 0);
        CHECK(w.peers_size() == 0);
        CHECK(wait_until([&] {
            const auto h = raw_host.snapshot();
            return h.state == st_t::connected && h.session_id == w.session_id();
        }, 3000));
        CHECK(raw_host.snapshot().peer_device == "raw guest");
        CHECK(raw_host.snapshot().peer_identity == "raw guest");

        // PING -> PONG echoes the nonce (the host's own immediate PING is answered on the way).
        {
            rpb::Ping ping;
            ping.set_nonce(0xABCDEF0123456789ull);
            CHECK(s.send_msg(frame::kTypePing, ping));
            std::vector<uint8_t> body;
            CHECK(s.wait_for(frame::kTypePong, body, 3000));
            rpb::Pong pong;
            CHECK(pong.ParseFromArray(body.data(), static_cast<int>(body.size())));
            CHECK(pong.nonce() == 0xABCDEF0123456789ull);
        }

        // Invalid PUBLISH_REQ parameters: non-fatal PUBLISH_RESULT{ok=false}; connection stays up.
        {
            rpb::PublishRequest bad = make_publish("bad", "mic");
            bad.set_codec(rpb::CODEC_UNSPECIFIED);
            CHECK(s.send_msg(frame::kTypePublishReq, bad));
            std::vector<uint8_t> body;
            CHECK(s.wait_for(frame::kTypePublishResult, body, 3000));
            rpb::PublishResult r;
            CHECK(r.ParseFromArray(body.data(), static_cast<int>(body.size())));
            CHECK(!r.ok() && r.stream_id() == 0 && r.reason().find("codec") != std::string::npos);
        }
        {
            rpb::PublishRequest bad = make_publish("bad", "mic");
            bad.set_channels(3);
            CHECK(s.send_msg(frame::kTypePublishReq, bad));
            std::vector<uint8_t> body;
            CHECK(s.wait_for(frame::kTypePublishResult, body, 3000));
            rpb::PublishResult r;
            CHECK(r.ParseFromArray(body.data(), static_cast<int>(body.size())));
            CHECK(!r.ok() && r.stream_id() == 0 && r.reason() == "channels must be 1 or 2");
        }
        {
            rpb::PublishRequest bad = make_publish("bad", "mic");
            bad.set_sample_rate(44100);
            CHECK(s.send_msg(frame::kTypePublishReq, bad));
            std::vector<uint8_t> body;
            CHECK(s.wait_for(frame::kTypePublishResult, body, 3000));
            rpb::PublishResult r;
            CHECK(r.ParseFromArray(body.data(), static_cast<int>(body.size())));
            CHECK(!r.ok() && r.reason() == "sample_rate must be 48000");
        }
        {
            rpb::PublishRequest bad = make_publish("bad", "mic");
            bad.set_frame_ms(30);
            CHECK(s.send_msg(frame::kTypePublishReq, bad));
            std::vector<uint8_t> body;
            CHECK(s.wait_for(frame::kTypePublishResult, body, 3000));
            rpb::PublishResult r;
            CHECK(r.ParseFromArray(body.data(), static_cast<int>(body.size())));
            CHECK(!r.ok() && r.reason() == "frame_ms must be 10 or 20");
        }
        {
            rpb::PublishRequest bad = make_publish("bad", "mic");
            bad.set_bitrate_bps(5999);
            CHECK(s.send_msg(frame::kTypePublishReq, bad));
            std::vector<uint8_t> body;
            CHECK(s.wait_for(frame::kTypePublishResult, body, 3000));
            rpb::PublishResult r;
            CHECK(r.ParseFromArray(body.data(), static_cast<int>(body.size())));
            CHECK(!r.ok() && r.reason() == "bitrate_bps must be in [6000, 256000]");
        }
        CHECK(raw_host.snapshot().streams.empty());
        CHECK(raw_host.snapshot().state == st_t::connected);

        // Valid PUBLISH_REQ -> ok=true stream_id=1, 1-channel 20 ms is accepted too.
        {
            rpb::PublishRequest req = make_publish("Raw mic", "mic");
            req.set_channels(1);
            req.set_frame_ms(20);
            req.set_bitrate_bps(64000);
            CHECK(s.send_msg(frame::kTypePublishReq, req));
            std::vector<uint8_t> body;
            CHECK(s.wait_for(frame::kTypePublishResult, body, 3000));
            rpb::PublishResult r;
            CHECK(r.ParseFromArray(body.data(), static_cast<int>(body.size())));
            CHECK(r.ok() && r.stream_id() == 1);
        }
        CHECK(wait_until([&] { return raw_host.snapshot().streams.size() == 1; }, 3000));
        {
            const auto hs = raw_host.snapshot();
            CHECK(hs.streams.size() == 1);
            CHECK(hs.streams[0].stream_id == 1);
            CHECK(hs.streams[0].identity == "raw guest");
            CHECK(hs.streams[0].label == "Raw mic");
            CHECK(hs.streams[0].source_kind == "mic");
            CHECK(hs.streams[0].channels == 1);
            CHECK(hs.streams[0].frame_ms == 20);
            CHECK(hs.streams[0].bitrate_bps == 64000);
        }

        // ---- 5. a second publish while a stream is active -> ok=false "stream already active"
        {
            rpb::PublishRequest second = make_publish("Second", "mic");
            CHECK(s.send_msg(frame::kTypePublishReq, second));
            std::vector<uint8_t> body;
            CHECK(s.wait_for(frame::kTypePublishResult, body, 3000));
            rpb::PublishResult r;
            CHECK(r.ParseFromArray(body.data(), static_cast<int>(body.size())));
            CHECK(!r.ok() && r.stream_id() == 0 && r.reason() == "stream already active");
        }
        // Connection is still alive after the non-fatal rejection.
        {
            rpb::Ping ping;
            ping.set_nonce(0x55AAull);
            CHECK(s.send_msg(frame::kTypePing, ping));
            std::vector<uint8_t> body;
            CHECK(s.wait_for(frame::kTypePong, body, 3000));
            rpb::Pong pong;
            CHECK(pong.ParseFromArray(body.data(), static_cast<int>(body.size())));
            CHECK(pong.nonce() == 0x55AAull);
        }
        CHECK(raw_host.snapshot().state == st_t::connected);
        CHECK(raw_host.snapshot().streams.size() == 1);

        // Valid MEDIA for the granted id reaches the host callback unchanged.
        {
            std::vector<uint8_t> v2 = make_small_v2_frame(7);
            std::vector<uint8_t> mbody;
            CHECK(frame::encode_media_body(1, v2.data(), v2.size(), mbody));
            CHECK(s.send_raw_frame(frame::kTypeMedia, mbody));
            CHECK(wait_until([&] { return raw_host_rx.count() == 1; }, 3000));
            const auto items = raw_host_rx.copy();
            CHECK(items.size() == 1 && items[0].sid == 1 && items[0].v2 == v2);
        }

        // UNPUBLISH removes the stream (no reply) and a new PUBLISH_REQ gets the next id (2).
        {
            rpb::Unpublish up;
            up.set_stream_id(1);
            CHECK(s.send_msg(frame::kTypeUnpublish, up));
            CHECK(wait_until([&] { return raw_host.snapshot().streams.empty(); }, 3000));
            rpb::PublishRequest req = make_publish("Again", "device");
            CHECK(s.send_msg(frame::kTypePublishReq, req));
            std::vector<uint8_t> body;
            CHECK(s.wait_for(frame::kTypePublishResult, body, 3000));
            rpb::PublishResult r;
            CHECK(r.ParseFromArray(body.data(), static_cast<int>(body.size())));
            CHECK(r.ok() && r.stream_id() == 2);
            CHECK(wait_until([&] { return raw_host.snapshot().streams.size() == 1; }, 3000));
            CHECK(raw_host.snapshot().streams.size() == 1 && raw_host.snapshot().streams[0].stream_id == 2);
        }

        // ---- MEDIA for an unknown / foreign id -> ERROR{PROTOCOL_ERROR} + close
        {
            std::vector<uint8_t> v2 = make_small_v2_frame(8);
            std::vector<uint8_t> mbody;
            CHECK(frame::encode_media_body(77, v2.data(), v2.size(), mbody));
            CHECK(s.send_raw_frame(frame::kTypeMedia, mbody));
            int ec = -1;
            std::string em;
            CHECK(s.read_error(ec, em, 3000));
            CHECK(ec == rpb::Error::PROTOCOL_ERROR);
            CHECK(em.find("77") != std::string::npos);
            CHECK(s.wait_closed(2000));
        }
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
        CHECK(raw_host.snapshot().streams.empty());
        CHECK(raw_host_rx.count() == 1); // the unknown-id frame was never delivered
    }

    // ---- MEDIA with stream id 0 and PCM (non-Opus) MEDIA -> ERROR{PROTOCOL_ERROR} + close
    {
        raw_sock s;
        rpb::Welcome w;
        CHECK(raw_handshake(s, raw_port, raw_code, "raw zero media", w));
        rpb::PublishRequest req = make_publish("Zero", "mic");
        CHECK(s.send_msg(frame::kTypePublishReq, req));
        std::vector<uint8_t> body;
        CHECK(s.wait_for(frame::kTypePublishResult, body, 3000));
        rpb::PublishResult r;
        CHECK(r.ParseFromArray(body.data(), static_cast<int>(body.size())));
        CHECK(r.ok() && r.stream_id() == 1);
        // stream id 0 in the u16le prefix
        std::vector<uint8_t> v2 = make_small_v2_frame(1);
        std::vector<uint8_t> mbody(2 + v2.size());
        mbody[0] = 0;
        mbody[1] = 0;
        std::memcpy(mbody.data() + 2, v2.data(), v2.size());
        CHECK(s.send_raw_frame(frame::kTypeMedia, mbody));
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 3000));
        CHECK(ec == rpb::Error::PROTOCOL_ERROR);
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
    }
    {
        raw_sock s;
        rpb::Welcome w;
        CHECK(raw_handshake(s, raw_port, raw_code, "raw pcm media", w));
        rpb::PublishRequest req = make_publish("Pcm", "mic");
        CHECK(s.send_msg(frame::kTypePublishReq, req));
        std::vector<uint8_t> body;
        CHECK(s.wait_for(frame::kTypePublishResult, body, 3000));
        rpb::PublishResult r;
        CHECK(r.ParseFromArray(body.data(), static_cast<int>(body.size())));
        CHECK(r.ok() && r.stream_id() == 1);
        // v2 header without the Opus flag (PCM frame)
        std::vector<uint8_t> v2(pcm_v2::kHeaderSize + 4, 0x22);
        pcm_v2::write_header(v2.data(), 3, 960, pcm_v2::kFlagReset, 4);
        std::vector<uint8_t> mbody(2 + v2.size());
        mbody[0] = 1;
        mbody[1] = 0;
        std::memcpy(mbody.data() + 2, v2.data(), v2.size());
        CHECK(s.send_raw_frame(frame::kTypeMedia, mbody));
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 3000));
        CHECK(ec == rpb::Error::PROTOCOL_ERROR);
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
    }

    // ---- invalid UTF-8 in a protobuf string field -> ERROR{BAD_REQUEST} + close
    {
        raw_sock s;
        rpb::Welcome w;
        CHECK(raw_handshake(s, raw_port, raw_code, "raw utf8", w));
        rpb::PublishRequest req = make_publish("ok", "mic");
        std::string raw;
        CHECK(req.SerializeToString(&raw));
        raw.push_back(0x32); // field 6 (label), wire type 2
        raw.push_back(0x02);
        raw.push_back(static_cast<char>(0xFF));
        raw.push_back(static_cast<char>(0xFE));
        std::vector<uint8_t> bytes(raw.begin(), raw.end());
        CHECK(s.send_raw_frame(frame::kTypePublishReq, bytes));
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 3000));
        CHECK(ec == rpb::Error::BAD_REQUEST);
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
        CHECK(raw_host.snapshot().streams.empty());
    }

    // ---- duplicate AUTH after WELCOME -> ERROR{PROTOCOL_ERROR} + close
    {
        raw_sock s;
        rpb::Welcome w;
        CHECK(raw_handshake(s, raw_port, raw_code, "raw dup auth", w));
        CHECK(s.send_msg(frame::kTypeAuth, make_auth(raw_code, "raw dup auth")));
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 3000));
        CHECK(ec == rpb::Error::PROTOCOL_ERROR);
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
    }

    // ---- after all that abuse the host still accepts a clean guest
    {
        dp g5("guest five");
        g5.connect("127.0.0.1", raw_port, raw_code);
        CHECK(wait_until([&] { return g5.snapshot().state == st_t::connected; }, 4000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::connected; }, 4000));
        CHECK(raw_host.snapshot().peer_device == "guest five");
        CHECK(wait_until([&] { return g5.snapshot().rtt_ms >= 0 && raw_host.snapshot().rtt_ms >= 0; }, 3000));
        g5.disconnect();
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
        g5.shutdown();
    }
    // ---- no AUTH within the 10 s auth window -> ERROR{AUTH_TIMEOUT} + close; host listens again
    {
        raw_sock s;
        CHECK(s.connect_to(raw_port));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::authenticating; }, 2000));
        const auto t0 = std::chrono::steady_clock::now();
        int ec = -1;
        std::string em;
        CHECK(s.read_error(ec, em, 12000));
        const auto elapsed =
            std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
        CHECK(ec == rpb::Error::AUTH_TIMEOUT);
        CHECK(elapsed >= 9000);
        CHECK(s.wait_closed(2000));
        CHECK(wait_until([&] { return raw_host.snapshot().state == st_t::listening; }, 3000));
        CHECK(raw_host.snapshot().last_error.find("AUTH_TIMEOUT") != std::string::npos);
    }
    // ---------------------------------------------------------- publisher races with a delayed PUBLISH_RESULT
    {
        auto expect_silence = [](raw_sock& sock, int ms) {
            const auto end = std::chrono::steady_clock::now() + std::chrono::milliseconds(ms);
            while (std::chrono::steady_clock::now() < end) {
                const auto left = std::chrono::duration_cast<std::chrono::milliseconds>(
                                      end - std::chrono::steady_clock::now())
                                      .count();
                uint8_t t = 0;
                std::vector<uint8_t> b;
                const auto r = sock.read_frame(t, b, static_cast<int>(std::max<long long>(1, left)));
                if (r == raw_sock::rd_result::timeout) return true;
                if (r != raw_sock::rd_result::ok) return false;
                if (t == frame::kTypePing) {
                    rpb::Ping ping;
                    if (ping.ParseFromArray(b.data(), static_cast<int>(b.size()))) {
                        rpb::Pong pong;
                        pong.set_nonce(ping.nonce());
                        sock.send_msg(frame::kTypePong, pong);
                    }
                    continue;
                }
                return false;
            }
            return true;
        };

        const std::string pcode = "246810";
        uint16_t pport = 0;
        dp pub_host("publish race host");
        CHECK(start_host_ready(pub_host, pport, pcode));
        raw_sock s;
        rpb::Welcome w;
        CHECK(raw_handshake(s, pport, pcode, "race guest", w));
        CHECK(wait_until([&] { return pub_host.snapshot().state == st_t::connected; }, 3000));

        // 1. Publish ON -> PUBLISH_REQ; hold the reply. OFF then ON before the reply arrives
        //    must not send a second PUBLISH_REQ.
        pub_host.set_publish(true, "device", "race one");
        std::vector<uint8_t> body;
        CHECK(s.wait_for(frame::kTypePublishReq, body, 3000));
        rpb::PublishRequest pr;
        CHECK(pr.ParseFromArray(body.data(), static_cast<int>(body.size())) && pr.label() == "race one");
        CHECK(wait_until([&] { return pub_host.snapshot().publish_in_flight; }, 2000));
        pub_host.set_publish(false, "device", "race one");
        pub_host.set_publish(true, "device", "race one");
        CHECK(expect_silence(s, 250));
        rpb::PublishResult ok70;
        ok70.set_ok(true);
        ok70.set_stream_id(70);
        CHECK(s.send_msg(frame::kTypePublishResult, ok70));
        CHECK(wait_until([&] { return pub_host.snapshot().publishing; }, 2000));
        CHECK(pub_host.snapshot().own_stream_id == 70 && !pub_host.snapshot().publish_in_flight);

        // 2. Source change while live: UNPUBLISH old + PUBLISH_REQ new. Turning OFF while that
        //    request is in flight releases the grant that arrives later (UNPUBLISH) instead of
        //    starting a publisher the user no longer wants.
        pub_host.set_publish(true, "mic", "race two");
        CHECK(s.wait_for(frame::kTypeUnpublish, body, 3000));
        rpb::Unpublish un;
        CHECK(un.ParseFromArray(body.data(), static_cast<int>(body.size())) && un.stream_id() == 70);
        CHECK(s.wait_for(frame::kTypePublishReq, body, 3000));
        CHECK(pr.ParseFromArray(body.data(), static_cast<int>(body.size())) && pr.label() == "race two" &&
              pr.source_kind() == "mic");
        pub_host.set_publish(false, "mic", "race two");
        CHECK(wait_until([&] { return !pub_host.snapshot().publish_requested; }, 2000));
        rpb::PublishResult ok71;
        ok71.set_ok(true);
        ok71.set_stream_id(71);
        CHECK(s.send_msg(frame::kTypePublishResult, ok71));
        CHECK(s.wait_for(frame::kTypeUnpublish, body, 3000));
        CHECK(un.ParseFromArray(body.data(), static_cast<int>(body.size())) && un.stream_id() == 71);
        CHECK(expect_silence(s, 250));
        CHECK(!pub_host.snapshot().publishing && pub_host.snapshot().own_stream_id == 0);

        // 3. A spurious rejection while a stream is live must not tear the live publish down.
        pub_host.set_publish(true, "mic", "race three");
        CHECK(s.wait_for(frame::kTypePublishReq, body, 3000));
        rpb::PublishResult ok72;
        ok72.set_ok(true);
        ok72.set_stream_id(72);
        CHECK(s.send_msg(frame::kTypePublishResult, ok72));
        CHECK(wait_until([&] { return pub_host.snapshot().publishing; }, 2000));
        CHECK(pub_host.snapshot().own_stream_id == 72);
        rpb::PublishResult fail;
        fail.set_ok(false);
        fail.set_reason("stream already active");
        CHECK(s.send_msg(frame::kTypePublishResult, fail));
        CHECK(expect_silence(s, 250));
        CHECK(pub_host.snapshot().publishing && pub_host.snapshot().own_stream_id == 72);
        CHECK(pub_host.snapshot().last_publish_error.empty());

        pub_host.set_publish(false, "mic", "race three");
        CHECK(s.wait_for(frame::kTypeUnpublish, body, 3000));
        CHECK(un.ParseFromArray(body.data(), static_cast<int>(body.size())) && un.stream_id() == 72);
        s.close_now();
        CHECK(wait_until([&] { return pub_host.snapshot().state == st_t::listening; }, 3000));
        pub_host.disconnect();
        CHECK(wait_until([&] {
            const auto snap = pub_host.snapshot();
            return snap.state == st_t::idle && snap.mode == md_t::off;
        }, 3000));
        pub_host.shutdown();
    }

    raw_host.disconnect();
    CHECK(wait_until([&] {
        const auto s = raw_host.snapshot();
        return s.state == st_t::idle && s.mode == md_t::off;
    }, 3000));
    raw_host.shutdown();

#ifdef _WIN32
    WSACleanup();
#endif
    if (g_failures == 0) {
        std::printf("direct_loopback_test: all passed (%d checks)\n", g_checks);
        return 0;
    }
    std::fprintf(stderr, "direct_loopback_test: %d of %d checks FAILED\n", g_failures, g_checks);
    return 1;
}
