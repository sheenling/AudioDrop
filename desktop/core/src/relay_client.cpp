/*
   AudioDrop Relay client (ARP/1) — pure framing/invite helpers and the TLS/TCP client.
   See relay_client.hpp for the contract and docs/18-server-relay-plan.md §4–§5.
*/

#include "relay_client.hpp"
#include "relay_publish.hpp"

#include "pre_asio.hpp"
#include <asio.hpp>
#include <asio/ssl.hpp>

#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>
#include <openssl/x509v3.h>

#include "relay.pb.h"

#include <spdlog/spdlog.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <iterator>
#include <mutex>
#include <random>
#include <set>
#include <thread>
#include <utility>

namespace relay {

// ================================================================ framing helpers
namespace frame {

uint16_t read_u16le(const uint8_t* p)
{
    return (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
}

uint32_t read_u32le(const uint8_t* p)
{
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

void write_u16le(uint8_t* p, uint16_t v)
{
    p[0] = (uint8_t)(v & 0xFF);
    p[1] = (uint8_t)((v >> 8) & 0xFF);
}

void write_u32le(uint8_t* p, uint32_t v)
{
    p[0] = (uint8_t)(v & 0xFF);
    p[1] = (uint8_t)((v >> 8) & 0xFF);
    p[2] = (uint8_t)((v >> 16) & 0xFF);
    p[3] = (uint8_t)((v >> 24) & 0xFF);
}

static void set_err(std::string* error, const std::string& msg)
{
    if (error) {
        *error = msg;
    }
}

bool encode_frame(uint8_t type, const uint8_t* body, size_t body_len, std::vector<uint8_t>& out, std::string* error)
{
    if (body_len > 0 && !body) {
        set_err(error, "null frame body");
        return false;
    }
    const size_t len = 1 + body_len; // value of the u32le length field
    if (len > kMaxFrameLen) {
        set_err(error, "frame length exceeds 16384");
        return false;
    }
    if (type == kTypeMedia && len > kMaxMediaFrameLen) {
        set_err(error, "MEDIA frame exceeds 1500 bytes");
        return false;
    }
    out.resize(4 + len);
    write_u32le(out.data(), (uint32_t)len);
    out[4] = type;
    if (body_len > 0) {
        std::memcpy(out.data() + 5, body, body_len);
    }
    return true;
}

parse_status parse_frame(const uint8_t* data, size_t avail, frame_view& out, std::string* error)
{
    if (!data && avail > 0) {
        set_err(error, "null frame data");
        return parse_status::invalid;
    }
    if (avail < 4) {
        return parse_status::need_more;
    }
    const uint32_t len = read_u32le(data);
    if (len < 1) {
        set_err(error, "frame length must be at least 1");
        return parse_status::invalid;
    }
    if (len > kMaxFrameLen) {
        set_err(error, "frame length exceeds 16384");
        return parse_status::invalid;
    }
    if (avail < 5) {
        return parse_status::need_more;
    }
    const uint8_t type = data[4];
    if (type == kTypeMedia && len > kMaxMediaFrameLen) {
        set_err(error, "MEDIA frame exceeds 1500 bytes");
        return parse_status::invalid;
    }
    const size_t total = 4 + (size_t)len;
    if (avail < total) {
        return parse_status::need_more;
    }
    out.type = type;
    out.body = data + 5;
    out.body_len = (size_t)len - 1;
    out.total_len = total;
    return parse_status::ok;
}

bool encode_media_body(uint16_t stream_id, const uint8_t* v2_frame, size_t v2_frame_len,
                       std::vector<uint8_t>& out, std::string* error)
{
    if (stream_id == 0) {
        set_err(error, "stream id 0 is reserved");
        return false;
    }
    if (!v2_frame || v2_frame_len < pcm_v2::kHeaderSize) {
        set_err(error, "missing v2 frame header");
        return false;
    }
    pcm_v2::header h;
    if (!pcm_v2::parse_header(v2_frame, v2_frame_len, h)) {
        set_err(error, "invalid v2 frame header");
        return false;
    }
    if ((h.flags & pcm_v2::kFlagOpus) == 0) {
        set_err(error, "v2 frame is not Opus (flags bit3 clear)");
        return false;
    }
    if (h.payload_len < 1) {
        set_err(error, "empty Opus payload");
        return false;
    }
    if (v2_frame_len != (size_t)pcm_v2::kHeaderSize + h.payload_len) {
        set_err(error, "v2 frame length does not match payload_len");
        return false;
    }
    if (kMediaStreamIdBytes + v2_frame_len > kMaxMediaBody) {
        set_err(error, "MEDIA body exceeds 1500-byte frame limit");
        return false;
    }
    out.resize(kMediaStreamIdBytes + v2_frame_len);
    write_u16le(out.data(), stream_id);
    std::memcpy(out.data() + kMediaStreamIdBytes, v2_frame, v2_frame_len);
    return true;
}

bool decode_media_body(const uint8_t* body, size_t len, uint16_t& stream_id, pcm_v2::header& hdr,
                       const uint8_t*& opus, size_t& opus_len, std::string* error)
{
    if (!body || len < kMediaStreamIdBytes + pcm_v2::kHeaderSize) {
        set_err(error, "MEDIA body too short");
        return false;
    }
    stream_id = read_u16le(body);
    if (stream_id == 0) {
        set_err(error, "MEDIA stream id 0");
        return false;
    }
    const uint8_t* v2 = body + kMediaStreamIdBytes;
    const size_t v2_len = len - kMediaStreamIdBytes;
    if (!pcm_v2::parse_header(v2, v2_len, hdr)) {
        set_err(error, "invalid v2 header in MEDIA body");
        return false;
    }
    if ((hdr.flags & pcm_v2::kFlagOpus) == 0) {
        set_err(error, "MEDIA frame is not Opus (flags bit3 clear)");
        return false;
    }
    if (hdr.payload_len < 1) {
        set_err(error, "empty Opus payload in MEDIA body");
        return false;
    }
    if (v2_len != (size_t)pcm_v2::kHeaderSize + hdr.payload_len) {
        set_err(error, "MEDIA payload length mismatch");
        return false;
    }
    opus = v2 + pcm_v2::kHeaderSize;
    opus_len = hdr.payload_len;
    return true;
}

uint32_t reconnect_delay_ms(int attempt, float jitter01)
{
    if (attempt < 0) {
        attempt = 0;
    }
    if (attempt > 4) {
        attempt = 4;
    }
    double base = 500.0 * (double)(1u << attempt); // 500, 1000, 2000, 4000, 8000
    if (base > 8000.0) {
        base = 8000.0;
    }
    if (!(jitter01 >= 0.0f)) {
        jitter01 = 0.0f;
    }
    if (jitter01 > 1.0f) {
        jitter01 = 1.0f;
    }
    double d = base * (0.8 + 0.4 * (double)jitter01);
    if (d > 8000.0) {
        d = 8000.0;
    }
    return (uint32_t)(d + 0.5);
}

} // namespace frame

// ================================================================ base64
static const char* kBase64Std = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
static const char* kBase64Url = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

std::string base64_encode(const uint8_t* data, size_t len)
{
    std::string out;
    out.reserve((len + 2) / 3 * 4);
    size_t i = 0;
    while (i + 3 <= len) {
        const uint32_t v = ((uint32_t)data[i] << 16) | ((uint32_t)data[i + 1] << 8) | data[i + 2];
        out.push_back(kBase64Std[(v >> 18) & 63]);
        out.push_back(kBase64Std[(v >> 12) & 63]);
        out.push_back(kBase64Std[(v >> 6) & 63]);
        out.push_back(kBase64Std[v & 63]);
        i += 3;
    }
    const size_t rem = len - i;
    if (rem == 1) {
        const uint32_t v = (uint32_t)data[i] << 16;
        out.push_back(kBase64Std[(v >> 18) & 63]);
        out.push_back(kBase64Std[(v >> 12) & 63]);
        out.push_back('=');
        out.push_back('=');
    } else if (rem == 2) {
        const uint32_t v = ((uint32_t)data[i] << 16) | ((uint32_t)data[i + 1] << 8);
        out.push_back(kBase64Std[(v >> 18) & 63]);
        out.push_back(kBase64Std[(v >> 12) & 63]);
        out.push_back(kBase64Std[(v >> 6) & 63]);
        out.push_back('=');
    }
    return out;
}

static int b64_value(unsigned char c, bool url)
{
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+' || (url && c == '-')) return 62;
    if (c == '/' || (url && c == '_')) return 63;
    return -1;
}

bool base64_decode(const std::string& in, std::vector<uint8_t>& out, bool url, std::string* error)
{
    out.clear();
    uint32_t acc = 0;
    int bits = 0;
    size_t chars = 0;
    bool pad = false;
    for (unsigned char c : in) {
        if (c == ' ' || c == '\r' || c == '\n' || c == '\t') {
            continue;
        }
        if (c == '=') {
            pad = true;
            continue;
        }
        if (pad) {
            if (error) *error = "invalid base64: data after padding";
            return false;
        }
        const int v = b64_value(c, url);
        if (v < 0) {
            if (error) *error = "invalid base64 character";
            return false;
        }
        acc = (acc << 6) | (uint32_t)v;
        bits += 6;
        ++chars;
        if (bits >= 8) {
            bits -= 8;
            out.push_back((uint8_t)((acc >> bits) & 0xFF));
        }
    }
    if (chars % 4 == 1 || bits >= 6) {
        if (error) *error = "invalid base64 length";
        return false;
    }
    if (bits > 0 && (acc & ((1u << bits) - 1)) != 0) {
        if (error) *error = "non-zero base64 padding bits";
        return false;
    }
    return true;
}

// ================================================================ flat JSON reader
namespace {

struct json_reader {
    const std::string& s;
    size_t pos = 0;
    std::string* err;

    void skip_ws()
    {
        while (pos < s.size() && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\r' || s[pos] == '\n')) {
            ++pos;
        }
    }
    bool fail(const std::string& msg)
    {
        if (err) *err = "JSON: " + msg + " at offset " + std::to_string(pos);
        return false;
    }
    static bool append_utf8(std::string& out, uint32_t cp)
    {
        if (cp <= 0x7F) {
            out.push_back((char)cp);
        } else if (cp <= 0x7FF) {
            out.push_back((char)(0xC0 | (cp >> 6)));
            out.push_back((char)(0x80 | (cp & 0x3F)));
        } else if (cp <= 0xFFFF) {
            if (cp >= 0xD800 && cp <= 0xDFFF) return false;
            out.push_back((char)(0xE0 | (cp >> 12)));
            out.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char)(0x80 | (cp & 0x3F)));
        } else if (cp <= 0x10FFFF) {
            out.push_back((char)(0xF0 | (cp >> 18)));
            out.push_back((char)(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char)(0x80 | (cp & 0x3F)));
        } else {
            return false;
        }
        return true;
    }
    bool hex4(uint32_t& v)
    {
        if (pos + 4 > s.size()) return false;
        v = 0;
        for (int i = 0; i < 4; ++i) {
            char c = s[pos + i];
            v <<= 4;
            if (c >= '0' && c <= '9') v |= (uint32_t)(c - '0');
            else if (c >= 'a' && c <= 'f') v |= (uint32_t)(c - 'a' + 10);
            else if (c >= 'A' && c <= 'F') v |= (uint32_t)(c - 'A' + 10);
            else return false;
        }
        pos += 4;
        return true;
    }
    bool parse_string(std::string& out)
    {
        if (pos >= s.size() || s[pos] != '"') return fail("expected string");
        ++pos;
        out.clear();
        while (pos < s.size()) {
            unsigned char c = (unsigned char)s[pos++];
            if (c == '"') return true;
            if (c < 0x20) return fail("control character in string");
            if (c != '\\') {
                out.push_back((char)c);
                continue;
            }
            if (pos >= s.size()) return fail("unterminated escape");
            char e = s[pos++];
            switch (e) {
            case '"': out.push_back('"'); break;
            case '\\': out.push_back('\\'); break;
            case '/': out.push_back('/'); break;
            case 'b': out.push_back('\b'); break;
            case 'f': out.push_back('\f'); break;
            case 'n': out.push_back('\n'); break;
            case 'r': out.push_back('\r'); break;
            case 't': out.push_back('\t'); break;
            case 'u': {
                uint32_t cp = 0;
                if (!hex4(cp)) return fail("bad \\u escape");
                if (cp >= 0xD800 && cp <= 0xDBFF) {
                    if (pos + 2 > s.size() || s[pos] != '\\' || s[pos + 1] != 'u') return fail("missing low surrogate");
                    pos += 2;
                    uint32_t lo = 0;
                    if (!hex4(lo) || lo < 0xDC00 || lo > 0xDFFF) return fail("bad low surrogate");
                    cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                }
                if (!append_utf8(out, cp)) return fail("invalid code point");
                break;
            }
            default: return fail("unknown escape");
            }
        }
        return fail("unterminated string");
    }
    bool parse_number(json_scalar& out)
    {
        const size_t start = pos;
        if (pos < s.size() && s[pos] == '-') ++pos;
        size_t digits = 0;
        while (pos < s.size() && s[pos] >= '0' && s[pos] <= '9') { ++pos; ++digits; }
        if (digits == 0) return fail("bad number");
        if (pos < s.size() && s[pos] == '.') {
            ++pos;
            size_t frac = 0;
            while (pos < s.size() && s[pos] >= '0' && s[pos] <= '9') { ++pos; ++frac; }
            if (frac == 0) return fail("bad number fraction");
        }
        if (pos < s.size() && (s[pos] == 'e' || s[pos] == 'E')) {
            ++pos;
            if (pos < s.size() && (s[pos] == '+' || s[pos] == '-')) ++pos;
            size_t ex = 0;
            while (pos < s.size() && s[pos] >= '0' && s[pos] <= '9') { ++pos; ++ex; }
            if (ex == 0) return fail("bad number exponent");
        }
        out.kind = json_scalar::number_v;
        out.str = s.substr(start, pos - start);
        out.num = std::strtod(out.str.c_str(), nullptr);
        return true;
    }
};

} // namespace

bool json_scalar::as_int(int64_t& v) const
{
    if (kind != number_v) return false;
    if (!std::isfinite(num) || num != std::floor(num) || num < -9007199254740992.0 || num > 9007199254740992.0) {
        return false;
    }
    v = (int64_t)num;
    return true;
}

bool parse_flat_json(const std::string& text, std::map<std::string, json_scalar>& out, std::string* error)
{
    out.clear();
    json_reader r{ text, 0, error };
    r.skip_ws();
    if (r.pos >= text.size() || text[r.pos] != '{') return r.fail("expected '{'");
    ++r.pos;
    r.skip_ws();
    if (r.pos < text.size() && text[r.pos] == '}') {
        ++r.pos;
    } else {
        for (;;) {
            r.skip_ws();
            std::string key;
            if (!r.parse_string(key)) return false;
            r.skip_ws();
            if (r.pos >= text.size() || text[r.pos] != ':') return r.fail("expected ':'");
            ++r.pos;
            r.skip_ws();
            json_scalar val;
            if (r.pos >= text.size()) return r.fail("unexpected end");
            char c = text[r.pos];
            if (c == '"') {
                val.kind = json_scalar::string_v;
                if (!r.parse_string(val.str)) return false;
            } else if (c == '-' || (c >= '0' && c <= '9')) {
                if (!r.parse_number(val)) return false;
            } else if (text.compare(r.pos, 4, "true") == 0) {
                val.kind = json_scalar::bool_v;
                val.b = true;
                r.pos += 4;
            } else if (text.compare(r.pos, 5, "false") == 0) {
                val.kind = json_scalar::bool_v;
                val.b = false;
                r.pos += 5;
            } else if (text.compare(r.pos, 4, "null") == 0) {
                val.kind = json_scalar::null_v;
                r.pos += 4;
            } else {
                return r.fail("unsupported value");
            }
            out[key] = std::move(val);
            r.skip_ws();
            if (r.pos >= text.size()) return r.fail("unterminated object");
            if (text[r.pos] == ',') {
                ++r.pos;
                continue;
            }
            if (text[r.pos] == '}') {
                ++r.pos;
                break;
            }
            return r.fail("expected ',' or '}'");
        }
    }
    r.skip_ws();
    if (r.pos != text.size()) return r.fail("trailing characters after object");
    return true;
}

// ================================================================ invite / token helpers
namespace {

void set_error(std::string* error, const std::string& msg)
{
    if (error) *error = msg;
}

bool valid_host_name(const std::string& raw)
{
    const std::string host = strip_ipv6_brackets(raw);
    if (host.empty() || host.size() > 253) return false;
    if (is_ip_literal(host)) return true;
    // DNS name: dot-separated labels of letters/digits/hyphen.
    size_t start = 0;
    size_t end = host.size();
    if (end > 0 && host[end - 1] == '.') --end; // trailing root dot allowed
    if (end == 0) return false;
    for (size_t i = start; i <= end; ++i) {
        if (i == end || host[i] == '.') {
            const size_t label_len = i - start;
            if (label_len == 0 || label_len > 63) return false;
            if (host[start] == '-' || host[i - 1] == '-') return false;
            for (size_t k = start; k < i; ++k) {
                const unsigned char c = (unsigned char)host[k];
                const bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-';
                if (!ok) return false;
            }
            start = i + 1;
        }
    }
    return true;
}

bool validate_ca_der(const std::vector<uint8_t>& der, std::string* error)
{
    if (der.empty()) {
        set_error(error, "CA certificate is empty");
        return false;
    }
    const unsigned char* p = der.data();
    X509* cert = d2i_X509(nullptr, &p, (long)der.size());
    if (!cert) {
        ERR_clear_error();
        set_error(error, "CA is not a valid DER certificate");
        return false;
    }
    const bool consumed_all = (p == der.data() + der.size());
    const bool is_ca = X509_check_ca(cert) > 0;
    X509_free(cert);
    ERR_clear_error();
    if (!consumed_all) {
        set_error(error, "CA certificate has trailing data");
        return false;
    }
    if (!is_ca) {
        set_error(error, "CA certificate is not a CA (basicConstraints CA:FALSE)");
        return false;
    }
    return true;
}

} // namespace

bool is_ip_literal(const std::string& host)
{
    const std::string h = strip_ipv6_brackets(host);
    if (h.empty()) return false;
    asio::error_code ec;
    asio::ip::make_address(h, ec);
    return !ec;
}

std::string strip_ipv6_brackets(const std::string& host)
{
    if (host.size() >= 2 && host.front() == '[' && host.back() == ']') {
        return host.substr(1, host.size() - 2);
    }
    return host;
}

std::string ca_fingerprint_hex(const std::vector<uint8_t>& der)
{
    unsigned char md[EVP_MAX_MD_SIZE];
    unsigned int md_len = 0;
    if (der.empty() || EVP_Digest(der.data(), der.size(), md, &md_len, EVP_sha256(), nullptr) != 1) {
        return {};
    }
    static const char* hex = "0123456789abcdef";
    std::string out;
    out.reserve(md_len * 2);
    for (unsigned int i = 0; i < md_len; ++i) {
        out.push_back(hex[md[i] >> 4]);
        out.push_back(hex[md[i] & 15]);
    }
    return out;
}

std::string format_hex_groups(const std::string& hex, size_t group)
{
    if (group == 0) group = 8;
    std::string out;
    for (size_t i = 0; i < hex.size(); ++i) {
        if (i > 0 && i % group == 0) out.push_back(' ');
        out.push_back(hex[i]);
    }
    return out;
}

std::string mask_token(const std::string& token)
{
    if (token.compare(0, 4, "ad1.") == 0) {
        return "ad1.<redacted>";
    }
    return "<redacted>";
}

bool parse_token(const std::string& token, token_payload& out, std::string* error)
{
    out = token_payload{};
    // Split into exactly three dot-separated parts: ad1.<payload>.<sig>.
    const size_t d1 = token.find('.');
    const size_t d2 = (d1 == std::string::npos) ? std::string::npos : token.find('.', d1 + 1);
    if (d1 == std::string::npos || d2 == std::string::npos || token.find('.', d2 + 1) != std::string::npos) {
        set_error(error, "token must have the form ad1.<payload>.<signature>");
        return false;
    }
    if (token.compare(0, d1, "ad1") != 0) {
        set_error(error, "token must start with ad1.");
        return false;
    }
    const std::string payload_b64 = token.substr(d1 + 1, d2 - d1 - 1);
    const std::string sig_b64 = token.substr(d2 + 1);
    if (payload_b64.empty() || sig_b64.empty()) {
        set_error(error, "token payload or signature is empty");
        return false;
    }
    std::vector<uint8_t> payload_bytes;
    std::string err;
    if (!base64_decode(payload_b64, payload_bytes, true, &err)) {
        set_error(error, "token payload: " + err);
        return false;
    }
    std::vector<uint8_t> sig_bytes;
    if (!base64_decode(sig_b64, sig_bytes, true, &err) || sig_bytes.empty()) {
        set_error(error, "token signature is not valid base64url");
        return false;
    }
    std::map<std::string, json_scalar> obj;
    if (!parse_flat_json(std::string(payload_bytes.begin(), payload_bytes.end()), obj, &err)) {
        set_error(error, "token payload: " + err);
        return false;
    }
    auto get_str = [&](const char* key, std::string& dst, bool required) -> bool {
        auto it = obj.find(key);
        if (it == obj.end()) {
            if (required) {
                set_error(error, std::string("token payload is missing '") + key + "'");
                return false;
            }
            return true;
        }
        if (it->second.kind != json_scalar::string_v) {
            set_error(error, std::string("token payload '") + key + "' must be a string");
            return false;
        }
        dst = it->second.str;
        return true;
    };
    auto get_bool = [&](const char* key, bool& dst) -> bool {
        auto it = obj.find(key);
        if (it == obj.end()) return true;
        if (it->second.kind != json_scalar::bool_v) {
            set_error(error, std::string("token payload '") + key + "' must be a boolean");
            return false;
        }
        dst = it->second.b;
        return true;
    };
    auto get_int = [&](const char* key, int64_t& dst) -> bool {
        auto it = obj.find(key);
        if (it == obj.end()) return true;
        if (!it->second.as_int(dst)) {
            set_error(error, std::string("token payload '") + key + "' must be an integer");
            return false;
        }
        return true;
    };
    if (!get_str("room", out.room, true) || !get_str("id", out.id, true) || !get_bool("pub", out.pub) ||
        !get_bool("sub", out.sub) || !get_int("iat", out.iat) || !get_int("exp", out.exp)) {
        return false;
    }
    if (out.room.empty() || out.id.empty()) {
        set_error(error, "token payload has an empty room or identity");
        return false;
    }
    return true;
}

bool build_invite(const std::string& host, uint16_t port, const std::string& ca_b64,
                  const std::string& token, invite_info& out, std::string* error)
{
    out = invite_info{};
    if (!valid_host_name(host)) {
        set_error(error, "server host is empty or invalid");
        return false;
    }
    if (port == 0) {
        set_error(error, "server port must be 1..65535");
        return false;
    }
    std::vector<uint8_t> der;
    std::string err;
    if (!base64_decode(ca_b64, der, false, &err)) {
        set_error(error, "ca: " + err);
        return false;
    }
    if (!validate_ca_der(der, error)) return false;
    token_payload payload;
    if (!parse_token(token, payload, error)) return false;

    out.host = host;
    out.port = port;
    out.ca_der = std::move(der);
    out.ca_b64 = base64_encode(out.ca_der.data(), out.ca_der.size());
    out.token = token;
    out.payload = std::move(payload);
    return true;
}

bool parse_invite(const std::string& text, invite_info& out, std::string* error)
{
    out = invite_info{};
    const std::string s = trim_ascii(text);
    if (s.compare(0, 4, "AD1.") != 0) {
        set_error(error, "invite code must start with AD1.");
        return false;
    }
    std::vector<uint8_t> json_bytes;
    std::string err;
    if (!base64_decode(s.substr(4), json_bytes, true, &err)) {
        set_error(error, "invite: " + err);
        return false;
    }
    std::map<std::string, json_scalar> obj;
    if (!parse_flat_json(std::string(json_bytes.begin(), json_bytes.end()), obj, &err)) {
        set_error(error, "invite: " + err);
        return false;
    }
    auto it = obj.find("v");
    int64_t v = 0;
    if (it == obj.end() || !it->second.as_int(v)) {
        set_error(error, "invite is missing version 'v'");
        return false;
    }
    if (v != 1) {
        set_error(error, "unsupported invite version " + std::to_string(v));
        return false;
    }
    it = obj.find("host");
    if (it == obj.end() || it->second.kind != json_scalar::string_v) {
        set_error(error, "invite is missing 'host'");
        return false;
    }
    const std::string host = it->second.str;
    int64_t port = 443;
    it = obj.find("port");
    if (it != obj.end()) {
        if (!it->second.as_int(port)) {
            set_error(error, "invite 'port' must be an integer");
            return false;
        }
    }
    if (port < 1 || port > 65535) {
        set_error(error, "invite 'port' is out of range");
        return false;
    }
    it = obj.find("ca");
    if (it == obj.end() || it->second.kind != json_scalar::string_v) {
        set_error(error, "invite is missing 'ca'");
        return false;
    }
    const std::string ca_b64 = it->second.str;
    it = obj.find("token");
    if (it == obj.end() || it->second.kind != json_scalar::string_v) {
        set_error(error, "invite is missing 'token'");
        return false;
    }
    return build_invite(host, (uint16_t)port, ca_b64, it->second.str, out, error);
}

// ================================================================ TLS/TCP client
struct relay_client::impl {
    using tcp = asio::ip::tcp;
    using steady_timer = asio::steady_timer;
    using clock = std::chrono::steady_clock;

    struct conn {
        asio::ssl::stream<tcp::socket> ssl;
        tcp::resolver resolver;
        std::array<uint8_t, 5> hdr{};
        std::vector<uint8_t> read_body;

        conn(asio::io_context& io, asio::ssl::context& ctx) : ssl(io, ctx), resolver(io) {}
    };

    static constexpr auto kAttemptTimeout = std::chrono::seconds(15);
    static constexpr auto kTickInterval = std::chrono::milliseconds(500);
    // Upper bound for queued outbound control frames (normal traffic is a handful: PING/PONG,
    // SUBSCRIBE diffs, PUBLISH_REQ/RESULT). Exceeding it means the peer floods control frames
    // faster than the writer drains them (a PING flood queues one PONG each) -> drop the link.
    static constexpr size_t kMaxControlQueue = 256;

    explicit impl(std::string device)
        : device_name_(std::move(device)),
          ioc_(),
          tick_timer_(ioc_),
          attempt_timer_(ioc_),
          reconnect_timer_(ioc_)
    {
        tick_timer_.expires_after(kTickInterval);
        tick_timer_.async_wait([this](const asio::error_code& ec) {
            if (!ec) tick();
        });
        thread_ = std::thread([this] {
            try {
                ioc_.run();
            } catch (const std::exception& e) {
                spdlog::error("relay: io thread exception: {}", e.what());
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
    }

    void do_shutdown_io()
    {
        ++gen_;
        attempt_timer_.cancel();
        reconnect_timer_.cancel();
        auto old = conn_;
        conn_.reset();
        close_socket(old);
        publish_active_.store(false, std::memory_order_release);
        writing_ = false;
        {
            std::lock_guard<std::mutex> lk(write_mu_);
            ctrl_q_.clear();
        }
        media_q_.clear();
        std::lock_guard<std::mutex> lk(mu_);
        ps_.on_session_lost();
        state_ = state_t::disconnected;
        grants_pub_ = grants_sub_ = false;
        session_id_ = 0;
        streams_.clear();
        peers_.clear();
        rtt_ms_ = -1;
        reconnect_in_ms_ = 0;
    }

    // ---------------------------------------------------------- helpers
    static void close_socket(const std::shared_ptr<conn>& c)
    {
        if (!c) return;
        asio::error_code ec;
        c->resolver.cancel();
        c->ssl.next_layer().shutdown(tcp::socket::shutdown_both, ec);
        ec.clear();
        c->ssl.next_layer().close(ec);
    }

    static std::string drain_openssl_errors()
    {
        std::string out;
        char buf[256];
        unsigned long e = 0;
        while ((e = ERR_get_error()) != 0) {
            ERR_error_string_n(e, buf, sizeof(buf));
            if (!out.empty()) out += "; ";
            out += buf;
        }
        return out;
    }

    static std::string describe_tls_failure(SSL* ssl, const std::string& what, const asio::error_code& ec)
    {
        std::string r = what;
        if (!ec.message().empty()) {
            r += ": " + ec.message();
        }
        if (ssl) {
            const long vr = SSL_get_verify_result(ssl);
            if (vr != X509_V_OK) {
                r += " [certificate verify failed: ";
                r += X509_verify_cert_error_string(vr);
                r += "]";
            }
        }
        const std::string oe = drain_openssl_errors();
        if (!oe.empty()) {
            r += " [" + oe + "]";
        }
        return r;
    }

    static bool setup_tls_context(asio::ssl::context& ctx, const invite_info& inv, std::string& err)
    {
        SSL_CTX* h = ctx.native_handle();
        if (!h) {
            err = "TLS context allocation failed";
            return false;
        }
        if (SSL_CTX_set_min_proto_version(h, TLS1_2_VERSION) != 1) {
            err = "cannot require TLS 1.2+";
            return false;
        }
        // TLS 1.2: AEAD suites only (ECDHE + AES-GCM / CHACHA20-POLY1305).
        static const char* kCiphers12 =
            "ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:"
            "ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-GCM-SHA384:"
            "ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305";
        if (SSL_CTX_set_cipher_list(h, kCiphers12) != 1) {
            err = "cannot restrict TLS 1.2 cipher suites";
            ERR_clear_error();
            return false;
        }
        // TLS 1.3 suites are AEAD by definition; pin the standard three explicitly.
        if (SSL_CTX_set_ciphersuites(h,
                                     "TLS_AES_256_GCM_SHA384:TLS_CHACHA20_POLY1305_SHA256:"
                                     "TLS_AES_128_GCM_SHA256") != 1) {
            err = "cannot restrict TLS 1.3 cipher suites";
            ERR_clear_error();
            return false;
        }
        // Trust ONLY the imported CA. A fresh SSL_CTX store is empty (system roots are never loaded).
        if (inv.ca_der.empty()) {
            err = "invite has no CA certificate";
            return false;
        }
        const unsigned char* p = inv.ca_der.data();
        X509* cert = d2i_X509(nullptr, &p, (long)inv.ca_der.size());
        if (!cert) {
            err = "imported CA certificate is not valid DER";
            ERR_clear_error();
            return false;
        }
        X509_STORE* store = SSL_CTX_get_cert_store(h);
        const bool added = store && X509_STORE_add_cert(store, cert) == 1;
        X509_free(cert);
        if (!added) {
            err = "cannot add the imported CA certificate to the trust store";
            ERR_clear_error();
            return false;
        }
        SSL_CTX_set_verify(h, SSL_VERIFY_PEER, nullptr);
        ERR_clear_error();
        return true;
    }

    static bool setup_peer_verification(asio::ssl::stream<tcp::socket>& stream, const invite_info& inv,
                                        std::string& err)
    {
        SSL* ssl = stream.native_handle();
        X509_VERIFY_PARAM* param = SSL_get0_param(ssl);
        if (!param) {
            err = "TLS verify parameters unavailable";
            return false;
        }
        const std::string host = strip_ipv6_brackets(inv.host);
        asio::error_code ec;
        asio::ip::make_address(host, ec);
        if (!ec) {
            // IP literal: verify against the iPAddress SAN entries.
            if (X509_VERIFY_PARAM_set1_ip_asc(param, host.c_str()) != 1) {
                err = "cannot set expected server IP for certificate verification";
                ERR_clear_error();
                return false;
            }
        } else {
            // DNS name: verify against dNSName SANs and send SNI.
            X509_VERIFY_PARAM_set_hostflags(param, X509_CHECK_FLAG_NO_PARTIAL_WILDCARDS);
            if (X509_VERIFY_PARAM_set1_host(param, host.c_str(), host.size()) != 1) {
                err = "cannot set expected server host name for certificate verification";
                ERR_clear_error();
                return false;
            }
            SSL_set_tlsext_host_name(ssl, host.c_str());
        }
        SSL_set_verify(ssl, SSL_VERIFY_PEER, nullptr);
        ERR_clear_error();
        return true;
    }

    template <typename Msg>
    void send_control(const std::shared_ptr<conn>& c, uint8_t type, const Msg& msg)
    {
        if (!c) return;
        std::string body;
        if (!msg.SerializeToString(&body)) {
            spdlog::warn("relay: failed to serialize control message type 0x{:02x}", type);
            return;
        }
        std::vector<uint8_t> wire;
        std::string err;
        if (!frame::encode_frame(type, reinterpret_cast<const uint8_t*>(body.data()), body.size(), wire, &err)) {
            spdlog::warn("relay: failed to encode control frame type 0x{:02x}: {}", type, err);
            return;
        }
        bool overflow = false;
        {
            std::lock_guard<std::mutex> lk(write_mu_);
            if (ctrl_q_.size() >= kMaxControlQueue) {
                overflow = true;
            } else {
                ctrl_q_.push_back(std::move(wire));
            }
        }
        if (overflow) {
            fail_connection(c, "protocol error: control queue overflow", true);
            return;
        }
        kick_writer();
    }

    // ---------------------------------------------------------- state mutators (io thread)
    static stream_info from_proto(const audiodrop::relay::v1::StreamInfo& s)
    {
        stream_info out;
        out.stream_id = s.stream_id();
        out.identity = s.identity();
        out.label = s.label();
        out.source_kind = s.source_kind();
        out.channels = s.channels();
        out.frame_ms = s.frame_ms();
        out.bitrate_bps = s.bitrate_bps();
        return out;
    }

    void upsert_stream_locked(const stream_info& si)
    {
        for (auto& s : streams_) {
            if (s.stream_id == si.stream_id) {
                s = si;
                return;
            }
        }
        streams_.push_back(si);
    }

    void remove_stream_locked(uint32_t id)
    {
        streams_.erase(std::remove_if(streams_.begin(), streams_.end(),
                                      [id](const stream_info& s) { return s.stream_id == id; }),
                       streams_.end());
    }

    void emit_stream_event(bool joined, uint32_t stream_id)
    {
        stream_event_cb cb;
        {
            std::lock_guard<std::mutex> lk(cb_mu_);
            cb = on_stream_event_;
        }
        if (!cb) return;
        try {
            cb(joined, stream_id);
        } catch (...) {
            spdlog::warn("relay: stream event callback threw");
        }
    }

    void clear_queues()
    {
        std::lock_guard<std::mutex> lk(write_mu_);
        ctrl_q_.clear();
        media_q_.clear();
    }

    void terminal_failure(const std::string& reason)
    {
        ++gen_;
        auto c = conn_;
        conn_.reset();
        close_socket(c);
        attempt_timer_.cancel();
        reconnect_timer_.cancel();
        publish_active_.store(false, std::memory_order_release);
        writing_ = false;
        clear_queues();
        applied_subs_.clear();
        {
            std::lock_guard<std::mutex> lk(mu_);
            wanted_ = false;
            state_ = state_t::disconnected;
            last_error_ = reason;
            ps_.on_session_lost();
            grants_pub_ = grants_sub_ = false;
            streams_.clear();
            peers_.clear();
            rtt_ms_ = -1;
            reconnect_in_ms_ = 0;
        }
        spdlog::error("relay: {}", reason);
    }

    // ---------------------------------------------------------- session setup (io thread)
    void start_attempt()
    {
        if (!wanted_ || !have_invite_) return;
        ++gen_;
        const uint64_t g = gen_;
        attempt_timer_.cancel();
        reconnect_timer_.cancel();
        {
            std::lock_guard<std::mutex> lk(mu_);
            state_ = state_t::connecting;
            reconnect_in_ms_ = 0;
            // A fresh attempt must read pre-WELCOME frames with the protocol default, not with a
            // smaller limit learned from the previous session's WELCOME.
            max_frame_len_ = frame::kMaxFrameLen;
        }
        std::string err;
        std::shared_ptr<conn> c;
        try {
            asio::ssl::context ctx(asio::ssl::context::tls_client);
            if (!setup_tls_context(ctx, invite_, err)) {
                terminal_failure(err);
                return;
            }
            c = std::make_shared<conn>(ioc_, ctx);
            if (!setup_peer_verification(c->ssl, invite_, err)) {
                terminal_failure(err);
                return;
            }
        } catch (const std::exception& e) {
            terminal_failure(std::string("TLS setup failed: ") + e.what());
            return;
        }
        conn_ = c;
        writing_ = false;
        publish_active_.store(false, std::memory_order_release);
        {
            std::lock_guard<std::mutex> lk(write_mu_);
            ctrl_q_.clear();
            media_q_.clear();
        }

        attempt_timer_.expires_after(kAttemptTimeout);
        attempt_timer_.async_wait([this, g, c](const asio::error_code& ec) {
            if (ec) return;
            if (g != gen_ || c != conn_) return;
            fail_connection(c, "connection timed out", false);
        });

        const std::string connect_host = strip_ipv6_brackets(invite_.host);
        const std::string port_str = std::to_string(invite_.port);
        c->resolver.async_resolve(connect_host, port_str,
                                  [this, g, c](const asio::error_code& ec, tcp::resolver::results_type results) {
            if (g != gen_ || c != conn_) return;
            if (ec) {
                fail_connection(c, "resolve failed for " + invite_.host + ": " + ec.message(), false);
                return;
            }
            asio::async_connect(c->ssl.next_layer(), results,
                                [this, g, c](const asio::error_code& ec2, const tcp::endpoint&) {
                if (g != gen_ || c != conn_) return;
                if (ec2) {
                    fail_connection(c, "connect failed: " + ec2.message(), false);
                    return;
                }
                asio::error_code opt_ec;
                c->ssl.next_layer().set_option(tcp::no_delay(true), opt_ec);
                c->ssl.next_layer().set_option(asio::socket_base::send_buffer_size(16384), opt_ec);
                c->ssl.next_layer().set_option(asio::socket_base::receive_buffer_size(16384), opt_ec);
                c->ssl.next_layer().set_option(asio::socket_base::keep_alive(true), opt_ec);
                {
                    std::lock_guard<std::mutex> lk(mu_);
                    if (g == gen_ && c == conn_) state_ = state_t::authenticating;
                }
                c->ssl.async_handshake(asio::ssl::stream_base::client, [this, g, c](const asio::error_code& ec3) {
                    if (g != gen_ || c != conn_) return;
                    if (ec3) {
                        fail_connection(c, describe_tls_failure(c->ssl.native_handle(), "TLS handshake failed", ec3),
                                        false);
                        return;
                    }
                    on_tls_ready(c, g);
                });
            });
        });
    }

    void on_tls_ready(const std::shared_ptr<conn>& c, uint64_t g)
    {
        const auto now = clock::now();
        last_rx_ = now;
        last_ping_sent_ = now;
        pending_ping_nonce_ = 0;
        ping_nonce_ = 0;
        {
            std::lock_guard<std::mutex> lk(mu_);
            if (g == gen_ && c == conn_) state_ = state_t::authenticating;
        }
        audiodrop::relay::v1::AuthRequest req;
        req.set_token(invite_.token);
        req.set_device(device_name_);
        req.set_proto_min(frame::kProtoMin);
        req.set_proto_max(frame::kProtoMax);
        req.set_caps(0);
        send_control(c, frame::kTypeAuth, req);
        spdlog::info("relay: TLS established ({}), authenticating room={} identity={}", invite_.host,
                     invite_.payload.room, invite_.payload.id);
        start_read(c, g);
    }

    void start_read(const std::shared_ptr<conn>& c, uint64_t g)
    {
        asio::async_read(c->ssl, asio::buffer(c->hdr.data(), c->hdr.size()),
                         [this, c, g](const asio::error_code& ec, std::size_t) {
            if (g != gen_ || c != conn_) return;
            if (ec) {
                fail_connection(c, "connection closed: " + ec.message(), false);
                return;
            }
            const uint32_t len = frame::read_u32le(c->hdr.data());
            const uint8_t type = c->hdr[4];
            uint32_t max_len = frame::kMaxFrameLen;
            {
                std::lock_guard<std::mutex> lk(mu_);
                max_len = max_frame_len_;
            }
            if (len < 1 || len > max_len) {
                fail_connection(c, "protocol error: invalid frame length from relay", true);
                return;
            }
            if (type == frame::kTypeMedia && len > frame::kMaxMediaFrameLen) {
                fail_connection(c, "protocol error: oversized MEDIA frame from relay", true);
                return;
            }
            const size_t body_len = (size_t)len - 1;
            if (body_len == 0) {
                handle_frame(c, type, nullptr, 0);
                if (conn_ == c && gen_ == g) start_read(c, g);
                return;
            }
            c->read_body.resize(body_len);
            asio::async_read(c->ssl, asio::buffer(c->read_body.data(), c->read_body.size()),
                             [this, c, g, type](const asio::error_code& ec2, std::size_t) {
                if (g != gen_ || c != conn_) return;
                if (ec2) {
                    fail_connection(c, "connection closed: " + ec2.message(), false);
                    return;
                }
                handle_frame(c, type, c->read_body.data(), c->read_body.size());
                if (conn_ == c && gen_ == g) start_read(c, g);
            });
        });
    }

    void handle_frame(const std::shared_ptr<conn>& c, uint8_t type, const uint8_t* body, size_t len)
    {
        using namespace audiodrop::relay::v1;
        const auto now = clock::now();
        last_rx_ = now;
        rx_bytes_.fetch_add((uint64_t)frame::kHeaderBytes + len, std::memory_order_relaxed);
        switch (type) {
        case frame::kTypePing: {
            Ping ping;
            if (!ping.ParseFromArray(body, (int)len)) {
                fail_connection(c, "protocol error: malformed PING", true);
                return;
            }
            Pong pong;
            pong.set_nonce(ping.nonce());
            send_control(c, frame::kTypePong, pong);
            break;
        }
        case frame::kTypePong: {
            Pong pong;
            if (!pong.ParseFromArray(body, (int)len)) {
                fail_connection(c, "protocol error: malformed PONG", true);
                return;
            }
            if (pending_ping_nonce_ != 0 && pong.nonce() == pending_ping_nonce_) {
                const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(now - ping_sent_time_).count();
                pending_ping_nonce_ = 0;
                std::lock_guard<std::mutex> lk(mu_);
                rtt_ms_ = (int)std::clamp<long long>(ms, 0, 60000);
            }
            break;
        }
        case frame::kTypeError: {
            Error err;
            std::string msg = "relay error";
            bool retryable = false;
            if (err.ParseFromArray(body, (int)len)) {
                msg = std::string("relay error ") + frame::error_code_name((int)err.code());
                if (!err.message().empty()) msg += ": " + err.message();
                retryable = frame::error_code_retryable((int)err.code());
            } else {
                msg = "relay error (malformed ERROR frame)";
            }
            // Transient server errors (AUTH_TIMEOUT / LIMIT_EXCEEDED / TIMEOUT) reconnect with
            // backoff like any other lost connection; permanent ones stop the retry loop.
            fail_connection(c, msg, /*fatal=*/!retryable);
            break;
        }
        case frame::kTypeWelcome: {
            Welcome w;
            if (!w.ParseFromArray(body, (int)len)) {
                fail_connection(c, "protocol error: malformed WELCOME", true);
                return;
            }
            if (w.session_id() == 0) {
                fail_connection(c, "protocol error: WELCOME with zero session_id", true);
                return;
            }
            on_welcome(c, w);
            break;
        }
        case frame::kTypePublishResult: {
            PublishResult r;
            if (!r.ParseFromArray(body, (int)len)) {
                fail_connection(c, "protocol error: malformed PUBLISH_RESULT", true);
                return;
            }
            on_publish_result(r);
            break;
        }
        case frame::kTypeStreamEvent: {
            StreamEvent ev;
            if (!ev.ParseFromArray(body, (int)len)) {
                fail_connection(c, "protocol error: malformed STREAM_EVENT", true);
                return;
            }
            on_stream_event(ev);
            break;
        }
        case frame::kTypeMedia:
            on_media_frame(body, len);
            break;
        default:
            break; // unknown non-media frame types are ignored
        }
    }

    void on_welcome(const std::shared_ptr<conn>& c, const audiodrop::relay::v1::Welcome& w)
    {
        (void)c;
        attempt_timer_.cancel();
        reconnect_timer_.cancel();
        attempts_ = 0;
        pending_ping_nonce_ = 0;
        last_rx_ = clock::now();
        last_ping_sent_ = last_rx_;
        applied_subs_.clear();
        bool need_publish = false;
        publish_cfg pub_cfg;
        bool gpub = false;
        bool gsub = false;
        size_t nstreams = 0;
        size_t npeers = 0;
        {
            std::lock_guard<std::mutex> lk(mu_);
            state_ = state_t::connected;
            last_error_.clear();
            reconnect_in_ms_ = 0;
            session_id_ = w.session_id();
            const uint32_t hb = w.heartbeat_ms() ? w.heartbeat_ms() : frame::kDefaultHeartbeatMs;
            heartbeat_ms_ = std::clamp<uint32_t>(hb, 500, 60000);
            const uint32_t mf = w.max_frame_bytes() ? w.max_frame_bytes() : frame::kMaxFrameLen;
            max_frame_len_ = std::min<uint32_t>(mf, frame::kMaxFrameLen);
            gpub = w.has_grants() ? w.grants().pub() : false;
            gsub = w.has_grants() ? w.grants().sub() : false;
            grants_pub_ = gpub;
            grants_sub_ = gsub;
            streams_.clear();
            for (const auto& s : w.streams()) {
                if (s.stream_id() == 0 || s.stream_id() > 65535) continue;
                if (!valid_utf8(s.identity()) || !valid_utf8(s.label()) || !valid_utf8(s.source_kind())) continue;
                if (s.label().size() > frame::kMaxLabelBytes || s.source_kind().size() > frame::kMaxSourceKindBytes) continue;
                streams_.push_back(from_proto(s));
            }
            peers_.clear();
            for (const auto& p : w.peers()) {
                if (!valid_utf8(p.identity()) || !valid_utf8(p.device())) continue;
                peer_info pi;
                pi.identity = p.identity();
                pi.device = p.device();
                pi.pub = p.has_grants() ? p.grants().pub() : false;
                pi.sub = p.has_grants() ? p.grants().sub() : false;
                peers_.push_back(pi);
            }
            nstreams = streams_.size();
            npeers = peers_.size();
            rtt_ms_ = -1;
            need_publish = ps_.on_session_ready(gpub, pub_cfg);
        }
        spdlog::info("relay: connected session={} grants pub={} sub={} streams={} peers={}", w.session_id(),
                     gpub, gsub, nstreams, npeers);
        if (need_publish) {
            send_publish_request_now(pub_cfg);
        }
        apply_subscription_diff();
    }

    void on_publish_result(const audiodrop::relay::v1::PublishResult& r)
    {
        publish_state::result_plan plan;
        publish_cfg cfg_for_request;
        std::string err_text;
        std::string log_kind;
        std::string log_label;
        {
            std::lock_guard<std::mutex> lk(mu_);
            // The reason is shown in the UI; never copy invalid UTF-8 from the wire into it.
            std::string reason = r.reason();
            if (!valid_utf8(reason)) reason = "invalid reason (not UTF-8)";
            plan = ps_.on_result(r.ok(), r.stream_id(), reason);
            switch (plan.action) {
            case publish_state::result_plan::action_t::granted: {
                const publish_cfg& g = ps_.granted();
                stream_info own;
                own.stream_id = plan.stream_id;
                own.identity = invite_.payload.id;
                own.label = g.label;
                own.source_kind = g.kind;
                own.channels = 2;
                own.frame_ms = 10;
                own.bitrate_bps = 160000;
                log_kind = own.source_kind;
                log_label = own.label;
                upsert_stream_locked(own);
                break;
            }
            case publish_state::result_plan::action_t::rejected:
                if (plan.invalid_stream_id) {
                    ps_.set_last_error("relay accepted publish but returned stream id 0");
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
            spdlog::info("relay: publishing stream={} source_kind={} label={}", plan.stream_id, log_kind, log_label);
            emit_stream_event(true, plan.stream_id);
            break;
        case publish_state::result_plan::action_t::rejected:
            publish_active_.store(false, std::memory_order_release);
            media_q_.clear();
            spdlog::warn("relay: publish rejected: {}", err_text);
            break;
        case publish_state::result_plan::action_t::stale_release: {
            publish_active_.store(false, std::memory_order_release);
            media_q_.clear();
            if (conn_) {
                audiodrop::relay::v1::Unpublish u;
                u.set_stream_id(plan.stream_id);
                send_control(conn_, frame::kTypeUnpublish, u);
            }
            spdlog::info("relay: released stale publish grant stream={}", plan.stream_id);
            if (plan.send_request) send_publish_request_now(cfg_for_request);
            break;
        }
        case publish_state::result_plan::action_t::stale_retry:
            publish_active_.store(false, std::memory_order_release);
            media_q_.clear();
            if (plan.send_request) send_publish_request_now(cfg_for_request);
            break;
        default:
            break;
        }
    }

    void on_stream_event(const audiodrop::relay::v1::StreamEvent& ev)
    {
        using audiodrop::relay::v1::StreamEvent;
        if (ev.kind() == StreamEvent::JOINED) {
            stream_info si;
            if (ev.has_stream()) si = from_proto(ev.stream());
            if (si.stream_id == 0) si.stream_id = ev.stream_id();
            if (si.stream_id == 0 || si.stream_id > 65535) return;
            if (si.identity.empty()) si.identity = ev.identity();
            if (!valid_utf8(si.identity) || !valid_utf8(si.label) || !valid_utf8(si.source_kind)) return;
            // Protocol bounds keep a hostile/broken server from growing streams_ without limit
            // (a JOINED frame is up to 16 KiB, and the same id may be re-issued many times).
            if (si.label.size() > frame::kMaxLabelBytes || si.source_kind.size() > frame::kMaxSourceKindBytes) return;
            {
                std::lock_guard<std::mutex> lk(mu_);
                upsert_stream_locked(si);
            }
            // Stream ids are reused (lowest free id) and the server purges subscriptions when a
            // stream ends (docs/19 §6.4). A JOINED for an id we still desire (the mixer's active
            // set did not change between polls) must re-send SUBSCRIBE, otherwise a LEFT(id) +
            // JOINED(id) pair leaves a checked stream silent until the set changes.
            erase_applied_sub(si.stream_id);
            apply_subscription_diff();
            emit_stream_event(true, si.stream_id);
        } else if (ev.kind() == StreamEvent::LEFT || ev.kind() == StreamEvent::GONE) {
            uint32_t id = ev.stream_id();
            if (id == 0 && ev.has_stream()) id = ev.stream().stream_id();
            if (id == 0) return;
            bool was_own = false;
            {
                std::lock_guard<std::mutex> lk(mu_);
                remove_stream_locked(id);
                was_own = ps_.on_own_stream_gone(id);
            }
            if (was_own) {
                publish_active_.store(false, std::memory_order_release);
                media_q_.clear();
            }
            erase_applied_sub(id);
            emit_stream_event(false, id);
        }
    }

    void on_media_frame(const uint8_t* body, size_t len)
    {
        uint16_t sid = 0;
        pcm_v2::header hdr;
        const uint8_t* opus = nullptr;
        size_t opus_len = 0;
        std::string err;
        if (!frame::decode_media_body(body, len, sid, hdr, opus, opus_len, &err)) {
            auto c = conn_;
            if (c) fail_connection(c, "protocol error: " + err, true);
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
                cb(sid, body + frame::kMediaStreamIdBytes, len - frame::kMediaStreamIdBytes);
            } catch (...) {
                spdlog::warn("relay: media callback threw");
            }
        }
    }

    // ---------------------------------------------------------- writer (single writer)
    void kick_writer()
    {
        if (writing_) return;
        auto c = conn_;
        if (!c) return;
        std::vector<uint8_t> wire;
        {
            std::lock_guard<std::mutex> lk(write_mu_);
            if (!ctrl_q_.empty()) {
                wire = std::move(ctrl_q_.front());
                ctrl_q_.pop_front();
            } else {
                uint32_t sid = 0;
                {
                    std::lock_guard<std::mutex> lk2(mu_);
                    sid = ps_.own_stream_id();
                }
                if (sid == 0) {
                    media_q_.clear();
                } else {
                    media_q_.pop_wire(static_cast<uint16_t>(sid), wire);
                }
            }
            if (wire.empty()) return;
        }
        writing_ = true;
        auto buf = std::make_shared<std::vector<uint8_t>>(std::move(wire));
        asio::async_write(c->ssl, asio::buffer(*buf), [this, c, buf](const asio::error_code& ec, std::size_t n) {
            if (c != conn_) return; // stale completion from a replaced connection
            writing_ = false;
            if (ec) {
                fail_connection(c, "send failed: " + ec.message(), false);
                return;
            }
            tx_bytes_.fetch_add(n, std::memory_order_relaxed);
            if (buf->size() >= 5 && (*buf)[4] == frame::kTypeMedia) {
                tx_media_frames_.fetch_add(1, std::memory_order_relaxed);
            }
            kick_writer();
        });
    }

    void send_publish_request_now(const publish_cfg& cfg)
    {
        audiodrop::relay::v1::PublishRequest req;
        req.set_codec(audiodrop::relay::v1::CODEC_OPUS);
        req.set_sample_rate(48000);
        req.set_channels(2);
        req.set_frame_ms(10);
        req.set_bitrate_bps(160000);
        req.set_label(cfg.label);
        req.set_source_kind(cfg.kind);
        send_control(conn_, frame::kTypePublishReq, req);
        spdlog::info("relay: publish request opus 48000/2 10ms 160k source_kind={} label={}", cfg.kind, cfg.label);
    }

    // ---------------------------------------------------------- subscriptions (io thread)
    void erase_applied_sub(uint32_t id)
    {
        auto it = std::lower_bound(applied_subs_.begin(), applied_subs_.end(), id);
        if (it != applied_subs_.end() && *it == id) applied_subs_.erase(it);
    }

    void apply_subscription_diff()
    {
        auto c = conn_;
        if (!c) return;
        bool ready = false;
        {
            std::lock_guard<std::mutex> lk(mu_);
            ready = state_ == state_t::connected && grants_sub_;
        }
        if (!ready) return;
        std::vector<uint32_t> add;
        std::vector<uint32_t> remove;
        std::set_difference(desired_subs_.begin(), desired_subs_.end(), applied_subs_.begin(), applied_subs_.end(),
                            std::back_inserter(add));
        std::set_difference(applied_subs_.begin(), applied_subs_.end(), desired_subs_.begin(), desired_subs_.end(),
                            std::back_inserter(remove));
        if (add.empty() && remove.empty()) return;
        audiodrop::relay::v1::Subscribe sub;
        for (uint32_t id : add) sub.add_add(id);
        for (uint32_t id : remove) sub.add_remove(id);
        send_control(c, frame::kTypeSubscribe, sub);
        applied_subs_ = desired_subs_;
        spdlog::debug("relay: SUBSCRIBE add={} remove={}", add.size(), remove.size());
    }

    void do_set_subscriptions(std::vector<uint32_t> ids)
    {
        std::sort(ids.begin(), ids.end());
        ids.erase(std::unique(ids.begin(), ids.end()), ids.end());
        ids.erase(std::remove(ids.begin(), ids.end(), 0u), ids.end());
        desired_subs_ = std::move(ids);
        apply_subscription_diff();
    }

    void do_subscribe(const std::vector<uint32_t>& add, const std::vector<uint32_t>& remove)
    {
        for (uint32_t id : add) {
            if (id == 0) continue;
            auto it = std::lower_bound(desired_subs_.begin(), desired_subs_.end(), id);
            if (it == desired_subs_.end() || *it != id) desired_subs_.insert(it, id);
        }
        for (uint32_t id : remove) {
            auto it = std::lower_bound(desired_subs_.begin(), desired_subs_.end(), id);
            if (it != desired_subs_.end() && *it == id) desired_subs_.erase(it);
        }
        apply_subscription_diff();
    }

    // ---------------------------------------------------------- connect / disconnect
    void do_connect(const invite_info& inv)
    {
        ++gen_;
        attempt_timer_.cancel();
        reconnect_timer_.cancel();
        auto old = conn_;
        conn_.reset();
        close_socket(old);
        publish_active_.store(false, std::memory_order_release);
        writing_ = false;
        clear_queues();
        invite_ = inv;
        have_invite_ = true;
        wanted_ = true;
        attempts_ = 0;
        applied_subs_.clear();
        pending_ping_nonce_ = 0;
        {
            std::lock_guard<std::mutex> lk(mu_);
            state_ = state_t::connecting;
            last_error_.clear();
            ps_.on_session_lost();
            ps_.clear_last_error();
            grants_pub_ = grants_sub_ = false;
            session_id_ = 0;
            heartbeat_ms_ = frame::kDefaultHeartbeatMs;
            max_frame_len_ = frame::kMaxFrameLen;
            streams_.clear();
            peers_.clear();
            rtt_ms_ = -1;
            reconnect_in_ms_ = 0;
        }
        spdlog::info("relay: connecting to {}:{} room={} identity={} token={}", invite_.host, invite_.port,
                     invite_.payload.room, invite_.payload.id, mask_token(invite_.token));
        start_attempt();
    }

    void do_disconnect()
    {
        wanted_ = false;
        ++gen_;
        attempt_timer_.cancel();
        reconnect_timer_.cancel();
        auto old = conn_;
        conn_.reset();
        close_socket(old);
        publish_active_.store(false, std::memory_order_release);
        writing_ = false;
        clear_queues();
        applied_subs_.clear();
        pending_ping_nonce_ = 0;
        attempts_ = 0;
        {
            std::lock_guard<std::mutex> lk(mu_);
            state_ = state_t::disconnected;
            last_error_.clear();
            ps_.on_session_lost();
            ps_.clear_last_error();
            grants_pub_ = grants_sub_ = false;
            session_id_ = 0;
            streams_.clear();
            peers_.clear();
            rtt_ms_ = -1;
            reconnect_in_ms_ = 0;
        }
        spdlog::info("relay: disconnected");
    }

    void schedule_reconnect()
    {
        const uint32_t delay = frame::reconnect_delay_ms(attempts_, next_jitter());
        if (attempts_ < 100) ++attempts_;
        const uint64_t g = gen_;
        {
            std::lock_guard<std::mutex> lk(mu_);
            state_ = state_t::reconnecting;
            reconnect_in_ms_ = delay;
        }
        spdlog::info("relay: reconnecting in {} ms", delay);
        reconnect_timer_.expires_after(std::chrono::milliseconds(delay));
        reconnect_timer_.async_wait([this, g](const asio::error_code& ec) {
            if (ec) return;
            if (g != gen_ || !wanted_ || !have_invite_) return;
            start_attempt();
        });
    }

    float next_jitter()
    {
        const uint32_t r = rng_() >> 8; // 24 bits
        return (float)r * (1.0f / 16777216.0f);
    }

    void fail_connection(const std::shared_ptr<conn>& c, const std::string& reason, bool fatal)
    {
        if (!c || c != conn_) return;
        conn_.reset();
        ++gen_;
        attempt_timer_.cancel();
        reconnect_timer_.cancel();
        close_socket(c);
        publish_active_.store(false, std::memory_order_release);
        writing_ = false;
        clear_queues();
        applied_subs_.clear();
        pending_ping_nonce_ = 0;
        bool retry = false;
        {
            std::lock_guard<std::mutex> lk(mu_);
            state_ = state_t::disconnected;
            ps_.on_session_lost();
            grants_pub_ = grants_sub_ = false;
            streams_.clear();
            peers_.clear();
            rtt_ms_ = -1;
            reconnect_in_ms_ = 0;
            if (!reason.empty()) last_error_ = reason;
            if (fatal) wanted_ = false;
            retry = wanted_ && have_invite_;
        }
        if (!reason.empty()) {
            spdlog::warn("relay: disconnected: {}", reason);
        }
        if (retry) schedule_reconnect();
    }

    // ---------------------------------------------------------- heartbeat (io thread)
    void tick()
    {
        if (stop_flag_.load(std::memory_order_acquire)) return;
        tick_timer_.expires_after(kTickInterval);
        tick_timer_.async_wait([this](const asio::error_code& ec) {
            if (!ec) tick();
        });
        auto c = conn_;
        if (!c) return;
        state_t st = state_t::disconnected;
        uint32_t hb = frame::kDefaultHeartbeatMs;
        {
            std::lock_guard<std::mutex> lk(mu_);
            st = state_;
            hb = heartbeat_ms_;
        }
        if (st != state_t::connected) return;
        const auto now = clock::now();
        if (now - last_rx_ > std::chrono::milliseconds(frame::kIdleTimeoutMs)) {
            fail_connection(c, "heartbeat timeout: no traffic for 20 s", false);
            return;
        }
        const auto interval = std::chrono::milliseconds(std::clamp<uint32_t>(hb, 1000, 10000));
        if (now - last_ping_sent_ >= interval) {
            const uint64_t nonce = ++ping_nonce_;
            pending_ping_nonce_ = nonce;
            ping_sent_time_ = now;
            last_ping_sent_ = now;
            audiodrop::relay::v1::Ping ping;
            ping.set_nonce(nonce);
            send_control(c, frame::kTypePing, ping);
        }
    }

    // ---------------------------------------------------------- publish (thread-safe entries)
    void do_set_publish(bool enabled, std::string kind, std::string label)
    {
        const publish_cfg cfg =
            publish_state::normalize(enabled, std::move(kind), std::move(label), device_name_ + " audio");
        publish_state::set_plan plan;
        publish_cfg req_cfg;
        {
            std::lock_guard<std::mutex> lk(mu_);
            const bool can_send = state_ == state_t::connected && grants_pub_;
            plan = ps_.set_wanted(enabled, cfg, can_send);
            if (plan.unpublish_id != 0) remove_stream_locked(plan.unpublish_id);
            if (plan.send_request) req_cfg = ps_.sent();
        }
        if (plan.drop_media) {
            publish_active_.store(false, std::memory_order_release);
            media_q_.clear();
        }
        if (plan.unpublish_id != 0) {
            if (conn_) {
                audiodrop::relay::v1::Unpublish u;
                u.set_stream_id(plan.unpublish_id);
                send_control(conn_, frame::kTypeUnpublish, u);
            }
            emit_stream_event(false, plan.unpublish_id);
        }
        if (plan.send_request) {
            send_publish_request_now(req_cfg);
        }
    }

    void push_published_frame(const uint8_t* v2, size_t len, uint8_t flags)
    {
        if (!publish_active_.load(std::memory_order_acquire)) return;
        if (!media_q_.push(v2, len, flags)) return;
        asio::post(ioc_, [this] { kick_writer(); });
    }

    // ---------------------------------------------------------- snapshot
    snapshot_t snapshot() const
    {
        snapshot_t s;
        {
            std::lock_guard<std::mutex> lk(mu_);
            s.state = state_;
            s.last_error = last_error_;
            s.last_publish_error = ps_.last_error();
            s.publish_requested = ps_.requested();
            s.publish_in_flight = ps_.in_flight();
            s.publishing = ps_.publishing();
            s.own_stream_id = ps_.own_stream_id();
            s.grants_pub = grants_pub_;
            s.grants_sub = grants_sub_;
            s.session_id = session_id_;
            s.heartbeat_ms = heartbeat_ms_;
            s.rtt_ms = rtt_ms_;
            s.reconnect_in_ms = reconnect_in_ms_;
            s.streams = streams_;
            s.peers = peers_;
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
    steady_timer attempt_timer_;
    steady_timer reconnect_timer_;
    std::thread thread_;
    std::atomic<bool> stop_flag_{ false };
    std::atomic<bool> stopped_{ false };

    // io-thread-only session state
    bool wanted_ = false;
    bool have_invite_ = false;
    invite_info invite_;
    uint64_t gen_ = 0;
    std::shared_ptr<conn> conn_;
    int attempts_ = 0;
    std::mt19937 rng_{ 0x5eed1234u };
    clock::time_point last_rx_{};
    clock::time_point last_ping_sent_{};
    clock::time_point ping_sent_time_{};
    uint64_t ping_nonce_ = 0;
    uint64_t pending_ping_nonce_ = 0;
    std::vector<uint32_t> desired_subs_;
    std::vector<uint32_t> applied_subs_;
    bool writing_ = false; // io thread only

    // writer queues: ctrl_q_ guarded by write_mu_ (lock order: write_mu_ then mu_ is allowed;
    // never mu_ then write_mu_); media_q_ has its own internal mutex
    std::mutex write_mu_;
    std::deque<std::vector<uint8_t>> ctrl_q_;  // complete wire frames
    media_queue media_q_;                      // v2 frames awaiting a 2-byte stream id

    // snapshot state: guarded by mu_
    mutable std::mutex mu_;
    state_t state_ = state_t::disconnected;
    std::string last_error_;
    publish_state ps_;
    bool grants_pub_ = false;
    bool grants_sub_ = false;
    uint64_t session_id_ = 0;
    uint32_t heartbeat_ms_ = frame::kDefaultHeartbeatMs;
    uint32_t max_frame_len_ = frame::kMaxFrameLen;
    int rtt_ms_ = -1;
    uint32_t reconnect_in_ms_ = 0;
    std::vector<stream_info> streams_;
    std::vector<peer_info> peers_;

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
    stream_event_cb on_stream_event_;
};

// ================================================================ relay_client facade
relay_client::relay_client(std::string device_name)
    : impl_(std::make_shared<impl>(std::move(device_name)))
{
}

relay_client::~relay_client()
{
    shutdown();
}

void relay_client::shutdown()
{
    if (!impl_) return;
    // Keep impl_ alive (but stopped) so a racing capture-thread push_published_frame can never
    // dereference a reset pointer; the fast path sees publish_active_ == false after stop_thread.
    impl_->stop_thread();
}

void relay_client::set_media_callback(media_cb cb)
{
    if (!impl_) return;
    std::lock_guard<std::mutex> lk(impl_->cb_mu_);
    impl_->on_media_ = std::move(cb);
}

void relay_client::set_stream_event_callback(stream_event_cb cb)
{
    if (!impl_) return;
    std::lock_guard<std::mutex> lk(impl_->cb_mu_);
    impl_->on_stream_event_ = std::move(cb);
}

void relay_client::connect(const invite_info& invite)
{
    if (!impl_) return;
    impl* p = impl_.get();
    asio::post(p->ioc_, [p, invite] { p->do_connect(invite); });
}

void relay_client::disconnect()
{
    if (!impl_) return;
    impl* p = impl_.get();
    asio::post(p->ioc_, [p] { p->do_disconnect(); });
}

void relay_client::set_publish(bool enabled, const std::string& source_kind, const std::string& label)
{
    if (!impl_) return;
    impl* p = impl_.get();
    asio::post(p->ioc_, [p, enabled, source_kind, label] { p->do_set_publish(enabled, source_kind, label); });
}

void relay_client::push_published_frame(const uint8_t* v2_frame, size_t v2_frame_len, uint8_t flags)
{
    if (!impl_) return;
    impl_->push_published_frame(v2_frame, v2_frame_len, flags);
}

void relay_client::set_subscriptions(const std::vector<uint32_t>& stream_ids)
{
    if (!impl_) return;
    impl* p = impl_.get();
    asio::post(p->ioc_, [p, stream_ids] { p->do_set_subscriptions(stream_ids); });
}

void relay_client::subscribe(const std::vector<uint32_t>& add, const std::vector<uint32_t>& remove)
{
    if (!impl_) return;
    impl* p = impl_.get();
    asio::post(p->ioc_, [p, add, remove] { p->do_subscribe(add, remove); });
}

relay_client::snapshot_t relay_client::snapshot() const
{
    if (!impl_) return {};
    return impl_->snapshot();
}

} // namespace relay
