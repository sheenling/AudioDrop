/*
 *    Converts whatever the PC sends into the fixed format the injector mix expects:
 *    48 kHz, stereo, signed 16-bit little endian.
 *
 *    The PC sends float32 / stereo / 48 kHz by default (the format advertised as 080110021880f702),
 *    but 8/16/24/32-bit and mono are legal in the protocol, so all of them are accepted here. There
 *    is no resampler: a non-48 kHz stream is rejected by the caller instead of being played at the
 *    wrong pitch.
 */

package io.github.mkckr0.audio_share_app.inject

import java.nio.ByteBuffer
import java.nio.ByteOrder

object Pcm {

    /**
     * Streaming resampler: any sample rate → 48 kHz, stereo interleaved int16. The injection mix
     * (AudioMix) is fixed at 48 kHz while the PC may emit its sound-card mix rate (a 44.1 kHz card
     * sends 44100) — previously rejected outright, demanding a PC settings change some cards cannot
     * make. State MUST persist across packets (phase + previous sample) or every packet boundary
     * clicks once — ~130 clicks/s at 44.1 kHz, worse than no resampler. Linear interpolation is
     * enough for voice: ~4 mul-adds per output frame, far below 1 % CPU at 48 kHz stereo; sinc was
     * rejected on purpose — the goal is no stutter, no clipping, not workstation-grade transparency.
     */
    class Resampler {
        /** Source rate; at 48000 [process] passes through with zero overhead. */
        @Volatile
        var fromRate: Int = TARGET_RATE
            private set

        /**
         * Current output position, in 1/UNIT input frames, relative to this packet's start. Long
         * fixed-point rather than Double: floating-point error accumulates across packets into a
         * slow pitch drift, integer accumulation is exact.
         */
        private var phase = 0L

        /** Last input frame of the previous packet: the interpolation left endpoint for idx==0. */
        private var prevL = 0
        private var prevR = 0

        /** Whether a left endpoint exists. The first packet has none: start from in[0] to avoid a ramp rising from 0. */
        private var primed = false

        /** Reset when the format changes or a stream restarts. */
        fun reset(rate: Int) {
            fromRate = rate
            phase = 0L
            prevL = 0
            prevR = 0
            primed = false
        }

        /**
         * Whether this rate can be resampled (only invalid values are rejected). Any rate works:
         * 44.1 kHz cards, 96 kHz hi-res output, even 8 kHz all convert to 48 kHz.
         */
        fun canHandle(rate: Int): Boolean = rate >= 4_000 && rate <= 192_000

        /**
         * Upper bound on output samples (with a 2-frame margin) produced by [frames] input frames;
         * the caller allocates [process]'s output buffer once from this and reuses it across
         * packets — no allocation on the hot path.
         */
        fun maxOutputSamples(frames: Int): Int {
            val src = fromRate
            if (src <= 0) {
                return 0
            }
            // Ceiling + 2-frame margin: upsampling yields more output than input, and the margin
            // covers the frame the phase carries across the packet boundary.
            val outFrames = (frames.toLong() * TARGET_RATE / src).toInt() + 2
            return outFrames * 2
        }

        /**
         * Converts [frames] input frames to 48 kHz and writes them into [out].
         *
         * @return samples written to [out] (not frames; the caller divides by 2). 0 = no output.
         */
        fun process(
            inL: IntArray,
            inR: IntArray,
            frames: Int,
            out: ShortArray,
        ): Int {
            if (frames <= 0) {
                return 0
            }
            val src = fromRate
            if (src == TARGET_RATE) {
                // Pass-through: most sessions take this path, not a single multiply.
                var o = 0
                for (i in 0 until frames) {
                    if (o + 1 >= out.size) {
                        break
                    }
                    out[o++] = inL[i].toShort()
                    out[o++] = inR[i].toShort()
                }
                prevL = inL[frames - 1]
                prevR = inR[frames - 1]
                primed = true
                return o
            }
            if (src <= 0) {
                return 0
            }
            if (!primed) {
                // No left endpoint yet: start from the first frame and align the output position to it.
                prevL = inL[0]
                prevR = inR[0]
                phase = 0L
                primed = true
            }

            val step = (src.toLong() shl UNIT_BITS) / TARGET_RATE
            val limit = frames.toLong() shl UNIT_BITS
            var o = 0
            while (phase < limit) {
                if (o + 1 >= out.size) {
                    break
                }
                val idx = (phase shr UNIT_BITS).toInt()
                if (idx >= frames) {
                    break
                }
                val frac = (phase and UNIT_MASK).toDouble() / UNIT
                val l1 = inL[idx]
                val r1 = inR[idx]
                val l0 = if (idx == 0) prevL else inL[idx - 1]
                val r0 = if (idx == 0) prevR else inR[idx - 1]
                // Linear interpolation. |l1-l0| ≤ 65535; times frac ∈ [0,1) it cannot overflow Int.
                val vl = (l0 + (l1 - l0) * frac).toInt().coerceIn(-32768, 32767)
                val vr = (r0 + (r1 - r0) * frac).toInt().coerceIn(-32768, 32767)
                out[o++] = vl.toShort()
                out[o++] = vr.toShort()
                phase += step
            }
            // Shift into the next packet's coordinate system: this packet's frames are consumed.
            phase -= limit
            if (phase < 0) {
                phase = 0
            }
            prevL = inL[frames - 1]
            prevR = inR[frames - 1]
            return o
        }

        private companion object {
            const val TARGET_RATE = 48_000

            /** Fixed-point fraction bits. 20 ≈ 1e-6; the 44.1→48 kHz phase error is far below one sample. */
            const val UNIT_BITS = 20
            const val UNIT_MASK = (1L shl UNIT_BITS) - 1
            const val UNIT = (1 shl UNIT_BITS).toDouble()
        }
    }

    /** Bytes per sample for one channel, or 0 when the encoding is not supported. */
    fun bytesPerSample(encoding: Int): Int = when (encoding) {
        android.media.AudioFormat.ENCODING_PCM_8BIT -> 1
        android.media.AudioFormat.ENCODING_PCM_16BIT -> 2
        android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        android.media.AudioFormat.ENCODING_PCM_32BIT -> 4
        android.media.AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    /** Number of 16-bit stereo bytes this packet becomes. */
    fun outputBytes(packetBytes: Int, encoding: Int, channels: Int): Int {
        val bps = bytesPerSample(encoding)
        if (bps == 0 || channels <= 0) {
            return 0
        }
        val frames = packetBytes / (bps * channels)
        return frames * 4
    }

    private fun sampleToShort(buf: ByteBuffer, encoding: Int): Int = when (encoding) {
        android.media.AudioFormat.ENCODING_PCM_8BIT -> ((buf.get().toInt() and 0xFF) - 128) shl 8
        android.media.AudioFormat.ENCODING_PCM_16BIT -> buf.getShort().toInt()
        android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
            val b0 = buf.get().toInt() and 0xFF
            val b1 = buf.get().toInt() and 0xFF
            val b2 = buf.get().toInt()
            (b0 or (b1 shl 8) or (b2 shl 16)) shr 8
        }
        android.media.AudioFormat.ENCODING_PCM_32BIT -> (buf.getInt() shr 16)
        android.media.AudioFormat.ENCODING_PCM_FLOAT -> {
            val f = buf.getFloat()
            (f.coerceIn(-1f, 1f) * 32767f).toInt()
        }
        else -> 0
    }

    /**
     * Converts [data] into [out] as interleaved stereo int16, applying [gain].
     *
     * Returns the number of bytes written. Mono is duplicated to both channels; anything wider than
     * stereo uses the first two channels.
     */
    fun toStereo16(
        data: ByteBuffer,
        encoding: Int,
        channels: Int,
        gain: Float,
        out: ByteArray,
    ): Int {
        val bps = bytesPerSample(encoding)
        if (bps == 0 || channels <= 0) {
            return 0
        }
        val src = data.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val frames = src.remaining() / (bps * channels)
        if (frames <= 0) {
            return 0
        }
        val needed = frames * 4
        if (out.size < needed) {
            return 0
        }

        var o = 0
        for (_f in 0 until frames) {
            var left = 0
            var right = 0
            for (c in 0 until channels) {
                val s = sampleToShort(src, encoding)
                when {
                    c == 0 -> left = s
                    c == 1 -> right = s
                    else -> Unit // downmix: keep the first two channels, drop the rest
                }
            }
            if (channels == 1) {
                right = left
            }
            var l = (left * gain).toInt().coerceIn(-32768, 32767)
            var r = (right * gain).toInt().coerceIn(-32768, 32767)
            if (gain == 1f) {
                l = left
                r = right
            }
            out[o] = (l and 0xFF).toByte()
            out[o + 1] = ((l shr 8) and 0xFF).toByte()
            out[o + 2] = (r and 0xFF).toByte()
            out[o + 3] = ((r shr 8) and 0xFF).toByte()
            o += 4
        }
        return o
    }
}
