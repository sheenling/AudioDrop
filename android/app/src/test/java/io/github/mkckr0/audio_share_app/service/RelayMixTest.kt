package io.github.mkckr0.audio_share_app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayMixTest {

    @Test
    fun softLimiterIsIdentityBelowKneeAndSymmetric() {
        assertEquals(0, RelayMix.softLimit(0))
        assertEquals(12345, RelayMix.softLimit(12345))
        assertEquals(-12345, RelayMix.softLimit(-12345))
        assertEquals(RelayMix.KNEE, RelayMix.softLimit(RelayMix.KNEE))
        assertEquals(-RelayMix.KNEE, RelayMix.softLimit(-RelayMix.KNEE))
        var prev = RelayMix.softLimit(RelayMix.KNEE)
        for (x in intArrayOf(24577, 30000, 32767, 32768, 65534, 100000, 262136, 1_000_000)) {
            val pos = RelayMix.softLimit(x)
            val neg = RelayMix.softLimit(-x)
            // Compressed but never wrapped, never beyond full scale, and symmetric.
            assertTrue("$x -> $pos", pos in RelayMix.KNEE..RelayMix.CEIL)
            assertEquals(-pos, neg)
            assertTrue(pos >= prev) // non-decreasing
            prev = pos
        }
        // Two full-scale streams summed: still inside 16-bit and louder than one stream.
        val two = RelayMix.softLimit(32767 + 32767)
        assertTrue(two in (RelayMix.KNEE + 1)..RelayMix.CEIL)
        assertTrue(two > RelayMix.softLimit(32767))
        // Sum of 8 streams: hard-clamped below full scale instead of overflowing.
        val eight = RelayMix.softLimit(8 * 32767)
        assertTrue(eight in RelayMix.KNEE..RelayMix.CEIL)
        assertTrue(eight > two)
    }

    @Test
    fun mixToOutputSumsAndLimits() {
        val acc = IntArray(RelayMix.TICK_SHORTS)
        val out = ShortArray(RelayMix.TICK_SHORTS)
        acc[0] = 100 + 200
        acc[1] = -100 - 250
        acc[2] = 30000 + 30000
        acc[3] = -30000 - 30000
        acc[4] = 0
        RelayMix.mixToOutput(acc, out)
        assertEquals(300.toShort(), out[0])
        assertEquals((-350).toShort(), out[1])
        assertEquals(RelayMix.softLimit(60000).toShort(), out[2])
        assertEquals(RelayMix.softLimit(-60000).toShort(), out[3])
        assertEquals(0.toShort(), out[4])
        assertTrue(out[2] > 0)
        assertTrue(out[3] < 0)
    }

    @Test
    fun listenModeSelectionRules() {
        val streams = listOf(
            1 to "mic",
            2 to "tone",
            3 to "device",
            4 to "exec",
            5 to "wav48",
            6 to "unknown",
        )
        val subs = setOf(1, 2, 3, 4, 6)
        val none = emptySet<Int>()

        // SINGLE: only the selected stream, and only when subscribed.
        assertEquals(listOf(1), RelayMixSelection.select(RelayListenMode.SINGLE, 1, streams, subs, none))
        assertEquals(listOf(2), RelayMixSelection.select(RelayListenMode.SINGLE, 2, streams, subs, none))
        assertEquals(emptyList<Int>(), RelayMixSelection.select(RelayListenMode.SINGLE, 5, streams, subs, none))
        assertEquals(emptyList<Int>(), RelayMixSelection.select(RelayListenMode.SINGLE, 0, streams, subs, none))
        assertEquals(emptyList<Int>(), RelayMixSelection.select(RelayListenMode.SINGLE, 99, streams, subs, none))

        // MIX_ALL: every subscribed present stream, sorted; muted excluded.
        assertEquals(listOf(1, 2, 3, 4, 6), RelayMixSelection.select(RelayListenMode.MIX_ALL, 1, streams, subs, none))
        assertEquals(listOf(1, 3, 4, 6), RelayMixSelection.select(RelayListenMode.MIX_ALL, 1, streams, subs, setOf(2)))
        assertEquals(emptyList<Int>(), RelayMixSelection.select(RelayListenMode.MIX_ALL, 1, streams, none, none))

        // SERVER_ONLY: only server-side sources (tone / wav48 / exec) among subscribed streams.
        assertEquals(listOf(2, 4), RelayMixSelection.select(RelayListenMode.SERVER_ONLY, 1, streams, subs, none))
        assertEquals(listOf(4), RelayMixSelection.select(RelayListenMode.SERVER_ONLY, 1, streams, subs, setOf(2)))
        val subsAll = setOf(1, 2, 3, 4, 5, 6)
        assertEquals(listOf(2, 4, 5), RelayMixSelection.select(RelayListenMode.SERVER_ONLY, 1, streams, subsAll, none))
        assertEquals(listOf(2, 5), RelayMixSelection.select(RelayListenMode.SERVER_ONLY, 1, streams, setOf(2, 5), none))

        assertTrue(RelayMixSelection.isServerSource("tone"))
        assertTrue(RelayMixSelection.isServerSource("WAV48"))
        assertTrue(RelayMixSelection.isServerSource("exec"))
        assertFalse(RelayMixSelection.isServerSource("mic"))
        assertFalse(RelayMixSelection.isServerSource("device"))
        assertFalse(RelayMixSelection.isServerSource(""))
    }

    @Test
    fun adaptiveJitterGrowsOnIssuesAndDecaysWhenStable() {
        val j = AdaptiveJitter()
        assertEquals(60, j.targetMs)
        j.onUnderrunOrLate()
        assertEquals(80, j.targetMs)
        j.onUnderrunOrLate()
        assertEquals(100, j.targetMs)
        // A gap larger than half the target also grows it; a small gap does not.
        j.onArrivalGap(20)
        assertEquals(100, j.targetMs)
        j.onArrivalGap(80)
        assertEquals(120, j.targetMs)
        // Grows to maxMs (250) and never beyond.
        repeat(50) { j.onUnderrunOrLate() }
        assertEquals(250, j.targetMs)

        // Decays 1 ms per 5 s of clean 10 ms ticks (500 ticks) back down to the 60 ms floor.
        repeat(499) { j.onStableTick() }
        assertEquals(250, j.targetMs)
        j.onStableTick()
        assertEquals(249, j.targetMs)
        // An issue resets the stable counter.
        repeat(300) { j.onStableTick() }
        j.onUnderrunOrLate()
        assertEquals(250, j.targetMs)
        repeat(499) { j.onStableTick() }
        assertEquals(250, j.targetMs)
        repeat(500 * 300) { j.onStableTick() }
        assertEquals(60, j.targetMs)
        j.reset()
        assertEquals(60, j.targetMs)
    }

    @Test
    fun adaptiveJitterRespectsConfiguredCap() {
        // maxMs above the hard cap is clamped to capMs.
        val capped = AdaptiveJitter(minMs = 60, maxMs = 500, capMs = 400)
        assertEquals(60, capped.targetMs)
        repeat(40) { capped.onUnderrunOrLate() }
        assertEquals(400, capped.targetMs)
        // minMs below 60 is allowed to stay at minMs, but the default range is 60..250.
        val narrow = AdaptiveJitter(minMs = 60, maxMs = 100, capMs = 400)
        repeat(10) { narrow.onUnderrunOrLate() }
        assertEquals(100, narrow.targetMs)
    }
}
