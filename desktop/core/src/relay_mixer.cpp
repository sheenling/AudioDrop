/*
   AudioDrop Relay mixer implementation. See relay_mixer.hpp.
*/

#include "relay_mixer.hpp"

#include "opus_codec.hpp"
#include "pcm_v2.hpp"
#include "render_manager.hpp"

#include <spdlog/spdlog.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <deque>
#include <map>
#include <mutex>
#include <thread>

namespace {

constexpr int kSampleRate = 48000;
constexpr int kOutChannels = 2;
constexpr int kTickMs = 10;
constexpr int kTickSamples = kSampleRate * kTickMs / 1000; // 480 frames
constexpr size_t kIncomingMax = 512;                      // safety cap on the hand-off queue
constexpr int kPlcPauseAfter = 15;                        // 150 ms of concealment before re-buffering

inline int32_t soft_limit(int32_t v)
{
    constexpr int32_t knee = 28000;
    constexpr double span = 32767.0 - knee;
    if (v > knee) {
        return knee + (int32_t)(span * std::tanh((double)(v - knee) / span));
    }
    if (v < -knee) {
        return -knee + (int32_t)(span * std::tanh((double)(v + knee) / span));
    }
    return v;
}

} // namespace

struct relay_mixer::impl {
    using clock = std::chrono::steady_clock;

    struct incoming_frame {
        uint16_t stream_id = 0;
        pcm_v2::header hdr;
        std::vector<uint8_t> opus;
        clock::time_point arrival{};
    };

    struct per_stream {
        uint32_t id = 0;
        uint32_t channels = 2; // 1 or 2
        uint32_t frame_ms = 10;
        std::unique_ptr<opus_decoder> dec;
        bool dec_ok = false;
        std::vector<int16_t> dec_buf;

        std::deque<incoming_frame> jitter;
        bool play_started = false;
        uint32_t next_play_ts = 0;
        std::deque<int16_t> pcm_fifo; // stereo interleaved decoded frames

        // arrival jitter estimation
        clock::time_point last_arrival{};
        bool have_last_arrival = false;
        std::deque<double> dev_window; // recent max(0, interval - nominal) in ms
        double jitter_p95_ms = 0.0;
        int boost_ms = 0;
        double decay_ms = 0.0;
        int target_jitter_ms = 60;

        uint64_t rx = 0;
        uint64_t decoded = 0;
        uint64_t plc = 0;
        uint64_t late = 0;
        uint64_t underruns = 0;
        uint64_t decode_errors = 0;
        uint64_t plc_run = 0;
    };

    // config + hand-off queue + stats snapshot (guarded by mu_)
    mutable std::mutex mu_;
    listen_mode mode_ = listen_mode::single_stream;
    uint32_t single_stream_ = 0;
    uint32_t own_stream_id_ = 0;
    std::vector<stream_desc> streams_;
    std::deque<incoming_frame> incoming_;
    uint64_t incoming_overrun_ = 0;
    std::string render_error_;
    stats_t stats_;
    std::vector<uint32_t> active_ids_;
    std::function<void(const std::vector<uint32_t>&)> subscribe_cb_;

    // render endpoint (guarded by render_mu_; mixer thread locks it briefly for write())
    std::mutex render_mu_;
    std::shared_ptr<render_manager> render_;
    std::atomic<bool> render_open_{ false };
    std::string render_device_;

    // mixer thread
    std::thread thread_;
    std::atomic<bool> running_{ false };
    std::map<uint32_t, std::unique_ptr<per_stream>> states_; // mixer thread only
    std::vector<uint32_t> subscribed_ids_;                   // mixer thread only (last active set told to the callback)
    uint64_t frames_out_ = 0;
    uint64_t rx_frames_ = 0;
    uint64_t decoded_ = 0;
    uint64_t plc_frames_ = 0;
    uint64_t late_drops_ = 0;
    uint64_t underruns_ = 0;
    uint64_t decode_errors_ = 0;

    // ---------------------------------------------------------- configuration (UI / io thread)
    void set_listen_mode(listen_mode mode)
    {
        std::lock_guard<std::mutex> lk(mu_);
        mode_ = mode;
    }

    void set_single_stream(uint32_t id)
    {
        std::lock_guard<std::mutex> lk(mu_);
        single_stream_ = id;
    }

    void update_streams(const std::vector<stream_desc>& streams, uint32_t own_stream_id)
    {
        std::lock_guard<std::mutex> lk(mu_);
        streams_ = streams;
        own_stream_id_ = own_stream_id;
    }

    void set_subscribe_callback(std::function<void(const std::vector<uint32_t>&)> cb)
    {
        std::lock_guard<std::mutex> lk(mu_);
        subscribe_cb_ = std::move(cb);
    }

    std::vector<uint32_t> active_streams() const
    {
        std::lock_guard<std::mutex> lk(mu_);
        return active_ids_;
    }

    stats_t stats() const
    {
        std::lock_guard<std::mutex> lk(mu_);
        stats_t s = stats_;
        s.render_open = render_open_.load(std::memory_order_relaxed);
        return s;
    }

    // ---------------------------------------------------------- media hand-off (io thread)
    void push_frame(uint16_t stream_id, const uint8_t* v2, size_t len)
    {
        if (!running_.load(std::memory_order_acquire) || !v2 || len < pcm_v2::kHeaderSize ||
            len > pcm_v2::kMaxDatagram) {
            return;
        }
        pcm_v2::header h;
        if (!pcm_v2::parse_header(v2, len, h)) return;
        if ((h.flags & pcm_v2::kFlagOpus) == 0 || h.payload_len == 0 ||
            len != (size_t)pcm_v2::kHeaderSize + h.payload_len) {
            return;
        }
        incoming_frame f;
        f.stream_id = stream_id;
        f.hdr = h;
        f.opus.assign(v2 + pcm_v2::kHeaderSize, v2 + len);
        f.arrival = clock::now();
        std::lock_guard<std::mutex> lk(mu_);
        if (incoming_.size() >= kIncomingMax) {
            incoming_.pop_front();
            ++incoming_overrun_;
        }
        incoming_.push_back(std::move(f));
    }

    // ---------------------------------------------------------- render endpoint
    bool open_render(const std::string& device)
    {
        std::lock_guard<std::mutex> lk(render_mu_);
        if (render_ && render_open_.load(std::memory_order_relaxed)) return true;
        if (render_) {
            render_->close();
            render_.reset();
        }
        render_device_ = device;
        try {
            render_ = render_manager::create();
        } catch (...) {
            render_.reset();
        }
        bool ok = false;
        std::string err = "render manager unavailable";
        if (render_) {
            render_manager::config cfg;
            cfg.device_id = device;
            cfg.sample_rate = kSampleRate;
            cfg.channels = kOutChannels;
            cfg.bytes_per_sample = 2;
            ok = render_->open(cfg);
            err = ok ? std::string() : render_->get_error();
            if (!ok) render_->close();
        }
        render_open_.store(ok, std::memory_order_release);
        if (!ok) {
            spdlog::warn("relay mixer: could not open render endpoint: {}", err);
        } else {
            spdlog::info("relay mixer: render endpoint open ({} Hz / {} ch)", kSampleRate, kOutChannels);
        }
        {
            std::lock_guard<std::mutex> lk2(mu_);
            render_error_ = ok ? std::string() : err;
        }
        return ok;
    }

    bool retry_render(const std::string& device)
    {
        if (render_open_.load(std::memory_order_relaxed)) return true;
        const std::string dev = device.empty() ? render_device_ : device;
        return open_render(dev);
    }

    bool start(const std::string& device)
    {
        if (running_.load(std::memory_order_acquire)) {
            return render_open_.load(std::memory_order_relaxed);
        }
        states_.clear();
        subscribed_ids_.clear();
        frames_out_ = rx_frames_ = decoded_ = plc_frames_ = late_drops_ = underruns_ = decode_errors_ = 0;
        {
            std::lock_guard<std::mutex> lk(mu_);
            incoming_.clear();
            incoming_overrun_ = 0;
            render_error_.clear();
            active_ids_.clear();
            stats_ = stats_t{};
        }
        const bool ok = open_render(device);
        running_.store(true, std::memory_order_release);
        thread_ = std::thread([this] { mixer_loop(); });
        return ok;
    }

    void stop()
    {
        running_.store(false, std::memory_order_release);
        if (thread_.joinable()) {
            if (thread_.get_id() == std::this_thread::get_id()) {
                thread_.detach();
            } else {
                thread_.join();
            }
        }
        // Mixer thread has stopped: release every decoder and the render endpoint.
        states_.clear();
        {
            std::lock_guard<std::mutex> lk(render_mu_);
            if (render_) {
                render_->close();
                render_.reset();
            }
            render_open_.store(false, std::memory_order_release);
        }
        std::function<void(const std::vector<uint32_t>&)> cb;
        bool notify = false;
        {
            std::lock_guard<std::mutex> lk(mu_);
            incoming_.clear();
            cb = subscribe_cb_;
            notify = !subscribed_ids_.empty();
            subscribed_ids_.clear();
            active_ids_.clear();
            stats_ = stats_t{};
        }
        if (notify && cb) {
            try {
                cb(std::vector<uint32_t>{});
            } catch (...) {
            }
        }
    }

    // ---------------------------------------------------------- mixer thread
    void mixer_loop()
    {
        auto next_tick = clock::now();
        while (running_.load(std::memory_order_acquire)) {
            next_tick += std::chrono::milliseconds(kTickMs);
            std::this_thread::sleep_until(next_tick);
            if (!running_.load(std::memory_order_acquire)) break;
            const auto now = clock::now();
            if (now - next_tick > std::chrono::milliseconds(50)) {
                next_tick = now; // fell far behind (suspend / debugger): do not burst
            }
            step();
        }
    }

    static void recompute_target(per_stream& st)
    {
        const double base = std::clamp(60.0 + 2.0 * st.jitter_p95_ms, 60.0, 250.0);
        st.target_jitter_ms = (int)std::clamp(base + (double)st.boost_ms, 60.0, 400.0);
    }

    void update_jitter_target(per_stream& st, const incoming_frame& f)
    {
        const double nominal = st.frame_ms ? (double)st.frame_ms : 10.0;
        if (st.have_last_arrival) {
            const double delta = std::chrono::duration<double, std::milli>(f.arrival - st.last_arrival).count();
            const double dev = std::max(0.0, delta - nominal);
            st.dev_window.push_back(dev);
            if (st.dev_window.size() > 50) st.dev_window.pop_front();
            std::vector<double> tmp(st.dev_window.begin(), st.dev_window.end());
            std::sort(tmp.begin(), tmp.end());
            const size_t idx = (size_t)std::floor(0.95 * (double)(tmp.size() - 1));
            st.jitter_p95_ms = tmp[idx];
        }
        st.last_arrival = f.arrival;
        st.have_last_arrival = true;
        recompute_target(st);
    }

    static void push_stereo_decoded(per_stream& st, int ret)
    {
        if (ret <= 0) return;
        if (st.channels == 1) {
            const int n = std::min(ret, (int)(st.dec_buf.size()));
            for (int i = 0; i < n; ++i) {
                const int16_t s = st.dec_buf[(size_t)i];
                st.pcm_fifo.push_back(s);
                st.pcm_fifo.push_back(s);
            }
        } else {
            const int n = std::min(2 * ret, (int)st.dec_buf.size());
            st.pcm_fifo.insert(st.pcm_fifo.end(), st.dec_buf.begin(), st.dec_buf.begin() + n);
        }
    }

    static int decode_packet(per_stream& st, const incoming_frame& f)
    {
        if (!st.dec_ok || !st.dec || f.opus.empty()) return -1;
        const int ret = st.dec->decode(f.opus.data(), (int)f.opus.size(), st.dec_buf.data(), 5760);
        if (ret <= 0) return -1;
        push_stereo_decoded(st, ret);
        return ret;
    }

    static bool append_plc(per_stream& st, int samples)
    {
        if (!st.dec_ok || !st.dec) return false;
        const int ret = st.dec->decode(nullptr, 0, st.dec_buf.data(), samples);
        if (ret <= 0) return false;
        push_stereo_decoded(st, ret);
        return true;
    }

    static void append_silence(per_stream& st, int samples)
    {
        st.pcm_fifo.insert(st.pcm_fifo.end(), (size_t)samples * kOutChannels, 0);
    }

    void pause_for_underrun(per_stream& st)
    {
        ++underruns_;
        ++st.underruns;
        st.boost_ms = std::min(150, st.boost_ms + 25);
        st.decay_ms = 0.0;
        st.play_started = false;
        st.pcm_fifo.clear();
        st.jitter.clear();
        st.plc_run = 0;
        recompute_target(st);
    }

    static int buffered_ms_of(const per_stream& st)
    {
        double ms = 0.0;
        if (!st.jitter.empty()) {
            const int32_t span =
                (int32_t)((st.jitter.back().hdr.ts + (uint32_t)(st.frame_ms * 48)) - st.jitter.front().hdr.ts);
            if (span > 0) ms += (double)span / 48.0;
        }
        if (st.play_started) {
            ms += (double)(st.pcm_fifo.size() / 2) / 48.0;
        }
        return (int)ms;
    }

    void mix_stream(per_stream& st, int32_t* mix)
    {
        // Decay the underrun boost by 5 ms per second without gaps.
        st.decay_ms += (double)kTickMs;
        if (st.decay_ms >= 1000.0) {
            st.decay_ms -= 1000.0;
            if (st.boost_ms > 0) {
                st.boost_ms = std::max(0, st.boost_ms - 5);
                recompute_target(st);
            }
        }

        if (!st.play_started) {
            if (st.jitter.empty()) return;
            const uint32_t first = st.jitter.front().hdr.ts;
            const uint32_t end = st.jitter.back().hdr.ts + (uint32_t)(st.frame_ms * 48);
            int32_t span = (int32_t)(end - first);
            if (span < 0) span = 0;
            const double buffered = (double)span / 48.0;
            if (buffered < (double)st.target_jitter_ms) return;
            st.play_started = true;
            st.next_play_ts = first;
            st.pcm_fifo.clear();
            st.plc_run = 0;
        }

        // Fill the PCM FIFO with at least one 10 ms output frame (480 stereo frames).
        int guard = 0;
        while (st.pcm_fifo.size() < (size_t)kTickSamples * kOutChannels && guard++ < 64) {
            const uint32_t expected_ts = st.next_play_ts + (uint32_t)(st.pcm_fifo.size() / kOutChannels);
            if (st.jitter.empty()) {
                if (!append_plc(st, kTickSamples)) append_silence(st, kTickSamples);
                ++plc_frames_;
                ++st.plc_run;
                if (st.plc_run > kPlcPauseAfter) {
                    pause_for_underrun(st);
                    return;
                }
                continue;
            }
            incoming_frame& f = st.jitter.front();
            const int32_t diff = (int32_t)(f.hdr.ts - expected_ts);
            if (diff < 0) {
                st.jitter.pop_front();
                ++st.late;
                ++late_drops_;
                continue;
            }
            if (diff == 0) {
                const int ret = decode_packet(st, f);
                st.jitter.pop_front();
                if (ret > 0) {
                    ++st.decoded;
                    ++decoded_;
                    st.plc_run = 0;
                } else {
                    ++st.decode_errors;
                    ++decode_errors_;
                    if (!append_plc(st, kTickSamples)) append_silence(st, kTickSamples);
                    ++plc_frames_;
                    ++st.plc_run;
                }
                continue;
            }
            // diff > 0: audio missing before the next queued frame.
            if (diff > 4 * kTickSamples) {
                // Discontinuity beyond 80 ms: pause and re-buffer around the next frames.
                pause_for_underrun(st);
                return;
            }
            if (!append_plc(st, kTickSamples)) append_silence(st, kTickSamples);
            ++plc_frames_;
            ++st.plc_run;
            if (st.plc_run > kPlcPauseAfter) {
                pause_for_underrun(st);
                return;
            }
        }

        if (!st.play_started || st.pcm_fifo.size() < (size_t)kTickSamples * kOutChannels) return;
        for (int i = 0; i < kTickSamples * kOutChannels; ++i) {
            mix[i] += st.pcm_fifo.front();
            st.pcm_fifo.pop_front();
        }
        st.next_play_ts += (uint32_t)kTickSamples;
    }

    void step()
    {
        // 1. Drain the hand-off queue and snapshot the selection.
        std::deque<incoming_frame> batch;
        listen_mode mode = listen_mode::single_stream;
        uint32_t single = 0;
        uint32_t own = 0;
        std::vector<stream_desc> streams;
        {
            std::lock_guard<std::mutex> lk(mu_);
            batch.swap(incoming_);
            mode = mode_;
            single = single_stream_;
            own = own_stream_id_;
            streams = streams_;
        }
        const std::vector<uint32_t> active = compute_active(streams, mode, single, own);
        {
            std::lock_guard<std::mutex> lk(mu_);
            active_ids_ = active;
        }
        if (active != subscribed_ids_) {
            subscribed_ids_ = active;
            std::function<void(const std::vector<uint32_t>&)> cb;
            {
                std::lock_guard<std::mutex> lk(mu_);
                cb = subscribe_cb_;
            }
            if (cb) {
                try {
                    cb(active);
                } catch (...) {
                    spdlog::warn("relay mixer: subscribe callback threw");
                }
            }
            spdlog::info("relay mixer: active streams={}", active.size());
        }

        std::map<uint32_t, const stream_desc*> descs;
        for (const auto& s : streams) {
            if (s.stream_id != 0) descs[s.stream_id] = &s;
        }

        // 2. Create / update / release per-stream decoder state.
        for (auto it = states_.begin(); it != states_.end();) {
            if (std::find(active.begin(), active.end(), it->first) == active.end()) {
                spdlog::debug("relay mixer: release decoder for stream {}", it->first);
                it = states_.erase(it);
            } else {
                ++it;
            }
        }
        for (uint32_t id : active) {
            auto dit = descs.find(id);
            const stream_desc* d = dit == descs.end() ? nullptr : dit->second;
            const uint32_t ch = (d && d->channels == 1) ? 1u : 2u;
            const uint32_t fms = (d && d->frame_ms == 20) ? 20u : 10u;
            auto it = states_.find(id);
            if (it == states_.end()) {
                auto st = std::make_unique<per_stream>();
                st->id = id;
                st->channels = ch;
                st->frame_ms = fms;
                st->dec = std::make_unique<opus_decoder>();
                st->dec_ok = st->dec->create(kSampleRate, (int)ch);
                st->dec_buf.assign(5760u * ch, 0);
                if (!st->dec_ok) {
                    spdlog::warn("relay mixer: opus decoder create failed for stream {}", id);
                }
                states_[id] = std::move(st);
            } else if (it->second->channels != ch) {
                auto& st = *it->second;
                st.channels = ch;
                st.frame_ms = fms;
                if (st.dec) st.dec->destroy();
                st.dec_ok = st.dec && st.dec->create(kSampleRate, (int)ch);
                st.dec_buf.assign(5760u * ch, 0);
                st.jitter.clear();
                st.pcm_fifo.clear();
                st.play_started = false;
                st.plc_run = 0;
            } else {
                it->second->frame_ms = fms;
            }
        }

        // 3. Route incoming frames to the active streams; timestamp-based late drop.
        for (auto& f : batch) {
            auto it = states_.find(f.stream_id);
            if (it == states_.end()) continue; // not selected / already gone
            auto& st = *it->second;
            ++st.rx;
            ++rx_frames_;
            update_jitter_target(st, f);
            if (st.play_started && (int32_t)(f.hdr.ts - st.next_play_ts) < 0) {
                ++st.late;
                ++late_drops_;
                continue;
            }
            st.jitter.push_back(std::move(f));
        }

        // 4. Decode + mix one 10 ms frame per active stream, sum in int32.
        int32_t mix[kTickSamples * kOutChannels] = {};
        int first_target = 0;
        int first_buffered = 0;
        bool have_first = false;
        for (auto& [id, stp] : states_) {
            (void)id;
            mix_stream(*stp, mix);
            if (!have_first) {
                have_first = true;
                first_target = stp->target_jitter_ms;
                first_buffered = buffered_ms_of(*stp);
            }
        }

        // 5. Soft limiter -> int16 stereo -> renderer (non-blocking write).
        int16_t out[kTickSamples * kOutChannels];
        for (int i = 0; i < kTickSamples * kOutChannels; ++i) {
            out[i] = (int16_t)soft_limit(mix[i]);
        }
        {
            std::lock_guard<std::mutex> lk(render_mu_);
            if (render_ && render_open_.load(std::memory_order_relaxed)) {
                render_->write(reinterpret_cast<const uint8_t*>(out), sizeof(out));
            }
        }
        ++frames_out_;

        // 6. Publish a stats snapshot for the UI.
        stats_t s;
        s.render_open = render_open_.load(std::memory_order_relaxed);
        s.active_streams = (int)states_.size();
        s.target_jitter_ms = first_target;
        s.buffered_ms = first_buffered;
        s.frames_out = frames_out_;
        s.rx_frames = rx_frames_;
        s.decoded = decoded_;
        s.plc_frames = plc_frames_;
        s.late_drops = late_drops_;
        s.underruns = underruns_;
        s.decode_errors = decode_errors_;
        {
            std::lock_guard<std::mutex> lk(mu_);
            s.overrun_drops = incoming_overrun_;
            s.error = render_error_;
            stats_ = s;
        }
    }
};

std::vector<uint32_t> relay_mixer::compute_active(const std::vector<stream_desc>& streams, listen_mode mode,
                                                  uint32_t single_stream, uint32_t own_stream_id)
{
    std::vector<uint32_t> out;
    for (const auto& s : streams) {
        if (s.stream_id == 0 || s.stream_id == own_stream_id) continue; // never subscribe our own publish
        bool take = false;
        switch (mode) {
        case listen_mode::single_stream:
            take = (single_stream != 0 && s.stream_id == single_stream);
            break;
        case listen_mode::mix_all:
            take = true;
            break;
        case listen_mode::server_source:
            take = is_server_source_kind(s.source_kind);
            break;
        }
        if (take) out.push_back(s.stream_id);
    }
    std::sort(out.begin(), out.end());
    out.erase(std::unique(out.begin(), out.end()), out.end());
    return out;
}

relay_mixer::relay_mixer() : impl_(std::make_unique<impl>()) {}

relay_mixer::~relay_mixer()
{
    if (impl_) impl_->stop();
}

bool relay_mixer::start(const std::string& render_device)
{
    return impl_->start(render_device);
}

void relay_mixer::stop()
{
    impl_->stop();
}

bool relay_mixer::retry_render(const std::string& render_device)
{
    return impl_->retry_render(render_device);
}

void relay_mixer::push_frame(uint16_t stream_id, const uint8_t* v2_frame, size_t v2_frame_len)
{
    impl_->push_frame(stream_id, v2_frame, v2_frame_len);
}

void relay_mixer::set_listen_mode(listen_mode mode)
{
    impl_->set_listen_mode(mode);
}

void relay_mixer::set_single_stream(uint32_t stream_id)
{
    impl_->set_single_stream(stream_id);
}

void relay_mixer::update_streams(const std::vector<stream_desc>& streams, uint32_t own_stream_id)
{
    impl_->update_streams(streams, own_stream_id);
}

void relay_mixer::set_subscribe_callback(std::function<void(const std::vector<uint32_t>&)> cb)
{
    impl_->set_subscribe_callback(std::move(cb));
}

std::vector<uint32_t> relay_mixer::active_streams() const
{
    return impl_->active_streams();
}

relay_mixer::stats_t relay_mixer::stats() const
{
    return impl_->stats();
}
