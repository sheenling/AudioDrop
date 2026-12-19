/*
 *    Copyright 2022-2024 mkckr0 <https://github.com/mkckr0>
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */

package io.github.mkckr0.audio_share_app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class JitterBufferTest {
    private fun payload(seq: Int): ByteArray = ByteArray(960) { seq.toByte() }

    @Test
    fun reordersAndDropsDuplicates() {
        val jb = JitterBuffer(10f, 0, 80)
        val p = payload(0)
        assertEquals(0, jb.push(2, 2, 0, payload(2), 0, 960))
        assertEquals(0, jb.push(0, 0, 0, p, 0, 960))
        assertEquals(1, jb.push(0, 0, 0, p, 0, 960)) // duplicate
        assertEquals(0, jb.push(1, 1, 0, payload(1), 0, 960))

        var got = 0
        var guard = 0
        while (got < 3 && guard++ < 100) {
            val f = jb.poll(1) ?: continue
            assertEquals(got, f.seq)
            got++
        }
        assertEquals(3, got)
        assertEquals(0, jb.late)
    }

    @Test
    fun lateFrameCountedAndGapProducesNull() {
        val jb = JitterBuffer(10f, 0, 80)
        assertEquals(0, jb.push(0, 0, 0, payload(0), 0, 960))
        // consume seq 0
        var guard = 0
        while (jb.poll(1) == null && guard++ < 50) { /* wait prebuffer=0 */ }
        // seq 0 was returned by the loop above? re-push properly if not:
        // Use a fresh buffer to keep the assertion deterministic.
        val jb2 = JitterBuffer(1f, 0, 80)
        assertEquals(0, jb2.push(0, 0, 0, payload(0), 0, 960))
        var got: JitterBuffer.Frame? = null
        guard = 0
        while (got == null && guard++ < 100) {
            got = jb2.poll(1)
        }
        assertNotNull(got)
        assertEquals(0, got!!.seq)
        // seq 2 arrives while seq 1 is missing: first gap slot is null (PLC slot) after one frame
        Thread.sleep(3)
        assertEquals(0, jb2.push(2, 2, 0, payload(2), 0, 960))
        assertNull(jb2.poll(1))
        assertEquals(1, jb2.missing)
        // then seq 2 is returned after its frame slot
        var f: JitterBuffer.Frame? = null
        guard = 0
        while (f == null && guard++ < 100) {
            f = jb2.poll(2)
        }
        assertNotNull(f)
        assertEquals(2, f!!.seq)
        // late/old seq
        assertEquals(1, jb2.push(0, 0, 0, payload(0), 0, 960))
    }

    @Test
    fun farAheadFrameDropped() {
        val jb = JitterBuffer(10f, 0, 80)
        assertEquals(0, jb.push(0, 0, 0, payload(0), 0, 960))
        // max frames = 80 / 10 = 8, so diff 9 is beyond the window
        assertEquals(-1, jb.push(9, 9, 0, payload(9), 0, 960))
        assertEquals(1, jb.late)
    }

    @Test
    fun resyncsAfterLongOutageWhenBufferEmpty() {
        val jb = JitterBuffer(7.5f, 0, 80)
        assertEquals(0, jb.push(0, 0, 0, payload(0), 0, 360))
        var got: JitterBuffer.Frame? = null
        var guard = 0
        while (got == null && guard++ < 100) {
            got = jb.poll(1)
        }
        assertNotNull(got)
        assertEquals(0, got!!.seq)
        // Drain so the buffer is empty, then simulate a >80 ms outage: seq jumps far ahead.
        // It must be accepted and re-anchor instead of being dropped forever.
        assertEquals(0, jb.push(500, 500, 0, payload(500), 0, 360))
        var next: JitterBuffer.Frame? = null
        guard = 0
        while (next == null && guard++ < 100) {
            next = jb.poll(1)
        }
        assertNotNull(next)
        assertEquals(500, next!!.seq)
    }

    @Test
    fun concealedEmptySlotsAdvanceSequence() {
        // Outage while the buffer is empty: the sink emits time-based PLC slots. Those slots
        // must advance nextSeq, otherwise the next real packet triggers a second gap round
        // (observed as ~2x outage length of PLC before audio resumes).
        val jb = JitterBuffer(7.5f, 0, 80)
        assertEquals(0, jb.push(0, 0, 0, payload(0), 0, 360))
        var first: JitterBuffer.Frame? = null
        var guard = 0
        while (first == null && guard++ < 100) {
            first = jb.poll(1)
        }
        assertNotNull(first)
        assertEquals(0, first!!.seq)

        // Buffer empty: two 7.5 ms slots elapse and are concealed by the sink.
        jb.noteConcealedSlot()
        jb.noteConcealedSlot()
        assertEquals(2, jb.missing)
        assertEquals(2, jb.plc)

        // seq 3 arrives in its own slot: played immediately, no extra gap slot, no extra counts.
        assertEquals(0, jb.push(3, 3, 0, payload(3), 0, 360))
        val next = jb.poll(1)
        assertNotNull(next)
        assertEquals(3, next!!.seq)
        assertEquals(2, jb.missing)
        assertEquals(2, jb.plc)
    }

    @Test
    fun clockBehindStreamResyncsWhenNoAudioBuffered() {
        // Phone's concealment clock ran ahead of the PC sequence (clock drift across a long
        // outage). Frames arrive behind nextSeq with nothing buffered: a stray late packet is
        // dropped, but three consecutive behind-frames must re-anchor to the live stream
        // instead of dropping audio forever.
        val jb = JitterBuffer(7.5f, 0, 80)
        assertEquals(0, jb.push(0, 0, 0, payload(0), 0, 360))
        var first: JitterBuffer.Frame? = null
        var guard = 0
        while (first == null && guard++ < 100) {
            first = jb.poll(1)
        }
        assertNotNull(first)
        assertEquals(0, first!!.seq)
        repeat(5) { jb.noteConcealedSlot() } // nextSeq = 6

        assertEquals(1, jb.push(3, 3, 0, payload(3), 0, 360)) // behind by 3: dropped, streak 1
        assertEquals(1, jb.push(4, 4, 0, payload(4), 0, 360)) // streak 2
        assertEquals(0, jb.push(5, 5, 0, payload(5), 0, 360)) // streak 3: re-anchor to 5
        val got = jb.poll(1)
        assertNotNull(got)
        assertEquals(5, got!!.seq)
    }

    @Test
    fun resetFlagDiscardsQueueAndAnchorsNewStream() {
        val jb = JitterBuffer(7.5f, 0, 80)
        // Several queued frames from the old capture session
        for (s in 0 until 5) {
            assertEquals(0, jb.push(s, s, 0, payload(s), 0, 360))
        }
        assertEquals(0, jb.push(0, 0, FrameCodec.FLAG_RESET, payload(0), 0, 360))
        // New stream anchored at seq 0 again: old queued frames were cleared and seq 0 returns.
        var first: JitterBuffer.Frame? = null
        var guard = 0
        while (first == null && guard++ < 100) {
            first = jb.poll(1)
        }
        assertNotNull(first)
        assertEquals(0, first!!.seq)
    }
}
