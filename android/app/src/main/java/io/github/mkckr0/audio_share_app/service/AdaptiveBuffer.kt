/*
 *    Adaptive output buffer for the playback AudioTrack: converges to the smallest buffer that
 *    does not underrun. 1x stutters and 10x adds latency, and the right multiple depends on this
 *    device's CPU load and Wi-Fi jitter — not something a user can guess. Since API 24,
 *    `setBufferSizeInFrames()` + `getUnderrunCount()` adjust the effective buffer at runtime
 *    (no track rebuild) — exactly the Android-documented approach: shrink stepwise, back off on
 *    underrun. WebRTC's LowLatencyAudioBufferManager adds two rules adopted here: after an
 *    underrun never probe lower again (converge between safe and it), and only a bounded number
 *    of adjustments. Algorithm: start from the system buffer, every [PROBE_INTERVAL_MS] try 25 %
 *    less; if `getUnderrunCount()` grew, fall back to the last known-safe value (current+25 % is
 *    usually still too small and clicks again next round) and stop for good; require
 *    [STABLE_ROUNDS] clean rounds before shrinking again; never below [minFrames] (one device
 *    period) nor above the system buffer (growing has no benefit — the track already holds it).
 *    Cost: two JNI calls per probe, seconds apart, only after successful writes; on the hot path
 *    `onWritten()` is a single integer comparison.
 */

package io.github.mkckr0.audio_share_app.service

import android.media.AudioTrack
import android.util.Log

/**
 * Lets the playback track's buffer converge to the smallest no-stutter value. Both
 * `setBufferSizeInFrames` and `getUnderrunCount` are API 24+, matching the project minSdk.
 */
internal class AdaptiveBuffer(
    private val track: AudioTrack,
    /** System-given ceiling; probing never exceeds it. */
    private val maxFrames: Int,
    /** Floor: one device period; smaller always underruns. */
    private val minFrames: Int,
) {

    private val tag = "AdaptiveBuffer"

    /** Currently applied frame count; starts at the system value. */
    private var currentFrames = maxFrames

    /**
     * Last "confirmed not stuttering" frame count. On underrun we fall back to it — it survived a
     * full interval of real playback, far more reliable than the guessed current+25 % (WebRTC adds
     * a fixed 10 ms once instead; same idea, no need to know the device period).
     */
    private var safeFrames = maxFrames

    /** Underrun count at the last read. */
    private var lastUnderruns = 0

    /** Time of the last probe (ms). */
    private var lastProbeAt = 0L

    /** Writes since the last clock read; initial value makes the first write check immediately as before. */
    private var writesSinceProbe = PROBE_CHECK_WRITES

    /** Consecutive rounds without underrun; only then keep shrinking. */
    private var stableRounds = 0

    /**
     * Whether probing is still running. Set false when the underrun count is unreadable, setting the
     * buffer fails, the floor is reached, or an underrun locked the safe value; [onWritten] then
     * returns immediately.
     */
    @Volatile
    var enabled: Boolean = true
        private set

    /**
     * Called after every successful write. Hot path: normally one counter increment and return.
     */
    fun onWritten() {
        if (!enabled) {
            return
        }
        // Clock read once per 16 writes (~8/s at 48 kHz stereo, was 131/s). With a 2 s probe period
        // a few tens of ms of delay makes no difference, but it saves a syscall on the audio thread.
        if (++writesSinceProbe < PROBE_CHECK_WRITES) {
            return
        }
        writesSinceProbe = 0
        val now = System.currentTimeMillis()
        if (now - lastProbeAt < PROBE_INTERVAL_MS) {
            return
        }
        lastProbeAt = now
        probe()
    }

    private fun probe() {
        val underruns = runCatching { track.underrunCount }.getOrNull() ?: run {
            // This ROM cannot report underruns: disable adaptation and keep the system buffer.
            enabled = false
            Log.i(tag, "underrun count unavailable; keeping the system buffer")
            return
        }

        if (underruns > lastUnderruns) {
            // Last probe went too small: restore the known-safe value and stop shrinking. The old
            // current+25 % fallback was usually still too small — another click 2 s later, so the
            // user heard "a click every two seconds" instead of one adaptation. An underrun means
            // the boundary is found; lock onto the safe value, no more probing.
            val delta = underruns - lastUnderruns
            lastUnderruns = underruns
            val restored = safeFrames > currentFrames
            if (restored) {
                applyFrames(safeFrames)
            }
            enabled = false
            val how = if (restored) "restored to the last known-safe value" else "already at that value"
            Log.i(
                tag,
                "underrun detected (+$delta); probing stopped, buffer is ${currentFrames} frames ($how)"
            )
            return
        }
        lastUnderruns = underruns

        // No underrun: only keep shrinking after several stable rounds, so we never dive right after a restore.
        stableRounds++
        if (stableRounds < STABLE_ROUNDS) {
            return
        }
        stableRounds = 0

        val next = (currentFrames - currentFrames / 4).coerceAtLeast(minFrames)
        if (next >= currentFrames) {
            // Floor reached, nothing left to shrink. Stop probing; no more work at all.
            enabled = false
            Log.i(tag, "buffer settled at ${currentFrames} frames; adaptive probing stopped")
            return
        }
        // Remember the current value before shrinking: it survived [STABLE_ROUNDS] intervals.
        safeFrames = currentFrames
        applyFrames(next)
    }

    private fun applyFrames(frames: Int) {
        val ok = runCatching { track.setBufferSizeInFrames(frames) }.getOrNull()
        if (ok == null || ok < 0) {
            enabled = false
            Log.i(tag, "setBufferSizeInFrames failed; keeping the current buffer")
            return
        }
        // The return value is the ACTUAL frame count applied (the system may refuse or round) — trust it.
        currentFrames = ok
    }

    private companion object {
        /** Probe interval. Too dense oscillates at the boundary, too sparse converges slowly; 2 s balances latency and stability. */
        const val PROBE_INTERVAL_MS = 2_000L

        /** Clock is read once per this many writes (~120 ms at 48 kHz stereo). */
        const val PROBE_CHECK_WRITES = 16

        /** Clean rounds required before shrinking further. */
        const val STABLE_ROUNDS = 3
    }
}
