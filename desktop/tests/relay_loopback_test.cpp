// Loopback TLS session test for relay_client: runs a minimal ARP/1 server with OpenSSL on
// 127.0.0.1 and drives the real client through AUTH/WELCOME, PUBLISH/MEDIA, SUBSCRIBE,
// PING/PONG, STREAM_EVENT, UNPUBLISH and negative certificate verification (wrong CA, wrong IP).
// Built as the optional relay_loopback_test target (not installed); no external network.

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#else
#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>
#include <openssl/x509v3.h>

#include "relay_client.hpp"
#include "pcm_v2.hpp"
#include "relay.pb.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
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

// ---------------------------------------------------------------- test certificates
struct key_cert {
    EVP_PKEY* key = nullptr;
    X509* cert = nullptr;
    ~key_cert()
    {
        if (cert) X509_free(cert);
        if (key) EVP_PKEY_free(key);
    }
    key_cert() = default;
    key_cert(const key_cert&) = delete;
    key_cert& operator=(const key_cert&) = delete;
};

static bool add_ext(X509* x, X509* issuer, int nid, const char* value)
{
    X509V3_CTX ctx;
    X509V3_set_ctx_nodb(&ctx);
    X509V3_set_ctx(&ctx, issuer, x, nullptr, nullptr, 0);
    X509_EXTENSION* ext = X509V3_EXT_conf_nid(nullptr, &ctx, nid, value);
    if (!ext) return false;
    const bool ok = X509_add_ext(x, ext, -1) == 1;
    X509_EXTENSION_free(ext);
    return ok;
}

static bool make_ca(key_cert& out, const char* cn, long serial)
{
    out.key = EVP_PKEY_Q_keygen(nullptr, nullptr, "EC", "P-256");
    out.cert = X509_new();
    if (!out.key || !out.cert) return false;
    X509_set_version(out.cert, 2);
    ASN1_INTEGER_set(X509_get_serialNumber(out.cert), serial);
    X509_gmtime_adj(X509_getm_notBefore(out.cert), -60);
    X509_gmtime_adj(X509_getm_notAfter(out.cert), 3600);
    X509_set_pubkey(out.cert, out.key);
    X509_NAME* name = X509_get_subject_name(out.cert);
    X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_UTF8, reinterpret_cast<const unsigned char*>(cn), -1, -1, 0);
    X509_set_issuer_name(out.cert, name);
    if (!add_ext(out.cert, out.cert, NID_basic_constraints, "critical,CA:TRUE")) return false;
    if (!add_ext(out.cert, out.cert, NID_key_usage, "critical,keyCertSign,cRLSign")) return false;
    return X509_sign(out.cert, out.key, EVP_sha256()) > 0;
}

static bool make_leaf(key_cert& out, const key_cert& ca, const char* cn, const char* san, long serial)
{
    out.key = EVP_PKEY_Q_keygen(nullptr, nullptr, "EC", "P-256");
    out.cert = X509_new();
    if (!out.key || !out.cert) return false;
    X509_set_version(out.cert, 2);
    ASN1_INTEGER_set(X509_get_serialNumber(out.cert), serial);
    X509_gmtime_adj(X509_getm_notBefore(out.cert), -60);
    X509_gmtime_adj(X509_getm_notAfter(out.cert), 3600);
    X509_set_pubkey(out.cert, out.key);
    X509_NAME* name = X509_get_subject_name(out.cert);
    X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_UTF8, reinterpret_cast<const unsigned char*>(cn), -1, -1, 0);
    X509_set_issuer_name(out.cert, X509_get_subject_name(ca.cert));
    if (!add_ext(out.cert, ca.cert, NID_basic_constraints, "critical,CA:FALSE")) return false;
    if (!add_ext(out.cert, ca.cert, NID_key_usage, "critical,digitalSignature")) return false;
    if (!add_ext(out.cert, ca.cert, NID_ext_key_usage, "serverAuth")) return false;
    if (!add_ext(out.cert, ca.cert, NID_subject_alt_name, san)) return false;
    return X509_sign(out.cert, ca.key, EVP_sha256()) > 0;
}

static std::vector<uint8_t> cert_der(X509* cert)
{
    std::vector<uint8_t> der;
    unsigned char* buf = nullptr;
    const int n = i2d_X509(cert, &buf);
    if (n > 0) {
        der.assign(buf, buf + n);
        OPENSSL_free(buf);
    }
    return der;
}

static std::string make_token(const std::string& room, const std::string& id)
{
    const std::string payload = "{\"room\":\"" + room + "\",\"id\":\"" + id +
                                "\",\"pub\":true,\"sub\":true,\"iat\":1,\"exp\":4102444800}";
    std::string sig_b64(43, 'A'); // 32 zero bytes, base64url without padding
    return "ad1." + [&] {
        std::string s = base64_encode(reinterpret_cast<const uint8_t*>(payload.data()), payload.size());
        for (auto& c : s) {
            if (c == '+') c = '-';
            if (c == '/') c = '_';
        }
        while (!s.empty() && s.back() == '=') s.pop_back();
        return s;
    }() + "." + sig_b64;
}

static std::string make_invite(const std::string& host, uint16_t port, const std::vector<uint8_t>& ca_der,
                               const std::string& token)
{
    const std::string ca_b64 = base64_encode(ca_der.data(), ca_der.size());
    const std::string json = "{\"v\":1,\"host\":\"" + host + "\",\"port\":" + std::to_string(port) + ",\"ca\":\"" +
                             ca_b64 + "\",\"token\":\"" + token + "\"}";
    std::string s = base64_encode(reinterpret_cast<const uint8_t*>(json.data()), json.size());
    for (auto& c : s) {
        if (c == '+') c = '-';
        if (c == '/') c = '_';
    }
    while (!s.empty() && s.back() == '=') s.pop_back();
    return "AD1." + s;
}

// ---------------------------------------------------------------- non-blocking SSL helpers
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

static bool ssl_accept_nb(SSL* ssl, sock_t fd, const std::atomic<bool>& stop)
{
    for (;;) {
        if (stop.load()) return false;
        const int r = SSL_accept(ssl);
        if (r == 1) return true;
        const int err = SSL_get_error(ssl, r);
        if (err == SSL_ERROR_WANT_READ) {
            fd_ready(fd, true, 100);
            continue;
        }
        if (err == SSL_ERROR_WANT_WRITE) {
            fd_ready(fd, false, 100);
            continue;
        }
        ERR_clear_error();
        return false;
    }
}

static bool ssl_read_exact(SSL* ssl, sock_t fd, uint8_t* out, size_t n, const std::atomic<bool>& stop)
{
    size_t got = 0;
    while (got < n) {
        if (stop.load()) return false;
        if (SSL_pending(ssl) <= 0 && !fd_ready(fd, true, 100)) continue;
        const int r = SSL_read(ssl, out + got, static_cast<int>(std::min<size_t>(n - got, 1u << 20)));
        if (r > 0) {
            got += static_cast<size_t>(r);
            continue;
        }
        const int err = SSL_get_error(ssl, r);
        if (err == SSL_ERROR_WANT_READ || err == SSL_ERROR_WANT_WRITE) continue;
        ERR_clear_error();
        return false;
    }
    return true;
}

static bool ssl_write_all(SSL* ssl, sock_t fd, const uint8_t* data, size_t n)
{
    size_t sent = 0;
    while (sent < n) {
        const int r = SSL_write(ssl, data + sent, static_cast<int>(n - sent));
        if (r > 0) {
            sent += static_cast<size_t>(r);
            continue;
        }
        const int err = SSL_get_error(ssl, r);
        if (err == SSL_ERROR_WANT_WRITE) {
            fd_ready(fd, false, 100);
            continue;
        }
        if (err == SSL_ERROR_WANT_READ) {
            fd_ready(fd, true, 100);
            continue;
        }
        ERR_clear_error();
        return false;
    }
    return true;
}

static bool send_msg(SSL* ssl, sock_t fd, uint8_t type, const google::protobuf::MessageLite& msg)
{
    std::string body;
    if (!msg.SerializeToString(&body)) return false;
    std::vector<uint8_t> wire;
    if (!frame::encode_frame(type, reinterpret_cast<const uint8_t*>(body.data()), body.size(), wire)) return false;
    return ssl_write_all(ssl, fd, wire.data(), wire.size());
}

static bool read_frame(SSL* ssl, sock_t fd, const std::atomic<bool>& stop, uint8_t& type, std::vector<uint8_t>& body)
{
    uint8_t hdr[5];
    if (!ssl_read_exact(ssl, fd, hdr, sizeof(hdr), stop)) return false;
    const uint32_t len = frame::read_u32le(hdr);
    if (len < 1 || len > frame::kMaxFrameLen) return false;
    type = hdr[4];
    body.resize(len - 1);
    if (!body.empty() && !ssl_read_exact(ssl, fd, body.data(), body.size(), stop)) return false;
    return true;
}

// ---------------------------------------------------------------- minimal ARP/1 server
struct test_server {
    SSL_CTX* ctx = nullptr;
    sock_t listen_fd = kInvalidSock;
    uint16_t port = 0;
    std::thread thread;
    std::atomic<bool> stop{ false };
    std::atomic<int> accepted{ 0 };
    std::atomic<int> handshakes_ok{ 0 };
    std::atomic<int> handshake_fail{ 0 };

    std::mutex mu;
    bool got_auth = false;
    std::string auth_token, auth_device;
    uint32_t proto_min = 0, proto_max = 0, caps = 0;
    bool got_publish_req = false;
    uint32_t pr_codec = 0, pr_rate = 0, pr_channels = 0, pr_frame_ms = 0, pr_bitrate = 0;
    std::string pr_label, pr_kind;
    std::vector<uint16_t> media_ids;
    std::vector<std::vector<uint8_t>> media_frames;
    std::vector<uint32_t> sub_add, sub_remove;
    int subscribe_count = 0;          // SUBSCRIBE frames received in the session
    std::vector<uint32_t> resub_add;  // add list of the 2nd SUBSCRIBE (after LEFT 7 + JOINED 7)
    bool got_pong = false;
    uint64_t pong_nonce = 0;
    bool got_ping = false;
    uint64_t ping_nonce = 0;
    bool got_unpublish = false;
    uint32_t unpublish_id = 0;
    int dialogs = 0;

    bool init(const key_cert& leaf)
    {
        ctx = SSL_CTX_new(TLS_server_method());
        if (!ctx) return false;
        SSL_CTX_set_min_proto_version(ctx, TLS1_2_VERSION);
        if (SSL_CTX_use_certificate(ctx, leaf.cert) != 1) return false;
        if (SSL_CTX_use_PrivateKey(ctx, leaf.key) != 1) return false;
        if (SSL_CTX_check_private_key(ctx) != 1) return false;
        listen_fd = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        if (!sock_valid(listen_fd)) return false;
        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        addr.sin_port = 0;
        if (bind(listen_fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) return false;
        socklen_t alen = sizeof(addr);
        if (getsockname(listen_fd, reinterpret_cast<sockaddr*>(&addr), &alen) != 0) return false;
        port = ntohs(addr.sin_port);
        if (listen(listen_fd, 8) != 0) return false;
        return set_nonblocking(listen_fd);
    }

    ~test_server()
    {
        if (ctx) SSL_CTX_free(ctx);
    }

    void start()
    {
        thread = std::thread([this] { accept_loop(); });
    }
    void finish()
    {
        stop.store(true);
        if (thread.joinable()) thread.join();
        if (sock_valid(listen_fd)) {
            close_sock(listen_fd);
            listen_fd = kInvalidSock;
        }
    }

    void accept_loop()
    {
        while (!stop.load()) {
            fd_set rfds;
            FD_ZERO(&rfds);
            FD_SET(listen_fd, &rfds);
            timeval tv{ 0, 50000 };
            const int r = select(static_cast<int>(listen_fd) + 1, &rfds, nullptr, nullptr, &tv);
            if (r <= 0) continue;
            sockaddr_in peer{};
            socklen_t plen = sizeof(peer);
            sock_t fd = accept(listen_fd, reinterpret_cast<sockaddr*>(&peer), &plen);
            if (!sock_valid(fd)) continue;
            set_nonblocking(fd);
            ++accepted;
            SSL* ssl = SSL_new(ctx);
            SSL_set_fd(ssl, static_cast<int>(fd));
            if (!ssl_accept_nb(ssl, fd, stop)) {
                ++handshake_fail;
                SSL_free(ssl);
                close_sock(fd);
                continue;
            }
            ++handshakes_ok;
            {
                std::lock_guard<std::mutex> lk(mu);
                ++dialogs;
            }
            dialog(ssl, fd);
            SSL_shutdown(ssl);
            SSL_free(ssl);
            close_sock(fd);
        }
    }

    void dialog(SSL* ssl, sock_t fd)
    {
        uint8_t type = 0;
        std::vector<uint8_t> body;
        if (!read_frame(ssl, fd, stop, type, body) || type != frame::kTypeAuth) return;
        rpb::AuthRequest auth;
        if (!auth.ParseFromArray(body.data(), static_cast<int>(body.size()))) return;
        {
            std::lock_guard<std::mutex> lk(mu);
            got_auth = true;
            auth_token = auth.token();
            auth_device = auth.device();
            proto_min = auth.proto_min();
            proto_max = auth.proto_max();
            caps = auth.caps();
        }
        rpb::Welcome w;
        w.set_session_id(42);
        w.set_heartbeat_ms(1000); // short so the client's RTT PING fires during the test
        w.set_max_frame_bytes(16384);
        w.mutable_grants()->set_pub(true);
        w.mutable_grants()->set_sub(true);
        rpb::StreamInfo* s = w.add_streams();
        s->set_stream_id(7);
        s->set_identity("bob");
        s->set_label("Bob mic");
        s->set_source_kind("mic");
        s->set_channels(2);
        s->set_frame_ms(10);
        s->set_bitrate_bps(160000);
        rpb::PeerInfo* p = w.add_peers();
        p->set_identity("bob");
        p->set_device("Android");
        p->mutable_grants()->set_pub(true);
        if (!send_msg(ssl, fd, frame::kTypeWelcome, w)) return;

        for (;;) {
            if (!read_frame(ssl, fd, stop, type, body)) break;
            if (type == frame::kTypePublishReq) {
                rpb::PublishRequest req;
                if (!req.ParseFromArray(body.data(), static_cast<int>(body.size()))) break;
                {
                    std::lock_guard<std::mutex> lk(mu);
                    got_publish_req = true;
                    pr_codec = req.codec();
                    pr_rate = req.sample_rate();
                    pr_channels = req.channels();
                    pr_frame_ms = req.frame_ms();
                    pr_bitrate = req.bitrate_bps();
                    pr_label = req.label();
                    pr_kind = req.source_kind();
                }
                rpb::PublishResult res;
                res.set_stream_id(3);
                res.set_ok(true);
                if (!send_msg(ssl, fd, frame::kTypePublishResult, res)) break;
            } else if (type == frame::kTypeMedia) {
                uint16_t sid = 0;
                pcm_v2::header h;
                const uint8_t* opus = nullptr;
                size_t opus_len = 0;
                if (!frame::decode_media_body(body.data(), body.size(), sid, h, opus, opus_len)) break;
                std::lock_guard<std::mutex> lk(mu);
                media_ids.push_back(sid);
                media_frames.emplace_back(body.begin() + 2, body.end());
            } else if (type == frame::kTypeSubscribe) {
                rpb::Subscribe sub;
                if (!sub.ParseFromArray(body.data(), static_cast<int>(body.size()))) break;
                bool want_stream7 = false;
                {
                    std::lock_guard<std::mutex> lk(mu);
                    ++subscribe_count;
                    if (subscribe_count == 1) {
                        sub_add.assign(sub.add().begin(), sub.add().end());
                        sub_remove.assign(sub.remove().begin(), sub.remove().end());
                        want_stream7 = std::find(sub_add.begin(), sub_add.end(), 7u) != sub_add.end();
                    } else {
                        // Re-subscribed after LEFT(7) + JOINED(7): the client must still desire 7.
                        resub_add.assign(sub.add().begin(), sub.add().end());
                    }
                }
                if (want_stream7) {
                    // Forward one Opus frame for stream 7 (seq 5, ts 480, payload DE AD BE).
                    std::vector<uint8_t> v2(pcm_v2::kHeaderSize + 3);
                    pcm_v2::write_header(v2.data(), 5, 480, pcm_v2::kFlagOpus, 3);
                    v2[pcm_v2::kHeaderSize + 0] = 0xDE;
                    v2[pcm_v2::kHeaderSize + 1] = 0xAD;
                    v2[pcm_v2::kHeaderSize + 2] = 0xBE;
                    std::vector<uint8_t> mbody;
                    std::vector<uint8_t> wire;
                    if (frame::encode_media_body(7, v2.data(), v2.size(), mbody) &&
                        frame::encode_frame(frame::kTypeMedia, mbody.data(), mbody.size(), wire)) {
                        if (!ssl_write_all(ssl, fd, wire.data(), wire.size())) break;
                    }
                    rpb::Ping ping;
                    ping.set_nonce(0x1122334455667788ull);
                    if (!send_msg(ssl, fd, frame::kTypePing, ping)) break;
                    rpb::StreamEvent ev;
                    ev.set_kind(rpb::StreamEvent::JOINED);
                    ev.set_stream_id(9);
                    ev.set_identity("carol");
                    ev.mutable_stream()->set_stream_id(9);
                    ev.mutable_stream()->set_identity("carol");
                    ev.mutable_stream()->set_label("Server tone");
                    ev.mutable_stream()->set_source_kind("tone");
                    ev.mutable_stream()->set_channels(2);
                    ev.mutable_stream()->set_frame_ms(10);
                    ev.mutable_stream()->set_bitrate_bps(64000);
                    if (!send_msg(ssl, fd, frame::kTypeStreamEvent, ev)) break;
                    // Stream id reuse: the server purges subscriptions when a stream ends and
                    // allocates the lowest free id again, so LEFT(7) is immediately followed by
                    // JOINED(7) with a new descriptor. The client still desires 7 and must send
                    // SUBSCRIBE add 7 again (the mixer's active set did not change).
                    rpb::StreamEvent left;
                    left.set_kind(rpb::StreamEvent::LEFT);
                    left.set_stream_id(7);
                    left.set_identity("bob");
                    if (!send_msg(ssl, fd, frame::kTypeStreamEvent, left)) break;
                    rpb::StreamEvent rejoin;
                    rejoin.set_kind(rpb::StreamEvent::JOINED);
                    rejoin.set_stream_id(7);
                    rejoin.set_identity("bob");
                    rejoin.mutable_stream()->set_stream_id(7);
                    rejoin.mutable_stream()->set_identity("bob");
                    rejoin.mutable_stream()->set_label("Bob mic 2");
                    rejoin.mutable_stream()->set_source_kind("mic");
                    rejoin.mutable_stream()->set_channels(2);
                    rejoin.mutable_stream()->set_frame_ms(10);
                    rejoin.mutable_stream()->set_bitrate_bps(160000);
                    if (!send_msg(ssl, fd, frame::kTypeStreamEvent, rejoin)) break;
                }
            } else if (type == frame::kTypePong) {
                rpb::Pong pong;
                if (!pong.ParseFromArray(body.data(), static_cast<int>(body.size()))) break;
                std::lock_guard<std::mutex> lk(mu);
                got_pong = true;
                pong_nonce = pong.nonce();
            } else if (type == frame::kTypePing) {
                rpb::Ping ping;
                if (!ping.ParseFromArray(body.data(), static_cast<int>(body.size()))) break;
                {
                    std::lock_guard<std::mutex> lk(mu);
                    got_ping = true;
                    ping_nonce = ping.nonce();
                }
                rpb::Pong pong;
                pong.set_nonce(ping.nonce());
                if (!send_msg(ssl, fd, frame::kTypePong, pong)) break;
            } else if (type == frame::kTypeUnpublish) {
                rpb::Unpublish up;
                if (!up.ParseFromArray(body.data(), static_cast<int>(body.size()))) break;
                {
                    std::lock_guard<std::mutex> lk(mu);
                    got_unpublish = true;
                    unpublish_id = up.stream_id();
                }
                rpb::StreamEvent ev;
                ev.set_kind(rpb::StreamEvent::LEFT);
                ev.set_stream_id(9);
                ev.set_identity("carol");
                if (!send_msg(ssl, fd, frame::kTypeStreamEvent, ev)) break;
            }
        }
    }
};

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

int main()
{
#ifdef _WIN32
    WSADATA wsa{};
    if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) {
        std::fprintf(stderr, "WSAStartup failed\n");
        return 1;
    }
#endif
    key_cert ca, other_ca, leaf, mismatched_leaf;
    CHECK(make_ca(ca, "AudioDrop Loopback CA", 1));
    CHECK(make_ca(other_ca, "Other CA", 2));
    CHECK(make_leaf(leaf, ca, "127.0.0.1", "IP:127.0.0.1", 3));
    CHECK(make_leaf(mismatched_leaf, ca, "wrong-host", "IP:203.0.113.7", 4));

    test_server server;
    CHECK(server.init(leaf));
    server.start();

    test_server wrong_host_server;
    CHECK(wrong_host_server.init(mismatched_leaf));
    wrong_host_server.start();

    const std::vector<uint8_t> ca_der = cert_der(ca.cert);
    const std::vector<uint8_t> other_ca_der = cert_der(other_ca.cert);
    const std::string token = make_token("room1", "alice");
    {
        invite_info probe;
        std::string err;
        CHECK(parse_invite(make_invite("127.0.0.1", server.port, ca_der, token), probe, &err));
    }

    // ---------------------------------------------------------- positive session
    {
        relay_client client("loopback test");
        std::mutex media_mu;
        std::vector<std::pair<uint16_t, std::vector<uint8_t>>> got_media;
        client.set_media_callback([&](uint16_t sid, const uint8_t* v2, size_t len) {
            std::lock_guard<std::mutex> lk(media_mu);
            got_media.emplace_back(sid, std::vector<uint8_t>(v2, v2 + len));
        });
        invite_info inv;
        std::string err;
        CHECK(parse_invite(make_invite("127.0.0.1", server.port, ca_der, token), inv, &err));
        CHECK(err.empty());
        client.connect(inv);
        CHECK(wait_until([&] { return client.snapshot().state == relay_client::state_t::connected; }, 5000));
        relay_client::snapshot_t snap = client.snapshot();
        CHECK(snap.grants_pub && snap.grants_sub);
        CHECK(snap.session_id == 42);
        CHECK(snap.heartbeat_ms == 1000);
        CHECK(snap.streams.size() == 1 && snap.streams[0].stream_id == 7 && snap.streams[0].label == "Bob mic" &&
              snap.streams[0].source_kind == "mic" && snap.streams[0].channels == 2 && snap.streams[0].frame_ms == 10);
        CHECK(snap.peers.size() == 1 && snap.peers[0].identity == "bob" && snap.peers[0].device == "Android" &&
              snap.peers[0].pub && !snap.peers[0].sub);

        {
            std::lock_guard<std::mutex> lk(server.mu);
            CHECK(server.got_auth);
            CHECK(server.auth_token == token);
            CHECK(server.auth_device == "loopback test");
            CHECK(server.proto_min == 1 && server.proto_max == 1 && server.caps == 0);
        }

        // Publish: PUBLISH_REQ -> PUBLISH_OK{3}; then one Opus frame + one PCM frame (ignored).
        client.set_publish(true, "device", "Loopback audio");
        CHECK(wait_until([&] { return client.snapshot().publishing; }, 3000));
        snap = client.snapshot();
        CHECK(snap.own_stream_id == 3);
        CHECK(snap.publish_requested && !snap.publish_in_flight);
        CHECK(snap.streams.size() == 2); // own stream added to the list
        {
            std::lock_guard<std::mutex> lk(server.mu);
            CHECK(server.got_publish_req);
            CHECK(server.pr_codec == rpb::CODEC_OPUS);
            CHECK(server.pr_rate == 48000 && server.pr_channels == 2 && server.pr_frame_ms == 10 &&
                  server.pr_bitrate == 160000);
            CHECK(server.pr_kind == "device");
            CHECK(server.pr_label == "Loopback audio");
        }
        std::vector<uint8_t> v2(pcm_v2::kHeaderSize + 5);
        pcm_v2::write_header(v2.data(), 10, 480, pcm_v2::kFlagReset | pcm_v2::kFlagOpus, 5);
        for (int i = 0; i < 5; ++i) v2[pcm_v2::kHeaderSize + i] = static_cast<uint8_t>(0x10 + i);
        client.push_published_frame(v2.data(), v2.size(), v2[3]);
        std::vector<uint8_t> pcm_frame(pcm_v2::kHeaderSize + 4);
        pcm_v2::write_header(pcm_frame.data(), 11, 960, pcm_v2::kFlagReset, 4);
        client.push_published_frame(pcm_frame.data(), pcm_frame.size(), pcm_frame[3]);
        CHECK(wait_until([&] {
            std::lock_guard<std::mutex> lk(server.mu);
            return server.media_frames.size() >= 1;
        }, 3000));
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
        {
            std::lock_guard<std::mutex> lk(server.mu);
            CHECK(server.media_frames.size() == 1); // the PCM frame was ignored
            CHECK(server.media_ids.size() == 1 && server.media_ids[0] == 3);
            CHECK(server.media_frames[0] == v2); // stream id prefix added/removed, v2 frame untouched
        }
        snap = client.snapshot();
        CHECK(snap.tx_media_frames == 1);
        CHECK(snap.tx_ignored >= 1);
        CHECK(snap.tx_dropped == 0);
        CHECK(snap.tx_bytes > 0);

        // Subscribe to stream 7: server sends MEDIA(7), PING and STREAM_EVENT JOINED 9.
        client.set_subscriptions({ 7 });
        CHECK(wait_until([&] {
            std::lock_guard<std::mutex> lk(server.mu);
            return server.sub_add.size() == 1 && server.sub_add[0] == 7;
        }, 3000));
        CHECK(wait_until([&] {
            std::lock_guard<std::mutex> lk(media_mu);
            return !got_media.empty();
        }, 3000));
        {
            std::lock_guard<std::mutex> lk(media_mu);
            CHECK(got_media.size() == 1);
            CHECK(got_media[0].first == 7);
            CHECK(got_media[0].second.size() == pcm_v2::kHeaderSize + 3);
            pcm_v2::header h;
            const bool parsed = pcm_v2::parse_header(got_media[0].second.data(), got_media[0].second.size(), h);
            CHECK(parsed && h.seq == 5 && h.ts == 480 && h.payload_len == 3 && (h.flags & pcm_v2::kFlagOpus));
            CHECK(got_media[0].second[pcm_v2::kHeaderSize] == 0xDE &&
                  got_media[0].second[pcm_v2::kHeaderSize + 1] == 0xAD &&
                  got_media[0].second[pcm_v2::kHeaderSize + 2] == 0xBE);
        }
        // PONG echoing the server's PING nonce.
        CHECK(wait_until([&] {
            std::lock_guard<std::mutex> lk(server.mu);
            return server.got_pong;
        }, 3000));
        {
            std::lock_guard<std::mutex> lk(server.mu);
            CHECK(server.pong_nonce == 0x1122334455667788ull);
        }
        // STREAM_EVENT JOINED added stream 9 with source_kind tone.
        CHECK(wait_until([&] { return client.snapshot().streams.size() == 3; }, 3000));
        snap = client.snapshot();
        bool saw_tone = false;
        for (const auto& s : snap.streams) {
            if (s.stream_id == 9 && s.source_kind == "tone" && s.identity == "carol") saw_tone = true;
        }
        CHECK(saw_tone);

        // LEFT(7) + JOINED(7) (same id reused, new label): the client must re-subscribe stream 7
        // even though the desired set {7} did not change between mixer polls.
        CHECK(wait_until([&] {
            std::lock_guard<std::mutex> lk(server.mu);
            return !server.resub_add.empty();
        }, 3000));
        {
            std::lock_guard<std::mutex> lk(server.mu);
            CHECK(server.resub_add.size() == 1 && server.resub_add[0] == 7u);
        }
        CHECK(wait_until([&] {
            for (const auto& s : client.snapshot().streams) {
                if (s.stream_id == 7 && s.label == "Bob mic 2") return true;
            }
            return false;
        }, 3000));

        // Client PING (heartbeat_ms = 1000) -> server PONG -> RTT measured.
        CHECK(wait_until([&] {
            std::lock_guard<std::mutex> lk(server.mu);
            return server.got_ping;
        }, 5000));
        CHECK(wait_until([&] { return client.snapshot().rtt_ms >= 0; }, 3000));
        CHECK(client.snapshot().rtt_ms >= 0 && client.snapshot().rtt_ms < 5000);
        CHECK(client.snapshot().rx_media_frames == 1);
        CHECK(client.snapshot().rx_bytes > 0);

        // Unpublish: UNPUBLISH{3}; server replies STREAM_EVENT LEFT 9.
        client.set_publish(false, "", "");
        CHECK(wait_until([&] {
            std::lock_guard<std::mutex> lk(server.mu);
            return server.got_unpublish;
        }, 3000));
        {
            std::lock_guard<std::mutex> lk(server.mu);
            CHECK(server.unpublish_id == 3);
        }
        CHECK(wait_until([&] { return client.snapshot().streams.size() == 1; }, 3000));
        snap = client.snapshot();
        CHECK(!snap.publishing && snap.own_stream_id == 0);
        CHECK(snap.streams.size() == 1 && snap.streams[0].stream_id == 7);

        // Disconnect: state returns to disconnected and the socket closes.
        client.disconnect();
        CHECK(wait_until([&] { return client.snapshot().state == relay_client::state_t::disconnected; }, 3000));
        client.shutdown();
    }

    // ---------------------------------------------------------- wrong CA is rejected
    {
        relay_client client("neg-ca");
        invite_info inv;
        std::string err;
        CHECK(parse_invite(make_invite("127.0.0.1", server.port, other_ca_der, token), inv, &err));
        client.connect(inv);
        CHECK(wait_until([&] { return client.snapshot().state == relay_client::state_t::reconnecting; }, 5000));
        CHECK(client.snapshot().last_error.find("TLS handshake failed") != std::string::npos);
        CHECK(client.snapshot().last_error.find("certificate verify failed") != std::string::npos);
        client.shutdown();
    }
    CHECK(wait_until([&] { return server.handshake_fail.load() >= 1; }, 3000));

    // ---------------------------------------------------------- certificate for another IP is rejected
    {
        relay_client client("neg-ip");
        invite_info inv;
        std::string err;
        CHECK(parse_invite(make_invite("127.0.0.1", wrong_host_server.port, ca_der, token), inv, &err));
        client.connect(inv);
        CHECK(wait_until([&] { return client.snapshot().state == relay_client::state_t::reconnecting; }, 5000));
        CHECK(client.snapshot().last_error.find("certificate verify failed") != std::string::npos);
        client.shutdown();
    }
    CHECK(wait_until([&] { return wrong_host_server.handshake_fail.load() >= 1; }, 3000));

    server.finish();
    wrong_host_server.finish();
#ifdef _WIN32
    WSACleanup();
#endif
    if (g_failures == 0) {
        std::printf("relay_loopback_test: all passed (%d checks)\n", g_checks);
        return 0;
    }
    std::fprintf(stderr, "relay_loopback_test: %d of %d checks FAILED\n", g_failures, g_checks);
    return 1;
}
