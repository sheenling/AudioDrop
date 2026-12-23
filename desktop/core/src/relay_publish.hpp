/*
   Shared helpers for the two ARP/1-family desktop clients: the cloud relay
   (relay_client, ARP/1 over TLS) and Direct LAN (direct_peer, ADP/1 over plain TCP).

   Both clients use the same wire framing/MEDIA layout (relay_client.hpp frame namespace), the
   same bounded drop-oldest publish queue and the same PUBLISH_REQ / PUBLISH_RESULT / UNPUBLISH
   reconciliation rules (mirrors Android's RelayPublishPolicy). Keeping them in one place avoids
   the two implementations drifting apart.

   Header-only, no asio/OpenSSL dependency; guarded by the caller's snapshot mutex (or the
   class's own mutex for media_queue).
*/

#ifndef RELAY_PUBLISH_HPP
#define RELAY_PUBLISH_HPP

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <vector>

#include "pcm_v2.hpp"
#include "relay_client.hpp"

namespace relay {

// ---------------------------------------------------------------- small pure helpers
inline std::string trim_ascii(const std::string& s)
{
    size_t a = 0;
    size_t b = s.size();
    while (a < b && (unsigned char)s[a] <= 0x20) {
        ++a;
    }
    while (b > a && (unsigned char)s[b - 1] <= 0x20) {
        --b;
    }
    return s.substr(a, b - a);
}

inline bool valid_utf8(const std::string& s)
{
    const unsigned char* p = reinterpret_cast<const unsigned char*>(s.data());
    const size_t n = s.size();
    size_t i = 0;
    while (i < n) {
        const unsigned char c = p[i];
        if (c <= 0x7F) {
            ++i;
            continue;
        }
        size_t need = 0;
        uint32_t cp = 0;
        if (c >= 0xC2 && c <= 0xDF) {
            need = 1;
            cp = c & 0x1F;
        } else if (c >= 0xE0 && c <= 0xEF) {
            need = 2;
            cp = c & 0x0F;
        } else if (c >= 0xF0 && c <= 0xF4) {
            need = 3;
            cp = c & 0x07;
        } else {
            return false;
        }
        if (n - i <= need) {
            return false;
        }
        for (size_t k = 1; k <= need; ++k) {
            const unsigned char cc = p[i + k];
            if ((cc & 0xC0) != 0x80) {
                return false;
            }
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (need == 2 && cp < 0x800) {
            return false;
        }
        if (need == 3 && (cp < 0x10000 || cp > 0x10FFFF)) {
            return false;
        }
        if (cp >= 0xD800 && cp <= 0xDFFF) {
            return false;
        }
        i += need + 1;
    }
    return true;
}

// Length in bytes of the UTF-8 sequence starting at s[i] (valid UTF-8 assumed; at least 1).
inline size_t utf8_seq_len(const std::string& s, size_t i)
{
    const unsigned char c = static_cast<unsigned char>(s[i]);
    if (c < 0x80) {
        return 1;
    }
    if ((c >> 5) == 0x6) {
        return 2;
    }
    if ((c >> 4) == 0xE) {
        return 3;
    }
    if ((c >> 3) == 0x1E) {
        return 4;
    }
    return 1;
}

// Truncates valid UTF-8 to at most max_bytes without splitting a code point.
inline std::string truncate_utf8_bytes(const std::string& s, size_t max_bytes)
{
    if (s.size() <= max_bytes) {
        return s;
    }
    size_t i = 0;
    while (i < s.size()) {
        const size_t adv = std::min(utf8_seq_len(s, i), s.size() - i);
        if (i + adv > max_bytes) {
            break;
        }
        i += adv;
    }
    return s.substr(0, i);
}

// Human-readable device name from AuthRequest.device: trimmed, at most max_runes code points.
inline std::string sanitize_device(const std::string& in, size_t max_runes = 64)
{
    const std::string t = trim_ascii(in);
    size_t i = 0;
    size_t runes = 0;
    while (i < t.size() && runes < max_runes) {
        i += std::min(utf8_seq_len(t, i), t.size() - i);
        ++runes;
    }
    return t.substr(0, i);
}

inline bool constant_time_equal(const std::string& a, const std::string& b)
{
    if (a.size() != b.size()) {
        return false;
    }
    unsigned char diff = 0;
    for (size_t i = 0; i < a.size(); ++i) {
        diff |= static_cast<unsigned char>(static_cast<unsigned char>(a[i]) ^ static_cast<unsigned char>(b[i]));
    }
    return diff == 0;
}

template <typename Msg>
inline bool parse_proto(Msg& m, const uint8_t* body, size_t len)
{
    static const uint8_t kEmpty[1] = { 0 };
    const void* p = body ? static_cast<const void*>(body) : static_cast<const void*>(kEmpty);
    return m.ParseFromArray(p, static_cast<int>(len));
}

namespace frame {

inline const char* error_code_name(int code)
{
    switch (code) {
    case 1: return "BAD_REQUEST";
    case 2: return "AUTH_FAILED";
    case 3: return "AUTH_TIMEOUT";
    case 4: return "REPLACED";
    case 5: return "FORBIDDEN";
    case 6: return "LIMIT_EXCEEDED";
    case 7: return "UNSUPPORTED";
    case 8: return "PROTOCOL_ERROR";
    case 9: return "TIMEOUT";
    case 10: return "INTERNAL";
    default: return "UNKNOWN";
    }
}

/** True for server ERROR codes worth retrying after a reconnect (transient conditions). */
inline bool error_code_retryable(int code)
{
    return code == 3 /* AUTH_TIMEOUT */ || code == 6 /* LIMIT_EXCEEDED */ || code == 9 /* TIMEOUT */;
}

} // namespace frame

// ---------------------------------------------------------------- media queue
/**
 * Bounded drop-oldest queue of validated Opus v2 frames between the capture thread (push) and
 * the client's io/writer thread (pop_wire). Thread-safe.
 */
class media_queue {
public:
    static constexpr size_t kDefaultMax = 20; // ~200 ms of 10 ms frames

    explicit media_queue(size_t max_frames = kDefaultMax) : max_(max_frames ? max_frames : 1) {}

    /** Validates and queues one v2 frame; returns false (and counts ignored) when invalid. */
    bool push(const uint8_t* v2, size_t len, uint8_t flags)
    {
        if (!v2 || len < pcm_v2::kHeaderSize) {
            ignored_.fetch_add(1, std::memory_order_relaxed);
            return false;
        }
        pcm_v2::header h;
        if ((flags & pcm_v2::kFlagOpus) == 0 || !pcm_v2::parse_header(v2, len, h) ||
            (h.flags & pcm_v2::kFlagOpus) == 0 || h.payload_len == 0 ||
            len != static_cast<size_t>(pcm_v2::kHeaderSize) + h.payload_len || len > pcm_v2::kMaxDatagram) {
            ignored_.fetch_add(1, std::memory_order_relaxed);
            return false;
        }
        {
            std::lock_guard<std::mutex> lk(mu_);
            if (q_.size() >= max_) {
                q_.pop_front();
                dropped_.fetch_add(1, std::memory_order_relaxed);
            }
            q_.emplace_back(v2, v2 + len);
        }
        return true;
    }

    /** Pops one queued frame and encodes the complete MEDIA wire frame for stream_id. */
    bool pop_wire(uint16_t stream_id, std::vector<uint8_t>& wire)
    {
        for (;;) {
            std::vector<uint8_t> v2;
            {
                std::lock_guard<std::mutex> lk(mu_);
                if (q_.empty()) {
                    return false;
                }
                v2 = std::move(q_.front());
                q_.pop_front();
            }
            std::vector<uint8_t> body;
            std::string err;
            if (frame::encode_media_body(stream_id, v2.data(), v2.size(), body, &err) &&
                frame::encode_frame(frame::kTypeMedia, body.data(), body.size(), wire, &err)) {
                return true;
            }
            ignored_.fetch_add(1, std::memory_order_relaxed);
        }
    }

    void clear()
    {
        std::lock_guard<std::mutex> lk(mu_);
        q_.clear();
    }

    bool empty() const
    {
        std::lock_guard<std::mutex> lk(mu_);
        return q_.empty();
    }

    uint64_t dropped() const { return dropped_.load(std::memory_order_relaxed); }
    uint64_t ignored() const { return ignored_.load(std::memory_order_relaxed); }

private:
    mutable std::mutex mu_;
    std::deque<std::vector<uint8_t>> q_;
    size_t max_;
    std::atomic<uint64_t> dropped_{ 0 };
    std::atomic<uint64_t> ignored_{ 0 };
};

// ---------------------------------------------------------------- publish state
/** What this endpoint wants to publish (source_kind + label). */
struct publish_cfg {
    std::string kind = "device";
    std::string label;

    bool operator==(const publish_cfg& o) const { return kind == o.kind && label == o.label; }
    bool operator!=(const publish_cfg& o) const { return !(*this == o); }
};

/**
 * Publish state machine shared by relay_client and direct_peer. Not thread-safe: the caller
 * guards every call with its snapshot mutex (relay_client/direct_peer: mu_).
 *
 * Invariant: `pending_` stays set until the matching PUBLISH_RESULT arrives, even if the wanted
 * config changes or publishing is turned off meanwhile. on_result() then decides whether the
 * grant/rejection is current, stale (release + retry) or irrelevant. This is the same rule as
 * Android's RelayPublishPolicy and fixes the desktop-only races where toggling off/on or
 * changing the source while a request was in flight produced duplicate requests or leaked
 * streams.
 */
class publish_state {
public:
    static constexpr size_t kLabelMaxBytes = 48;

    struct set_plan {
        bool send_request = false;   // send PUBLISH_REQ with cfg() (already stored as pending/sent)
        uint32_t unpublish_id = 0;   // send UNPUBLISH(id) before the request (descriptor switch / off)
        bool drop_media = false;     // clear the media queue and publish_active=false
        bool emit_stopped = false;   // emit stream-event "left" for unpublish_id (relay only)
    };

    struct result_plan {
        enum class action_t { ignored, granted, rejected, stale_release, stale_retry, stale_drop };
        action_t action = action_t::ignored;
        uint32_t stream_id = 0;      // granted id (granted) or id to UNPUBLISH (stale_release)
        bool send_request = false;   // send a new PUBLISH_REQ with cfg() (stale_release / stale_retry)
        bool invalid_stream_id = false; // rejected because ok=true carried a bad stream id
    };

    static publish_cfg normalize(bool enabled, std::string kind, std::string label,
                                 const std::string& default_label)
    {
        publish_cfg c;
        if (!enabled) {
            c.kind = kind.empty() ? "device" : kind;
            c.label = label.empty() ? default_label : label;
            return c;
        }
        c.kind = kind.empty() ? "device" : kind;
        c.label = label.empty() ? default_label : label;
        c.label = truncate_utf8_bytes(c.label, kLabelMaxBytes);
        return c;
    }

    /**
     * Sets the desired publish state. `can_send` is true when the caller is connected and allowed
     * to publish; when false the wish is only recorded (on_session_ready replays it later) and the
     * returned plan carries unpublish/drop work only.
     */
    set_plan set_wanted(bool enabled, const publish_cfg& cfg, bool can_send)
    {
        set_plan p;
        wanted_ = enabled;
        wanted_cfg_ = cfg;
        if (!enabled) {
            last_error_.clear();
            if (publishing_ && own_stream_id_ != 0) {
                p.unpublish_id = own_stream_id_;
                p.emit_stopped = true;
            }
            p.drop_media = true;
            publishing_ = false;
            own_stream_id_ = 0;
            granted_cfg_ = publish_cfg{};
            // pending_ is intentionally kept until its PUBLISH_RESULT arrives.
            return p;
        }
        if (publishing_) {
            if (wanted_cfg_ != granted_cfg_) {
                // Descriptor changed while live: drop the old stream and publish the new one.
                p.unpublish_id = own_stream_id_;
                p.drop_media = true;
                p.emit_stopped = true;
                publishing_ = false;
                own_stream_id_ = 0;
                granted_cfg_ = publish_cfg{};
                if (can_send && !pending_) {
                    pending_ = true;
                    sent_cfg_ = wanted_cfg_;
                    p.send_request = true;
                }
            }
            return p;
        }
        if (can_send && !pending_) {
            pending_ = true;
            sent_cfg_ = wanted_cfg_;
            p.send_request = true;
        }
        return p;
    }

    /**
     * A new session became ready (relay WELCOME with grants.pub, direct host/guest connected).
     * Returns true and fills cfg_out when the caller must send PUBLISH_REQ now.
     */
    bool on_session_ready(bool granted_pub, publish_cfg& cfg_out)
    {
        if (!wanted_ || !granted_pub || publishing_ || pending_) {
            return false;
        }
        pending_ = true;
        sent_cfg_ = wanted_cfg_;
        cfg_out = sent_cfg_;
        return true;
    }

    /**
     * Handles PUBLISH_RESULT. `ok` is the protobuf `ok` field, `raw_stream_id` the raw field.
     * The caller performs the actions in the returned plan (UNPUBLISH / PUBLISH_REQ / report).
     */
    result_plan on_result(bool ok, uint32_t raw_stream_id, const std::string& reason)
    {
        result_plan p;
        const bool valid_sid = raw_stream_id >= 1 && raw_stream_id <= 65535;
        if (!pending_) {
            // A duplicate success for the stream we already own and are publishing on must be
            // ignored: releasing it would send UNPUBLISH behind publish_state's back (the state
            // would still say publishing/own_stream_id) and strand the live stream.
            if (publishing_ && ok && valid_sid && own_stream_id_ == raw_stream_id) {
                return p;
            }
            // Unsolicited or duplicate result: release a grant we no longer track.
            if (ok && valid_sid) {
                p.action = result_plan::action_t::stale_release;
                p.stream_id = raw_stream_id;
            }
            return p;
        }
        const publish_cfg sent = sent_cfg_;
        pending_ = false;
        sent_cfg_ = publish_cfg{};
        const bool ok_valid = ok && valid_sid;
        const bool current = wanted_ && (wanted_cfg_ == sent);
        if (current && ok_valid) {
            publishing_ = true;
            own_stream_id_ = raw_stream_id;
            granted_cfg_ = sent;
            last_error_.clear();
            p.action = result_plan::action_t::granted;
            p.stream_id = raw_stream_id;
            return p;
        }
        if (current) {
            last_error_ = reason.empty() ? "publish rejected" : reason;
            p.action = result_plan::action_t::rejected;
            p.invalid_stream_id = ok && !valid_sid;
            return p;
        }
        if (ok_valid) {
            // Stale success (disabled or config changed while the request was in flight):
            // release the granted stream at once and ask again only if something is wanted.
            p.action = result_plan::action_t::stale_release;
            p.stream_id = raw_stream_id;
            if (wanted_) {
                pending_ = true;
                sent_cfg_ = wanted_cfg_;
                p.send_request = true;
            }
            return p;
        }
        if (wanted_ && wanted_cfg_ != sent) {
            // Stale failure for an older config: retry the config wanted now.
            pending_ = true;
            sent_cfg_ = wanted_cfg_;
            p.action = result_plan::action_t::stale_retry;
            p.send_request = true;
            return p;
        }
        p.action = result_plan::action_t::stale_drop;
        return p;
    }

    /** True when `id` was our active published stream (server/peer reported it gone). */
    bool on_own_stream_gone(uint32_t id)
    {
        if (!publishing_ || own_stream_id_ != id) {
            return false;
        }
        publishing_ = false;
        own_stream_id_ = 0;
        granted_cfg_ = publish_cfg{};
        return true;
    }

    /** Session ended (disconnect / failure / peer left): drop live/pending state, keep the wish. */
    void on_session_lost()
    {
        pending_ = false;
        sent_cfg_ = publish_cfg{};
        publishing_ = false;
        own_stream_id_ = 0;
        granted_cfg_ = publish_cfg{};
    }

    bool requested() const { return wanted_; }
    bool in_flight() const { return pending_; }
    bool publishing() const { return publishing_; }
    uint32_t own_stream_id() const { return own_stream_id_; }
    const publish_cfg& wanted() const { return wanted_cfg_; }
    const publish_cfg& sent() const { return sent_cfg_; }
    const publish_cfg& granted() const { return granted_cfg_; }
    const std::string& last_error() const { return last_error_; }
    void set_last_error(const std::string& e) { last_error_ = e; }
    void clear_last_error() { last_error_.clear(); }

private:
    bool wanted_ = false;
    publish_cfg wanted_cfg_;
    bool pending_ = false;
    publish_cfg sent_cfg_;
    bool publishing_ = false;
    uint32_t own_stream_id_ = 0;
    publish_cfg granted_cfg_;
    std::string last_error_;
};

} // namespace relay

#endif // RELAY_PUBLISH_HPP
