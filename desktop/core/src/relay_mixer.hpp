/*
   AudioDrop Relay mixer — cloud receive path.

   One mixer thread produces 48 kHz / 16-bit stereo PCM on a 10 ms cadence from
   the Opus streams the relay forwards, and writes it to its own render_manager
   instance (the LAN network_manager does not know about this path).

   Per subscribed stream: a small jitter buffer with timestamp-based late drop,
   an adaptive target of 60–250 ms (boosted on underruns, hard cap 400 ms), an
   opus_decoder and Opus PLC on gaps. Selected streams are summed in int32 and
   passed through a soft-knee limiter before the int16 output.
*/

#ifndef RELAY_MIXER_HPP
#define RELAY_MIXER_HPP

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include <vector>

class relay_mixer {
public:
    enum class listen_mode : int {
        single_stream = 0, // only the stream picked by set_single_stream()
        mix_all = 1,       // every stream in the room except our own
        server_source = 2, // only server-side sources (tone / wav48 / exec)
    };

    struct stream_desc {
        uint32_t stream_id = 0;
        std::string identity;
        std::string label;
        std::string source_kind;
        uint32_t channels = 0;
        uint32_t frame_ms = 0;
    };

    struct stats_t {
        bool render_open = false;
        std::string error;          // render endpoint open error, empty when fine
        int active_streams = 0;
        int target_jitter_ms = 0;   // current adaptive target of the first active stream
        int buffered_ms = 0;        // current buffered audio of the first active stream
        uint64_t frames_out = 0;    // 10 ms output frames written to the renderer
        uint64_t rx_frames = 0;     // MEDIA frames accepted from the relay
        uint64_t decoded = 0;       // Opus packets decoded
        uint64_t plc_frames = 0;    // concealment frames generated
        uint64_t late_drops = 0;    // frames dropped because their timestamp was already past
        uint64_t overrun_drops = 0; // frames dropped from a full incoming queue
        uint64_t underruns = 0;     // playout pauses after a gap
        uint64_t decode_errors = 0;
    };

    /** Server-side agent sources: tone / wav48 / exec (anything that is not a user mic/device). */
    static bool is_server_source_kind(const std::string& kind)
    {
        return kind == "tone" || kind == "wav48" || kind == "exec";
    }

    /** Streams to subscribe for a listen mode; our own published stream is never included. */
    static std::vector<uint32_t> compute_active(const std::vector<stream_desc>& streams, listen_mode mode,
                                                uint32_t single_stream, uint32_t own_stream_id);

    relay_mixer();
    ~relay_mixer();
    relay_mixer(const relay_mixer&) = delete;
    relay_mixer& operator=(const relay_mixer&) = delete;

    /**
     * Opens the render endpoint (device_id empty = system default, 48 kHz / stereo / 16-bit)
     * and starts the 10 ms mixer thread. Returns false when the device could not be opened;
     * the status message stays available in stats().error and retry_render() can reopen it.
     */
    bool start(const std::string& render_device = "");
    void stop();
    /** Reopens the render endpoint after a failure (thread keeps running). */
    bool retry_render(const std::string& render_device = "");

    /** Called from the relay client's io thread: queues one received v2 Opus frame. Non-blocking. */
    void push_frame(uint16_t stream_id, const uint8_t* v2_frame, size_t v2_frame_len);

    void set_listen_mode(listen_mode mode);
    void set_single_stream(uint32_t stream_id);
    /** Latest room stream list and our own stream id (ignored for subscription and for mixing). */
    void update_streams(const std::vector<stream_desc>& streams, uint32_t own_stream_id);
    /** Invoked on the mixer thread whenever the set of subscribed stream ids changes. */
    void set_subscribe_callback(std::function<void(const std::vector<uint32_t>&)> cb);

    std::vector<uint32_t> active_streams() const;
    stats_t stats() const;

private:
    struct impl;
    std::unique_ptr<impl> impl_;
};

#endif // RELAY_MIXER_HPP
