package io.github.mkckr0.audio_share_app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 8 switches on the Sound page are real per-sample processing, not placeholders: each of the
 * four algorithms is exercised on interleaved stereo int16 PCM and must visibly change the buffer.
 */
class DspTest {

    private fun stereo(frames: Int, sample: (Int) -> Pair<Int, Int>): ByteArray {
        val out = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val (l, r) = sample(i)
            val o = i * 4
            out[o] = (l and 0xFF).toByte()
            out[o + 1] = ((l shr 8) and 0xFF).toByte()
            out[o + 2] = (r and 0xFF).toByte()
            out[o + 3] = ((r shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun shorts(buf: ByteArray): ShortArray {
        val out = ShortArray(buf.size / 2)
        for (i in out.indices) {
            out[i] = ((buf[i * 2].toInt() and 0xFF) or (buf[i * 2 + 1].toInt() shl 8)).toShort()
        }
        return out
    }

    @Test
    fun allOffLeavesBufferUntouched() {
        val buf = stereo(256) { 1234 to -5678 }
        val before = buf.copyOf()
        val dsp = Dsp()
        val touched = dsp.process(buf, 256)
        assertEquals(0, touched)
        assertArrayEquals(before, buf)
    }

    @Test
    fun monoAveragesLeftAndRight() {
        val buf = stereo(128) { 10000 to -10000 }
        val dsp = Dsp().apply { mono = true }
        assertEquals(128 * 4, dsp.process(buf, 128))
        for (s in shorts(buf)) {
            assertEquals(0, s.toInt())
        }
    }

    @Test
    fun denoiseChangesSignal() {
        val frameRate = 48000
        // 50 Hz tone: the ~90 Hz one-pole high-pass attenuates it, so output energy must drop.
        val buf = stereo(9600) { i ->
            val v = (kotlin.math.sin(2.0 * Math.PI * 50.0 * i / frameRate) * 8000).toInt()
            v to v
        }
        val before = buf.copyOf()
        val dsp = Dsp().apply { denoise = true }
        dsp.process(buf, 9600)
        assertNotEquals(before.contentHashCode(), buf.contentHashCode())
        val inPow = shorts(before).sumOf { it.toLong() * it }
        val outPow = shorts(buf).sumOf { it.toLong() * it }
        assertTrue("high-pass + gate must reduce low-frequency energy", outPow < inPow)
    }

    @Test
    fun agcRaisesQuietSignal() {
        val frameRate = 48000
        val buf = stereo(9600) { i ->
            val v = (kotlin.math.sin(2.0 * Math.PI * 440.0 * i / frameRate) * 500).toInt()
            v to v
        }
        val before = shorts(buf.copyOf())
        val dsp = Dsp().apply { agc = true }
        dsp.process(buf, 9600)
        val out = shorts(buf)
        val inTail = before.copyOfRange(4800, before.size).sumOf { it.toLong() * it }
        val outTail = out.copyOfRange(4800, out.size).sumOf { it.toLong() * it }
        assertTrue("AGC must boost a quiet 500-amplitude tone", outTail > inTail * 2)
    }

    @Test
    fun reverbLeavesTailAfterBurst() {
        val buf = stereo(9600) { i ->
            if (i < 480) 6000 to 6000 else 0 to 0
        }
        val before = shorts(buf.copyOf())
        val dsp = Dsp().apply { reverb = true }
        dsp.process(buf, 9600)
        val out = shorts(buf)
        val tailEnergy = out.copyOfRange(2000, out.size).sumOf { kotlin.math.abs(it.toInt()).toLong() }
        val beforeTail = before.copyOfRange(2000, before.size).sumOf { kotlin.math.abs(it.toInt()).toLong() }
        assertEquals(0L, beforeTail)
        assertTrue("reverb must leave a decaying tail after the burst", tailEnergy > 1000L)
    }
}
