// Unit tests for the relay wire framing, invite/token parsing and base64/JSON helpers.
// Built as the optional relay_frame_test target (not installed); no sockets are opened.

#include "relay_client.hpp"
#include "relay_publish.hpp"

#include "pcm_v2.hpp"
#include "relay.pb.h"

#include <openssl/evp.h>
#include <openssl/x509.h>
#include <openssl/x509v3.h>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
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

static std::string b64url(const std::string& raw)
{
    std::string s = base64_encode(reinterpret_cast<const uint8_t*>(raw.data()), raw.size());
    while (!s.empty() && s.back() == '=') s.pop_back();
    for (auto& c : s) {
        if (c == '+') c = '-';
        if (c == '/') c = '_';
    }
    return s;
}

static std::vector<uint8_t> make_cert_der(const char* cn, bool is_ca)
{
    std::vector<uint8_t> der;
    EVP_PKEY* pkey = EVP_PKEY_Q_keygen(nullptr, nullptr, "EC", "P-256");
    if (!pkey) return der;
    X509* x = X509_new();
    if (!x) {
        EVP_PKEY_free(pkey);
        return der;
    }
    X509_set_version(x, 2);
    ASN1_INTEGER_set(X509_get_serialNumber(x), 1);
    X509_gmtime_adj(X509_getm_notBefore(x), 0);
    X509_gmtime_adj(X509_getm_notAfter(x), 3600);
    X509_set_pubkey(x, pkey);
    X509_NAME* name = X509_get_subject_name(x);
    X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_UTF8, reinterpret_cast<const unsigned char*>(cn), -1, -1, 0);
    X509_set_issuer_name(x, name);
    X509V3_CTX ctx;
    X509V3_set_ctx_nodb(&ctx);
    X509V3_set_ctx(&ctx, x, x, nullptr, nullptr, 0);
    X509_EXTENSION* ext = X509V3_EXT_conf_nid(nullptr, &ctx, NID_basic_constraints,
                                              is_ca ? "critical,CA:TRUE" : "critical,CA:FALSE");
    if (ext) {
        X509_add_ext(x, ext, -1);
        X509_EXTENSION_free(ext);
    }
    if (X509_sign(x, pkey, EVP_sha256()) > 0) {
        unsigned char* buf = nullptr;
        const int n = i2d_X509(x, &buf);
        if (n > 0) {
            der.assign(buf, buf + n);
            OPENSSL_free(buf);
        }
    }
    X509_free(x);
    EVP_PKEY_free(pkey);
    return der;
}

static std::string make_token(const std::string& room, const std::string& id, bool pub, bool sub, int64_t iat,
                              int64_t exp)
{
    std::string payload = std::string("{\"room\":\"") + room + "\",\"id\":\"" + id + "\",\"pub\":" +
                          (pub ? "true" : "false") + ",\"sub\":" + (sub ? "true" : "false") +
                          ",\"iat\":" + std::to_string(iat) + ",\"exp\":" + std::to_string(exp) + "}";
    const std::string sig(32, 'x');
    return "ad1." + b64url(payload) + "." + b64url(sig);
}

static std::string make_invite(const std::string& host, int port, const std::string& ca_b64,
                               const std::string& token)
{
    std::string json = std::string("{\"v\":1,\"host\":\"") + host + "\",\"port\":" + std::to_string(port) +
                       ",\"ca\":\"" + ca_b64 + "\",\"token\":\"" + token + "\"}";
    return "AD1." + b64url(json);
}

static void test_frame_codec()
{
    using namespace relay::frame;
    std::vector<uint8_t> out;
    std::string err;
    const uint8_t body[] = { 1, 2, 3, 4 };
    CHECK(encode_frame(kTypeAuth, body, sizeof(body), out, &err));
    CHECK(out.size() == 4 + 1 + sizeof(body));
    CHECK(out[0] == 5 && out[1] == 0 && out[2] == 0 && out[3] == 0);
    CHECK(out[4] == kTypeAuth);

    frame_view v;
    CHECK(parse_frame(out.data(), 3, v, &err) == parse_status::need_more);
    CHECK(parse_frame(out.data(), 4, v, &err) == parse_status::need_more);
    CHECK(parse_frame(out.data(), out.size() - 1, v, &err) == parse_status::need_more);
    CHECK(parse_frame(out.data(), out.size(), v, &err) == parse_status::ok);
    CHECK(v.type == kTypeAuth && v.body_len == sizeof(body) && v.total_len == out.size());
    CHECK(v.body[0] == 1 && v.body[3] == 4);

    // Trailing bytes belong to the next frame; the parser stops at the first frame boundary.
    std::vector<uint8_t> two = out;
    two.insert(two.end(), out.begin(), out.end());
    CHECK(parse_frame(two.data(), two.size(), v, &err) == parse_status::ok && v.total_len == out.size());
    CHECK(parse_frame(two.data() + v.total_len, two.size() - v.total_len, v, &err) == parse_status::ok);

    // Empty body: len = 1 is valid.
    CHECK(encode_frame(kTypePing, nullptr, 0, out, &err));
    CHECK(out.size() == 5 && out[0] == 1 && out[4] == kTypePing);
    CHECK(parse_frame(out.data(), out.size(), v, &err) == parse_status::ok && v.body_len == 0);

    // len = 0 is invalid.
    const uint8_t zero_len[5] = { 0, 0, 0, 0, kTypePing };
    CHECK(parse_frame(zero_len, sizeof(zero_len), v, &err) == parse_status::invalid);
    // len = 16385 exceeds kMaxFrameLen.
    const uint8_t big_len[5] = { 0x01, 0x40, 0, 0, kTypePing };
    CHECK(parse_frame(big_len, sizeof(big_len), v, &err) == parse_status::invalid);
    // len = 16384 is the maximum control frame length.
    const uint8_t max_len[5] = { 0x00, 0x40, 0, 0, kTypePing };
    CHECK(parse_frame(max_len, sizeof(max_len), v, &err) == parse_status::need_more);
    // MEDIA frames are capped at 1500 bytes by the length field.
    const uint8_t media_big[5] = { 0xDD, 0x05, 0, 0, kTypeMedia }; // 1501
    CHECK(parse_frame(media_big, sizeof(media_big), v, &err) == parse_status::invalid);
    const uint8_t media_max[5] = { 0xDC, 0x05, 0, 0, kTypeMedia }; // 1500
    CHECK(parse_frame(media_max, 5, v, &err) == parse_status::need_more);

    // Oversized bodies are rejected on encode.
    std::vector<uint8_t> huge((size_t)kMaxFrameLen, 0);
    CHECK(!encode_frame(kTypePing, huge.data(), huge.size(), out, &err)); // 1 + 16384 > 16384
    CHECK(encode_frame(kTypePing, huge.data(), huge.size() - 1, out, &err));
    CHECK(!encode_frame(kTypeMedia, huge.data(), kMaxMediaFrameLen, out, &err));
    std::vector<uint8_t> media_max_body((size_t)kMaxMediaFrameLen - 1, 0);
    CHECK(encode_frame(kTypeMedia, media_max_body.data(), media_max_body.size(), out, &err));

    // Little-endian helpers round-trip.
    uint8_t b[4];
    write_u32le(b, 0x89ABCDEFu);
    CHECK(b[0] == 0xEF && b[1] == 0xCD && b[2] == 0xAB && b[3] == 0x89);
    CHECK(read_u32le(b) == 0x89ABCDEFu);
    write_u16le(b, 0x1234);
    CHECK(b[0] == 0x34 && b[1] == 0x12 && read_u16le(b) == 0x1234);
}

static void test_media_body()
{
    using namespace relay::frame;
    std::vector<uint8_t> v2(pcm_v2::kHeaderSize + 40);
    pcm_v2::write_header(v2.data(), 7, 960, pcm_v2::kFlagReset | pcm_v2::kFlagOpus, 40);
    for (int i = 0; i < 40; ++i) v2[pcm_v2::kHeaderSize + i] = (uint8_t)(0xA0 + i);

    std::vector<uint8_t> body;
    std::string err;
    CHECK(encode_media_body(0x1234, v2.data(), v2.size(), body, &err));
    CHECK(body.size() == 2 + v2.size());
    CHECK(body[0] == 0x34 && body[1] == 0x12);

    uint16_t sid = 0;
    pcm_v2::header hdr;
    const uint8_t* opus = nullptr;
    size_t opus_len = 0;
    CHECK(decode_media_body(body.data(), body.size(), sid, hdr, opus, opus_len, &err));
    CHECK(sid == 0x1234);
    CHECK(hdr.seq == 7 && hdr.ts == 960 && hdr.payload_len == 40);
    CHECK(hdr.flags == (pcm_v2::kFlagReset | pcm_v2::kFlagOpus));
    CHECK(opus_len == 40 && opus == body.data() + 2 + pcm_v2::kHeaderSize && opus[0] == 0xA0 && opus[39] == (uint8_t)(0xA0 + 39));

    // Wrap the body in a MEDIA frame and parse the frame too.
    std::vector<uint8_t> wire;
    CHECK(encode_frame(kTypeMedia, body.data(), body.size(), wire, &err));
    CHECK(wire.size() == 5 + 2 + v2.size());
    frame_view fv;
    CHECK(parse_frame(wire.data(), wire.size(), fv, &err) == parse_status::ok);
    CHECK(fv.type == kTypeMedia && fv.body_len == body.size());

    // PCM frame (no Opus bit) is refused.
    pcm_v2::write_header(v2.data(), 1, 0, pcm_v2::kFlagReset, 40);
    CHECK(!encode_media_body(5, v2.data(), v2.size(), body, &err));
    // Zero-length Opus payload is refused.
    pcm_v2::write_header(v2.data(), 1, 0, pcm_v2::kFlagOpus, 0);
    CHECK(!encode_media_body(5, v2.data(), pcm_v2::kHeaderSize, body, &err));
    // Stream id 0 is refused.
    pcm_v2::write_header(v2.data(), 1, 0, pcm_v2::kFlagOpus, 40);
    CHECK(!encode_media_body(0, v2.data(), v2.size(), body, &err));
    // Truncated v2 frame (payload_len says 40, buffer holds 14+20) is refused.
    CHECK(!encode_media_body(5, v2.data(), pcm_v2::kHeaderSize + 20, body, &err));
    // Decoder rejects a MEDIA body without the Opus bit and short bodies.
    pcm_v2::write_header(v2.data(), 1, 0, pcm_v2::kFlagReset, 40);
    std::vector<uint8_t> bad(2 + v2.size());
    write_u16le(bad.data(), 9);
    std::memcpy(bad.data() + 2, v2.data(), v2.size());
    CHECK(!decode_media_body(bad.data(), bad.size(), sid, hdr, opus, opus_len, &err));
    CHECK(!decode_media_body(bad.data(), 10, sid, hdr, opus, opus_len, &err));
    // Max-size valid Opus frame (1440 payload) fits the 1500-byte MEDIA limit.
    std::vector<uint8_t> maxv2(pcm_v2::kHeaderSize + 1440, 0x5A);
    pcm_v2::write_header(maxv2.data(), 1, 0, pcm_v2::kFlagOpus, 1440);
    CHECK(encode_media_body(1, maxv2.data(), maxv2.size(), body, &err));
    CHECK(encode_frame(kTypeMedia, body.data(), body.size(), wire, &err));
    CHECK(decode_media_body(body.data(), body.size(), sid, hdr, opus, opus_len, &err) && sid == 1 && opus_len == 1440);
}

static void test_reconnect_backoff()
{
    using namespace relay::frame;
    // Sequence 0.5/1/2/4/8 s with ±20 % jitter, capped at 8 s.
    for (int attempt = 0; attempt <= 4; ++attempt) {
        const double base = 500.0 * (1 << attempt);
        for (float j : { 0.0f, 0.25f, 0.5f, 0.75f, 1.0f }) {
            const uint32_t d = reconnect_delay_ms(attempt, j);
            const double expect = std::min(base * (0.8 + 0.4 * j), 8000.0);
            CHECK((double)d >= expect - 1.0 && (double)d <= expect + 1.0);
            CHECK(d <= 8000);
        }
    }
    CHECK(reconnect_delay_ms(-3, 0.5f) == 500);
    CHECK(reconnect_delay_ms(4, 0.0f) == 6400);
    CHECK(reconnect_delay_ms(4, 1.0f) == 8000);
    CHECK(reconnect_delay_ms(99, 0.0f) == 6400);
    CHECK(reconnect_delay_ms(99, 1.0f) == 8000);
    CHECK(reconnect_delay_ms(1, -1.0f) == 800);  // jitter clamped to 0 => 0.8 * 1000
    CHECK(reconnect_delay_ms(1, 2.0f) == 1200);  // jitter clamped to 1 => 1.2 * 1000
}

static void test_base64()
{
    std::vector<uint8_t> out;
    std::string err;
    // RFC 4648 vectors.
    CHECK(base64_encode(reinterpret_cast<const uint8_t*>(""), 0) == "");
    CHECK(base64_encode(reinterpret_cast<const uint8_t*>("f"), 1) == "Zg==");
    CHECK(base64_encode(reinterpret_cast<const uint8_t*>("fo"), 2) == "Zm8=");
    CHECK(base64_encode(reinterpret_cast<const uint8_t*>("foo"), 3) == "Zm9v");
    CHECK(base64_encode(reinterpret_cast<const uint8_t*>("foob"), 4) == "Zm9vYg==");
    CHECK(base64_encode(reinterpret_cast<const uint8_t*>("fooba"), 5) == "Zm9vYmE=");
    CHECK(base64_encode(reinterpret_cast<const uint8_t*>("foobar"), 6) == "Zm9vYmFy");

    CHECK(base64_decode("Zm9vYmFy", out, false, &err) && std::string(out.begin(), out.end()) == "foobar");
    CHECK(base64_decode("Zg==", out, false, &err) && out.size() == 1 && out[0] == 'f');
    CHECK(base64_decode("Zg", out, false, &err) && out.size() == 1 && out[0] == 'f'); // padding optional
    CHECK(base64_decode("Zm8", out, false, &err) && out.size() == 2 && out[1] == 'o');
    // URL-safe alphabet and line-wrapped input.
    CHECK(base64_decode("-_8", out, true, &err) && out.size() == 2 && out[0] == 0xFB && out[1] == 0xFF);
    CHECK(base64_decode("Zm9v\r\nYmFy", out, false, &err) && std::string(out.begin(), out.end()) == "foobar");
    // Invalid input.
    CHECK(!base64_decode("Zm9v!", out, false, &err));
    CHECK(!base64_decode("Z", out, false, &err));          // length mod 4 == 1
    CHECK(!base64_decode("Zh", out, false, &err));         // non-zero padding bits
    CHECK(!base64_decode("Zg==Zg==", out, false, &err));   // data after padding
    CHECK(!base64_decode("Zm9v-_8", out, false, &err));    // url alphabet rejected in standard mode

    // Round-trip every length 0..40 with arbitrary bytes.
    std::vector<uint8_t> src;
    uint32_t rng = 0x12345678u;
    for (int len = 0; len <= 40; ++len) {
        src.resize((size_t)len);
        for (auto& b : src) {
            rng ^= rng << 13;
            rng ^= rng >> 17;
            rng ^= rng << 5;
            b = (uint8_t)(rng >> 24);
        }
        const std::string enc = base64_encode(src.data(), src.size());
        CHECK(enc.size() % 4 == 0);
        CHECK(base64_decode(enc, out, false, &err) && out == src);
        std::string url = enc;
        url.erase(std::remove(url.begin(), url.end(), '='), url.end());
        for (auto& c : url) {
            if (c == '+') c = '-';
            if (c == '/') c = '_';
        }
        CHECK(base64_decode(url, out, true, &err) && out == src);
    }
}

static void test_flat_json()
{
    std::map<std::string, json_scalar> obj;
    std::string err;
    CHECK(parse_flat_json(" { \"a\" : \"x\\\"y\\\\z\\n\\u4e2d\\uD83D\\uDE00\", \"n\": -12.55e1, \"i\": 42, \"b\": true, \"z\": null } ",
                          obj, &err));
    CHECK(obj["a"].kind == json_scalar::string_v);
    CHECK(obj["a"].str == "x\"y\\z\n\xE4\xB8\xAD\xF0\x9F\x98\x80");
    CHECK(obj["n"].kind == json_scalar::number_v && obj["n"].num == -125.5);
    int64_t iv = 0;
    CHECK(obj["i"].kind == json_scalar::number_v && obj["i"].as_int(iv) && iv == 42);
    CHECK(!obj["n"].as_int(iv));
    CHECK(!obj["a"].as_int(iv));
    CHECK(obj["b"].kind == json_scalar::bool_v && obj["b"].b == true);
    CHECK(obj["z"].kind == json_scalar::null_v);

    CHECK(parse_flat_json("{}", obj, &err) && obj.empty());
    CHECK(!parse_flat_json("[]", obj, &err));
    CHECK(!parse_flat_json("{\"a\":1,}", obj, &err));
    CHECK(!parse_flat_json("{\"a\":[1]}", obj, &err));       // arrays not supported
    CHECK(!parse_flat_json("{\"a\":{\"b\":1}}", obj, &err)); // nested objects not supported
    CHECK(!parse_flat_json("{\"a\":\"unterminated}", obj, &err));
    CHECK(!parse_flat_json("{\"a\":1} trailing", obj, &err));
    CHECK(!parse_flat_json("{\"a\":\"\\q\"}", obj, &err));
}

static void test_token_and_invite()
{
    const std::vector<uint8_t> ca = make_cert_der("AudioDrop Test CA", true);
    CHECK(ca.size() > 100);
    const std::vector<uint8_t> leaf = make_cert_der("Not A CA", false);
    CHECK(leaf.size() > 100);
    const std::string ca_b64 = base64_encode(ca.data(), ca.size());

    token_payload tp;
    std::string err;
    const std::string token = make_token("room1", "alice-pc", true, true, 1700000000, 1800000000);
    CHECK(parse_token(token, tp, &err));
    CHECK(tp.room == "room1" && tp.id == "alice-pc" && tp.pub && tp.sub);
    CHECK(tp.iat == 1700000000 && tp.exp == 1800000000);
    // Optional fields default to false / 0.
    CHECK(parse_token("ad1." + b64url("{\"room\":\"r\",\"id\":\"i\"}") + "." + b64url(std::string(32, 's')), tp, &err));
    CHECK(tp.room == "r" && tp.id == "i" && !tp.pub && !tp.sub && tp.iat == 0 && tp.exp == 0);
    // Malformed tokens.
    CHECK(!parse_token("ad2." + b64url("{\"room\":\"r\",\"id\":\"i\"}") + ".AAAA", tp, &err));
    CHECK(!parse_token("ad1.AAAA", tp, &err));
    CHECK(!parse_token("ad1." + b64url("{\"room\":\"r\"}") + ".AAAA", tp, &err)); // missing id
    CHECK(!parse_token("ad1." + b64url("{\"room\":\"r\",\"id\":\"i\",\"pub\":\"yes\"}") + ".AAAA", tp, &err));
    CHECK(!parse_token("ad1." + b64url("{\"room\":\"r\",\"id\":\"i\"}") + ".*", tp, &err));

    invite_info inv;
    const std::string invite = make_invite("192.0.2.10", 443, ca_b64, token);
    CHECK(parse_invite("  \r\n" + invite + "\n", inv, &err));
    CHECK(inv.host == "192.0.2.10" && inv.port == 443);
    CHECK(inv.ca_der == ca);
    CHECK(inv.ca_b64 == ca_b64);
    CHECK(inv.token == token);
    CHECK(inv.payload.room == "room1" && inv.payload.id == "alice-pc" && inv.payload.pub && inv.payload.sub);
    CHECK(inv.payload.exp == 1800000000);

    // Fingerprint: SHA-256 of the DER, lowercase hex grouped for display.
    const std::string fp = ca_fingerprint_hex(inv.ca_der);
    CHECK(fp.size() == 64);
    CHECK(fp.find_first_not_of("0123456789abcdef") == std::string::npos);
    CHECK(ca_fingerprint_hex(ca) == fp);
    CHECK(format_hex_groups(fp, 8).size() == 64 + 7);
    CHECK(ca_fingerprint_hex({}).empty());

    // Host forms.
    CHECK(parse_invite(make_invite("relay.example.org", 8443, ca_b64, token), inv, &err));
    CHECK(inv.host == "relay.example.org" && inv.port == 8443);
    CHECK(parse_invite(make_invite("[2001:db8::1]", 443, ca_b64, token), inv, &err));
    CHECK(inv.host == "[2001:db8::1]");
    CHECK(is_ip_literal("192.0.2.10"));
    CHECK(is_ip_literal("2001:db8::1"));
    CHECK(is_ip_literal("[2001:db8::1]"));
    CHECK(!is_ip_literal("relay.example.org"));
    CHECK(!is_ip_literal("192.0.2.999"));
    CHECK(strip_ipv6_brackets("[2001:db8::1]") == "2001:db8::1");
    CHECK(strip_ipv6_brackets("2001:db8::1") == "2001:db8::1");

    // Invite failures.
    CHECK(!parse_invite("AD2." + invite.substr(4), inv, &err)); // wrong prefix
    CHECK(!parse_invite("", inv, &err));
    CHECK(!parse_invite("AD1.***", inv, &err));
    CHECK(!parse_invite(make_invite("bad host!", 443, ca_b64, token), inv, &err));
    CHECK(!parse_invite(make_invite("192.0.2.10", 70000, ca_b64, token), inv, &err));
    CHECK(!parse_invite("AD1." + b64url("{\"v\":2,\"host\":\"h\",\"port\":443,\"ca\":\"" + ca_b64 + "\",\"token\":\"" + token + "\"}"), inv, &err));
    CHECK(!parse_invite(make_invite("192.0.2.10", 443, base64_encode(reinterpret_cast<const uint8_t*>("junk"), 4), token), inv, &err));
    CHECK(!parse_invite(make_invite("192.0.2.10", 443, base64_encode(leaf.data(), leaf.size()), token), inv, &err)); // not a CA
    CHECK(!parse_invite(make_invite("192.0.2.10", 443, ca_b64, "ad1.broken"), inv, &err));

    // Rebuild from persisted settings fields.
    invite_info rebuilt;
    CHECK(build_invite("[2001:db8::1]", 8443, ca_b64, token, rebuilt, &err));
    CHECK(rebuilt.host == "[2001:db8::1]" && rebuilt.port == 8443 && rebuilt.ca_der == ca && rebuilt.token == token);
    CHECK(rebuilt.payload.id == "alice-pc");
    CHECK(!build_invite("", 443, ca_b64, token, rebuilt, &err));
    CHECK(!build_invite("host", 0, ca_b64, token, rebuilt, &err));

    // Token masking never leaks credential material.
    const std::string masked = mask_token(token);
    CHECK(masked == "ad1.<redacted>");
    CHECK(masked.find(token.substr(4, 8)) == std::string::npos);
    CHECK(mask_token("other") == "<redacted>");
}

static void test_control_frames_protobuf()
{
    using namespace audiodrop::relay::v1;
    using namespace relay::frame;

    AuthRequest auth;
    auth.set_token("ad1.tok.sig");
    auth.set_device("Windows desktop");
    auth.set_proto_min(1);
    auth.set_proto_max(1);
    auth.set_caps(0);
    std::string body;
    CHECK(auth.SerializeToString(&body));
    std::vector<uint8_t> wire;
    std::string err;
    CHECK(encode_frame(kTypeAuth, reinterpret_cast<const uint8_t*>(body.data()), body.size(), wire, &err));
    frame_view fv;
    CHECK(parse_frame(wire.data(), wire.size(), fv, &err) == parse_status::ok && fv.type == kTypeAuth);
    AuthRequest auth2;
    CHECK(auth2.ParseFromArray(fv.body, (int)fv.body_len));
    CHECK(auth2.token() == "ad1.tok.sig" && auth2.device() == "Windows desktop");
    CHECK(auth2.proto_min() == 1 && auth2.proto_max() == 1 && auth2.caps() == 0);

    Welcome w;
    w.set_session_id(0x1122334455667788ull);
    w.set_heartbeat_ms(5000);
    w.set_max_frame_bytes(16384);
    w.mutable_grants()->set_pub(true);
    w.mutable_grants()->set_sub(true);
    StreamInfo* si = w.add_streams();
    si->set_stream_id(7);
    si->set_identity("bob");
    si->set_label("Desk mic");
    si->set_source_kind("mic");
    si->set_channels(2);
    si->set_frame_ms(10);
    si->set_bitrate_bps(160000);
    PeerInfo* pi = w.add_peers();
    pi->set_identity("bob");
    pi->set_device("Android");
    pi->mutable_grants()->set_pub(true);
    CHECK(w.SerializeToString(&body));
    CHECK(encode_frame(kTypeWelcome, reinterpret_cast<const uint8_t*>(body.data()), body.size(), wire, &err));
    CHECK(parse_frame(wire.data(), wire.size(), fv, &err) == parse_status::ok && fv.type == kTypeWelcome);
    Welcome w2;
    CHECK(w2.ParseFromArray(fv.body, (int)fv.body_len));
    CHECK(w2.session_id() == 0x1122334455667788ull && w2.heartbeat_ms() == 5000 && w2.max_frame_bytes() == 16384);
    CHECK(w2.has_grants() && w2.grants().pub() && w2.grants().sub());
    CHECK(w2.streams_size() == 1 && w2.streams(0).stream_id() == 7 && w2.streams(0).source_kind() == "mic");
    CHECK(w2.peers_size() == 1 && w2.peers(0).device() == "Android" && w2.peers(0).grants().pub());

    PublishRequest pr;
    pr.set_codec(CODEC_OPUS);
    pr.set_sample_rate(48000);
    pr.set_channels(2);
    pr.set_frame_ms(10);
    pr.set_bitrate_bps(160000);
    pr.set_label("Desktop");
    pr.set_source_kind("device");
    CHECK(pr.SerializeToString(&body) && pr.codec() == CODEC_OPUS);

    PublishResult res;
    res.set_stream_id(3);
    res.set_ok(false);
    res.set_reason("FORBIDDEN");
    CHECK(res.SerializeToString(&body));

    Subscribe sub;
    sub.add_add(1);
    sub.add_add(2);
    sub.add_remove(3);
    CHECK(sub.SerializeToString(&body));

    StreamEvent ev;
    ev.set_kind(StreamEvent::JOINED);
    ev.set_stream_id(9);
    ev.set_identity("carol");
    ev.mutable_stream()->set_stream_id(9);
    ev.mutable_stream()->set_source_kind("tone");
    CHECK(ev.SerializeToString(&body) && ev.kind() == StreamEvent::JOINED && ev.has_stream());

    Ping ping;
    ping.set_nonce(42);
    CHECK(ping.SerializeToString(&body));
    Pong pong;
    pong.set_nonce(42);
    CHECK(pong.SerializeToString(&body));

    Error e;
    e.set_code(Error::AUTH_FAILED);
    e.set_message("bad token");
    CHECK(e.SerializeToString(&body) && e.code() == Error::AUTH_FAILED);
    CHECK(Error::AUTH_FAILED == 2 && Error::REPLACED == 4 && Error::INTERNAL == 10);

    Unpublish up;
    up.set_stream_id(5);
    CHECK(up.SerializeToString(&body));
}

static void test_client_lifecycle_without_server()
{
    // Exercise the io thread, TLS context setup and reconnect path against a closed loopback port.
    const std::vector<uint8_t> ca = make_cert_der("Lifecycle Test CA", true);
    CHECK(!ca.empty());
    relay::invite_info inv;
    std::string err;
    CHECK(relay::build_invite("127.0.0.1", 1, base64_encode(ca.data(), ca.size()),
                              make_token("room", "tester", true, true, 1, 2), inv, &err));
    relay_client client("relay_frame_test");
    client.set_media_callback([](uint16_t, const uint8_t*, size_t) {});
    client.connect(inv);
    relay_client::snapshot_t snap;
    bool saw_reconnect = false;
    for (int i = 0; i < 300; ++i) { // up to 6 s (Windows loopback may retry SYN for ~2 s)
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
        snap = client.snapshot();
        if (snap.state == relay_client::state_t::reconnecting) {
            saw_reconnect = true;
            break;
        }
    }
    CHECK(saw_reconnect);
    CHECK(snap.last_error.find("connect failed") != std::string::npos);
    CHECK(snap.reconnect_in_ms >= 400 && snap.reconnect_in_ms <= 800);
    // The capture tap validates frames even when nothing is published.
    client.set_publish(true, "device", "test");
    client.push_published_frame(nullptr, 0, 0);
    client.disconnect();
    bool saw_disconnected = false;
    for (int i = 0; i < 200; ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
        if (client.snapshot().state == relay_client::state_t::disconnected) {
            saw_disconnected = true;
            break;
        }
    }
    CHECK(saw_disconnected);
    client.set_subscriptions({ 1, 2, 2, 0 });
    client.subscribe({ 3 }, { 1 });
    client.shutdown();
    CHECK(client.snapshot().state == relay_client::state_t::disconnected);
    client.set_publish(false, "", ""); // no-ops after shutdown
    client.disconnect();
    client.connect(inv);
    client.push_published_frame(nullptr, 0, 0);
}

static void test_publish_state_and_media_queue()
{
    using action_t = publish_state::result_plan::action_t;
    const publish_cfg c1 = publish_state::normalize(true, "device", "Desktop audio", "");
    const publish_cfg c2 = publish_state::normalize(true, "mic", "Phone mic", "");

    // Normal grant, then descriptor change while live (unpublish old + request new).
    {
        publish_state ps;
        auto p = ps.set_wanted(true, c1, true);
        CHECK(p.send_request && ps.in_flight() && ps.requested());
        CHECK(ps.sent() == c1);
        auto r = ps.on_result(true, 7, "");
        CHECK(r.action == action_t::granted && r.stream_id == 7);
        CHECK(ps.publishing() && ps.own_stream_id() == 7 && !ps.in_flight());
        auto p2 = ps.set_wanted(true, c2, true);
        CHECK(p2.unpublish_id == 7 && p2.drop_media && p2.send_request && ps.in_flight());
        CHECK(!ps.publishing() && ps.own_stream_id() == 0);
        auto r2 = ps.on_result(true, 9, "");
        CHECK(r2.action == action_t::granted && r2.stream_id == 9 && ps.publishing());
        // Own stream reported gone clears the live state.
        CHECK(!ps.on_own_stream_gone(8) && ps.publishing());
        CHECK(ps.on_own_stream_gone(9) && !ps.publishing() && ps.own_stream_id() == 0);
    }

    // Cancel while a request is in flight: the grant is released, not published.
    {
        publish_state ps;
        CHECK(ps.set_wanted(true, c1, true).send_request);
        auto off = ps.set_wanted(false, c1, true);
        CHECK(!off.send_request && off.drop_media && ps.in_flight());
        auto r = ps.on_result(true, 11, "");
        CHECK(r.action == action_t::stale_release && r.stream_id == 11 && !r.send_request);
        CHECK(!ps.publishing() && ps.own_stream_id() == 0 && !ps.in_flight());
        // Cancel while in flight and the request fails: nothing to report.
        CHECK(ps.set_wanted(true, c1, true).send_request);
        ps.set_wanted(false, c1, true);
        auto r2 = ps.on_result(false, 0, "rejected");
        CHECK(r2.action == action_t::stale_drop && !ps.requested());
    }

    // Off -> on while in flight must not send a second request; same config accepts the grant.
    {
        publish_state ps;
        CHECK(ps.set_wanted(true, c1, true).send_request);
        CHECK(!ps.set_wanted(false, c1, true).send_request);
        auto on = ps.set_wanted(true, c1, true);
        CHECK(!on.send_request && ps.in_flight());
        auto r = ps.on_result(true, 12, "");
        CHECK(r.action == action_t::granted && r.stream_id == 12 && ps.publishing());
    }

    // Source change while in flight: stale grant released, then the wanted config requested.
    {
        publish_state ps;
        CHECK(ps.set_wanted(true, c1, true).send_request);
        CHECK(!ps.set_wanted(true, c2, true).send_request);
        auto r = ps.on_result(true, 13, "");
        CHECK(r.action == action_t::stale_release && r.stream_id == 13 && r.send_request);
        CHECK(ps.in_flight() && ps.sent() == c2 && !ps.publishing());
        auto r2 = ps.on_result(true, 14, "");
        CHECK(r2.action == action_t::granted && r2.stream_id == 14);
    }

    // Stale failure for an older config retries the config wanted now.
    {
        publish_state ps;
        CHECK(ps.set_wanted(true, c1, true).send_request);
        ps.set_wanted(true, c2, true);
        auto r = ps.on_result(false, 0, "rejected");
        CHECK(r.action == action_t::stale_retry && r.send_request && ps.in_flight());
        CHECK(ps.sent() == c2);
    }

    // Current rejection and ok=true with an invalid stream id.
    {
        publish_state ps;
        CHECK(ps.set_wanted(true, c1, true).send_request);
        auto r = ps.on_result(false, 0, "stream already active");
        CHECK(r.action == action_t::rejected && !r.invalid_stream_id && ps.last_error() == "stream already active");
        CHECK(!ps.publishing() && !ps.in_flight());
        CHECK(ps.set_wanted(true, c1, true).send_request);
        auto r2 = ps.on_result(true, 0, "");
        CHECK(r2.action == action_t::rejected && r2.invalid_stream_id && !ps.publishing());
        // Unsolicited/duplicate grant is released without a new request.
        auto r3 = ps.on_result(true, 21, "");
        CHECK(r3.action == action_t::stale_release && r3.stream_id == 21 && !r3.send_request);
    }

    // Duplicate success for the stream we already own (live) is ignored: releasing it would
    // UNPUBLISH the live stream behind publish_state's back. Other ids still go to stale_release.
    {
        publish_state ps;
        CHECK(ps.set_wanted(true, c1, true).send_request);
        auto r = ps.on_result(true, 30, "");
        CHECK(r.action == action_t::granted && r.stream_id == 30 && ps.publishing());
        auto dup = ps.on_result(true, 30, "");
        CHECK(dup.action == action_t::ignored && dup.stream_id == 0 && ps.publishing() && ps.own_stream_id() == 30);
        auto other = ps.on_result(true, 31, "");
        CHECK(other.action == action_t::stale_release && other.stream_id == 31 && ps.publishing());
    }

    // Session loss keeps the wish; the next session replays it once.
    {
        publish_state ps;
        CHECK(ps.set_wanted(true, c1, true).send_request);
        ps.on_session_lost();
        CHECK(ps.requested() && !ps.in_flight() && !ps.publishing());
        publish_cfg out;
        CHECK(ps.on_session_ready(true, out) && out == c1 && ps.in_flight());
        CHECK(!ps.on_session_ready(true, out));
        ps.on_session_lost();
        CHECK(!ps.on_session_ready(false, out)); // no publish grant -> no request
        // Descriptor change while not connected only updates the wish.
        auto p = ps.set_wanted(true, c2, false);
        CHECK(!p.send_request && !ps.in_flight());
        CHECK(ps.on_session_ready(true, out) && out == c2);
        // Label is truncated to 48 UTF-8 bytes without splitting a code point.
        const publish_cfg longc = publish_state::normalize(true, "device", std::string(60, 'a'), "");
        CHECK(longc.label.size() == 48);
        CHECK(ps.set_wanted(true, longc, false).send_request == false);
    }

    // Bounded drop-oldest media queue + validation + MEDIA wire encoding.
    {
        media_queue q(3);
        uint8_t f[17];
        for (int i = 0; i < 5; ++i) {
            pcm_v2::write_header(f, static_cast<uint32_t>(i), 0, pcm_v2::kFlagOpus, 3);
            f[14] = 1;
            f[15] = 2;
            f[16] = 3;
            CHECK(q.push(f, sizeof(f), pcm_v2::kFlagOpus));
        }
        CHECK(q.dropped() == 2);
        CHECK(!q.push(nullptr, 0, 0) && q.ignored() == 1);
        CHECK(!q.push(f, sizeof(f), 0) && q.ignored() == 2); // missing Opus flag
        std::vector<uint8_t> wire;
        CHECK(q.pop_wire(42, wire));
        CHECK(wire.size() == 5 + 2 + 14 + 3);
        CHECK(wire[4] == frame::kTypeMedia);
        CHECK(frame::read_u16le(wire.data() + 5) == 42);
        pcm_v2::header h;
        CHECK(pcm_v2::parse_header(wire.data() + 7, wire.size() - 7, h) && h.seq == 2);
        q.clear();
        CHECK(q.empty() && !q.pop_wire(1, wire));
    }

    // Shared helpers.
    CHECK(frame::error_code_retryable(3) && frame::error_code_retryable(6) && frame::error_code_retryable(9));
    CHECK(!frame::error_code_retryable(1) && !frame::error_code_retryable(2) && !frame::error_code_retryable(4) &&
          !frame::error_code_retryable(5) && !frame::error_code_retryable(7) && !frame::error_code_retryable(8) &&
          !frame::error_code_retryable(10));
    CHECK(std::string(frame::error_code_name(2)) == "AUTH_FAILED");
    CHECK(valid_utf8("h\xC3\xA9llo") && !valid_utf8("\xFF"));
    CHECK(truncate_utf8_bytes("\xC3\xA9\xC3\xA9", 3) == "\xC3\xA9");
    CHECK(sanitize_device("  phone  ") == "phone");
}

int main()
{
    test_frame_codec();
    test_media_body();
    test_reconnect_backoff();
    test_base64();
    test_flat_json();
    test_token_and_invite();
    test_control_frames_protobuf();
    test_client_lifecycle_without_server();
    test_publish_state_and_media_queue();
    if (g_failures == 0) {
        std::printf("relay_frame_test: all passed (%d checks)\n", g_checks);
        return 0;
    }
    std::fprintf(stderr, "relay_frame_test: %d of %d checks FAILED\n", g_failures, g_checks);
    return 1;
}
