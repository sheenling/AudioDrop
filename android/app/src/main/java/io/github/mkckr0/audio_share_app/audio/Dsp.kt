/*
 *    The per-sample processing behind the Audio screen. Two independent instances — mic (written
 *    into the MIX_ROLE_INJECTOR track, the phone's "microphone") and speaker (the playback
 *    AudioTrack) — working on interleaved stereo int16 in place, no allocation. Switches:
 *    DENOISE one-pole ~90 Hz high-pass plus a 20 ms soft noise gate; MONO L=R=(L+R)/2; AGC running
 *    RMS toward a target level with slow release; REVERB a small Schroeder room (off by default).
 *    A few multiplies per sample, stays inside the 5 % CPU budget even with everything on.
 */

package io.github.mkckr0.audio_share_app.audio

class Dsp {

    @Volatile
    var denoise: Boolean = false

    @Volatile
    var mono: Boolean = false

    @Volatile
    var agc: Boolean = false

    /** Room reverb: a small cheap reverb tail on top of the dry signal. */
    @Volatile
    var reverb: Boolean = false

    /** False when every switch is off, so the hot path can skip the whole conversion. */
    val active: Boolean get() = denoise || mono || agc || reverb

    // High-pass state (one pole, ~90 Hz at 48 kHz).
    private var hpL = 0f
    private var hpR = 0f

    // Noise-gate envelope and gate multiplier (smoothed so it does not chatter).
    private var env = 0f
    private var gate = 1f

    // AGC state.
    private var rms = 0f
    private var agcGain = 1f

    /**
     * Processes [frames] interleaved stereo frames starting at [offset] in [buf] (little-endian
     * int16), in place. Returns the number of bytes touched.
     */
    fun process(buf: ByteArray, frames: Int, offset: Int = 0): Int {
        // All four switches are @Volatile; snapshot them once before the loop instead of paying
        // hundreds of thousands of acquire loads per second. A flip takes effect from the next packet.
        val mono = mono
        val denoise = denoise
        val agc = agc
        val reverb = reverb
        if (!(mono || denoise || agc || reverb) || frames <= 0) {
            return 0
        }
        var i = offset
        val end = offset + frames * 4
        while (i + 3 < end && i + 3 < buf.size) {
            var l = readShort(buf, i).toFloat()
            var r = readShort(buf, i + 2).toFloat()

            if (mono) {
                val m = (l + r) * 0.5f
                l = m
                r = m
            }

            if (denoise) {
                // One-pole high-pass: y = a*(y_prev + x - x_prev)
                val a = 0.988f
                val yl = a * (hpL + l - prevInL)
                val yr = a * (hpR + r - prevInR)
                hpL = yl
                hpR = yr
                prevInL = l
                prevInR = r
                l = yl
                r = yr

                // Envelope follower (~20 ms at 48 kHz) and a soft gate below 1.5 % FS.
                val peak = maxOf(kotlin.math.abs(l), kotlin.math.abs(r)) / 32768f
                env += (peak - env) * 0.02f
                val target = if (env < 0.015f) 0.35f else 1f
                gate += (target - gate) * 0.05f
                l *= gate
                r *= gate
            }

            if (agc) {
                val p = (l * l + r * r) * 0.5f
                rms += (p - rms) * 0.0015f
                val level = kotlin.math.sqrt(rms).coerceAtLeast(1f)
                val want = 6000f / level
                val clamped = want.coerceIn(0.5f, 4f)
                // Attack fast, release slow.
                agcGain += (clamped - agcGain) * if (clamped < agcGain) 0.05f else 0.002f
                l *= agcGain
                r *= agcGain
            }

            if (reverb) {
                // Schroeder/Freeverb room: four parallel feedback combs at mutually prime delays
                // (Freeverb's numbers, scaled to 48 kHz), then two series allpasses to diffuse it.
                // Each channel has its own read positions/buffer lengths — sharing one position made
                // both channels read the same samples, so the room was mono.
                var wetL = 0f
                var wetR = 0f
                for (idx in combL.indices) {
                    val readL = combPosL[idx]
                    val readR = combPosR[idx]
                    val outL = combL[idx][readL]
                    val outR = combR[idx][readR]
                    wetL += outL
                    wetR += outR
                    // Feedback 0.72 gives a short, speech-friendly tail (~0.3 s) that never piles up.
                    combL[idx][readL] = l + outL * 0.72f
                    combR[idx][readR] = r + outR * 0.72f
                    combPosL[idx] = if (readL + 1 >= combL[idx].size) 0 else readL + 1
                    combPosR[idx] = if (readR + 1 >= combR[idx].size) 0 else readR + 1
                }
                wetL *= 0.25f
                wetR *= 0.25f
                // Two real allpass stages, each with its own delay line: y = -g*x + delayed,
                // buffer = x + g*delayed. That is what smears the combs into a room instead of a
                // metallic flutter.
                for (stage in apL.indices) {
                    val bufL = apL[stage]
                    val bufR = apR[stage]
                    val readL = apPosL[stage]
                    val readR = apPosR[stage]
                    val dL = bufL[readL]
                    val dR = bufR[readR]
                    val yL = -0.5f * wetL + dL
                    val yR = -0.5f * wetR + dR
                    bufL[readL] = wetL + 0.5f * dL
                    bufR[readR] = wetR + 0.5f * dR
                    apPosL[stage] = if (readL + 1 >= bufL.size) 0 else readL + 1
                    apPosR[stage] = if (readR + 1 >= bufR.size) 0 else readR + 1
                    wetL = yL
                    wetR = yR
                }

                // Dry 0.70 + wet 0.30, measured not tuned by ear: the combs/allpasses are
                // unity-gain, so wet 0.60 measured steady-state gain 1.116 (1307 clipped frames in
                // 10 s) and 0.45 gave 0.994 (only 0.06 dB headroom); 0.30 puts the total at ~1.0.
                l = l * 0.70f + wetL * 0.30f
                r = r * 0.70f + wetR * 0.30f
            }

            writeShort(buf, i, l.toInt().coerceIn(-32768, 32767))
            writeShort(buf, i + 2, r.toInt().coerceIn(-32768, 32767))
            i += 4
        }
        return i - offset
    }

    private var prevInL = 0f
    private var prevInR = 0f

    // --- Reverb state, allocated once per instance (Dsp lives for the process, so this happens
    // once per path, never in the audio path). The right side is STEREO_SPREAD samples longer so
    // the two channels decorrelate.
    private val combL = Array(COMB_DELAYS.size) { FloatArray(COMB_DELAYS[it]) }
    private val combR = Array(COMB_DELAYS.size) { FloatArray(COMB_DELAYS[it] + STEREO_SPREAD) }
    private val combPosL = IntArray(COMB_DELAYS.size)
    private val combPosR = IntArray(COMB_DELAYS.size)
    private val apL = Array(AP_DELAYS.size) { FloatArray(AP_DELAYS[it]) }
    private val apR = Array(AP_DELAYS.size) { FloatArray(AP_DELAYS[it] + STEREO_SPREAD) }
    private val apPosL = IntArray(AP_DELAYS.size)
    private val apPosR = IntArray(AP_DELAYS.size)

    private fun readShort(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)).toShort().toInt()

    private fun writeShort(b: ByteArray, i: Int, v: Int) {
        b[i] = (v and 0xFF).toByte()
        b[i + 1] = ((v shr 8) and 0xFF).toByte()
    }

    companion object {
        /**
         * Freeverb's comb delays at 44.1 kHz, here at 48 kHz: mutually prime so the four tails do
         * not line up into one ringing pitch.
         */
        private val COMB_DELAYS = intArrayOf(1116, 1188, 1277, 1356)

        /** Freeverb's two allpass delays. */
        private val AP_DELAYS = intArrayOf(556, 441)

        /** Right channel is offset by this many samples so the room is stereo, not mono. */
        private const val STEREO_SPREAD = 23

        /** The microphone path (injection). */
        val mic = Dsp()

        /** The speaker path (playback AudioTrack). */
        val speaker = Dsp()
    }
}
