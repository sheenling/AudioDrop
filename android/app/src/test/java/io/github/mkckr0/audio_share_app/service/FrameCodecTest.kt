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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FrameCodecTest {
    @Test
    fun headerRoundTrip() {
        val payload = ByteArray(1440) { (it and 0xFF).toByte() }
        val frame = FrameCodec.build(0x12345678, 0x9ABCDEF0.toInt(), FrameCodec.FLAG_RESET or FrameCodec.FLAG_OPUS, payload)
        assertEquals(FrameCodec.HEADER_SIZE + 1440, frame.size)
        assertEquals(0x41, frame[0].toInt() and 0xFF)
        assertEquals(0x44, frame[1].toInt() and 0xFF)
        assertEquals(2, frame[2].toInt() and 0xFF)
        assertEquals(FrameCodec.FLAG_RESET or FrameCodec.FLAG_OPUS, frame[3].toInt() and 0xFF)
        val h = FrameCodec.parse(frame, 0, frame.size)
        assertNotNull(h)
        assertEquals(0x12345678, h!!.seq)
        assertEquals(0x9ABCDEF0.toInt(), h.ts)
        assertEquals(1440, h.payloadLen)
        assertArrayEquals(payload, frame.copyOfRange(FrameCodec.HEADER_SIZE, frame.size))
    }

    @Test
    fun malformedFramesRejected() {
        val ok = FrameCodec.build(1, 2, 0, ByteArray(960))
        assertNull(FrameCodec.parse(ByteArray(10), 0, 10))
        val badMagic = ok.clone().also { it[0] = 0 }
        assertNull(FrameCodec.parse(badMagic, 0, badMagic.size))
        val badVersion = ok.clone().also { it[2] = 1 }
        assertNull(FrameCodec.parse(badVersion, 0, badVersion.size))
        // payload_len larger than received frame
        assertNull(FrameCodec.parse(ok, 0, ok.size - 1))
        // payload_len > 1440
        val tooBig = ok.clone()
        FrameCodec.putShortLE(tooBig, 12, 1441)
        assertNull(FrameCodec.parse(tooBig, 0, tooBig.size))
    }

    @Test
    fun seqWrapUsesSignedDifference() {
        assertEquals(1, FrameCodec.seqDiff(0, -1))
        assertEquals(-1, FrameCodec.seqDiff(-1, 0))
        assertEquals(5, FrameCodec.seqDiff(5, 0))
    }
}
