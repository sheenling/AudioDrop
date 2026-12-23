package io.github.mkckr0.audio_share_app.service

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

class RelayProtocolTest {

    @Test
    fun frameRoundTripWithByteByByteFeeding() {
        val body = byteArrayOf(1, 2, 3, 4, 5)
        val wire = RelayFrame.encode(RelayFrame.TYPE_PING, body)
        // u32le len = 1 (type) + body size
        assertEquals(1 + body.size, RelayFrame.getU32LE(wire, 0))
        assertEquals(RelayFrame.TYPE_PING, wire[4].toInt() and 0xFF)
        assertEquals(5 + body.size, wire.size)

        val dec = RelayFrameDecoder()
        var frame: RelayWireFrame? = null
        for (b in wire) {
            dec.append(byteArrayOf(b), 0, 1)
            val f = dec.next()
            if (f != null) {
                assertNull(frame)
                frame = f
            }
        }
        assertNotNull(frame)
        assertEquals(RelayFrame.TYPE_PING, frame!!.type)
        assertArrayEquals(body, frame.body)
        assertNull(dec.next())
        assertEquals(0, dec.buffered())
    }

    @Test
    fun decoderSplitsMultipleFramesInOneChunk() {
        val a = RelayFrame.encode(RelayFrame.TYPE_AUTH, byteArrayOf(9, 9))
        val b = RelayFrame.encode(RelayFrame.TYPE_MEDIA, ByteArray(1200) { it.toByte() })
        val c = RelayFrame.encode(RelayFrame.TYPE_PONG, ByteArray(0))
        val dec = RelayFrameDecoder()
        dec.append(a + b + c, 0, a.size + b.size + c.size)
        val f1 = dec.next()!!
        val f2 = dec.next()!!
        val f3 = dec.next()!!
        assertNull(dec.next())
        assertEquals(RelayFrame.TYPE_AUTH, f1.type)
        assertEquals(2, f1.body.size)
        assertEquals(RelayFrame.TYPE_MEDIA, f2.type)
        assertEquals(1200, f2.body.size)
        assertEquals(127, f2.body[127].toInt() and 0xFF)
        assertEquals(RelayFrame.TYPE_PONG, f3.type)
        assertEquals(0, f3.body.size)
    }

    @Test
    fun decoderAcceptsMaxLengthAndRejectsInvalidLengths() {
        val maxBody = ByteArray(RelayFrame.MAX_LEN - 1)
        val wire = RelayFrame.encode(RelayFrame.TYPE_STREAM_EVENT, maxBody)
        val dec = RelayFrameDecoder()
        dec.append(wire, 0, wire.size)
        val f = dec.next()!!
        assertEquals(RelayFrame.MAX_LEN - 1, f.body.size)

        // Encoding past the limit is refused.
        try {
            RelayFrame.encode(RelayFrame.TYPE_STREAM_EVENT, ByteArray(RelayFrame.MAX_LEN))
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }

        for (badLen in intArrayOf(0, -1, RelayFrame.MAX_LEN + 1, 0x7FFFFFFF)) {
            val d = RelayFrameDecoder()
            val hdr = ByteArray(4)
            RelayFrame.putU32LE(hdr, 0, badLen)
            d.append(hdr, 0, 4)
            try {
                d.next()
                fail("expected RelayProtocolException for len=$badLen")
            } catch (_: RelayProtocolException) {
            }
        }
    }

    @Test
    fun mediaBodyRoundTripKeepsV2HeaderByteForByte() {
        val opus = ByteArray(120) { (it * 3 + 1).toByte() }
        val frame14 = FrameCodec.build(seq = 0x01020304, ts = 0x10203040, flags = FrameCodec.FLAG_RESET or FrameCodec.FLAG_OPUS, payload = opus)
        val body = RelayMedia.buildBody(0xABCD, frame14)
        assertNotNull(body)
        assertEquals(2 + 14 + 120, body!!.size)
        assertEquals(0xABCD, FrameCodec.getShortLE(body, 0))
        // The 14-byte header starts right after the stream id and is untouched.
        assertArrayEquals(frame14.copyOfRange(0, 14), body.copyOfRange(2, 16))

        val wire = RelayMedia.buildFrame(0xABCD, frame14)!!
        assertEquals(RelayFrame.TYPE_MEDIA, wire[4].toInt() and 0xFF)
        val flen = RelayFrame.getU32LE(wire, 0)
        assertTrue(flen <= RelayFrame.MAX_MEDIA_LEN)
        assertEquals(5 + body.size, wire.size)

        val dec = RelayFrameDecoder()
        dec.append(wire, 0, wire.size)
        val parsed = RelayMedia.parseBody(dec.next()!!.body)
        assertNotNull(parsed)
        assertEquals(0xABCD, parsed!!.streamId)
        assertEquals(0x01020304, parsed.header.seq)
        assertEquals(0x10203040, parsed.header.ts)
        assertEquals(FrameCodec.FLAG_OPUS or FrameCodec.FLAG_RESET, parsed.header.flags)
        assertEquals(120, parsed.header.payloadLen)
        assertEquals(120, parsed.payloadLen)
        assertArrayEquals(opus, parsed.payload.copyOfRange(parsed.payloadOffset, parsed.payloadOffset + parsed.payloadLen))
    }

    @Test
    fun mediaRejectsNonOpusAndMalformedBodies() {
        val opusPayload = ByteArray(60) { it.toByte() }
        // PCM frame without the Opus flag: never accepted on the relay.
        val pcmFrame = FrameCodec.build(1, 0, FrameCodec.FLAG_RESET, ByteArray(960))
        assertNull(RelayMedia.buildBody(1, pcmFrame))
        assertNull(RelayMedia.buildFrame(1, pcmFrame))
        // Valid body, content mutated to drop the Opus flag.
        val good = FrameCodec.build(1, 480, FrameCodec.FLAG_OPUS, opusPayload)
        val body = RelayMedia.buildBody(7, good)!!
        val noOpus = body.clone().also { it[2 + 3] = 0 }
        assertNull(RelayMedia.parseBody(noOpus))
        // Stream id 0 is invalid.
        assertNull(RelayMedia.buildBody(0, good))
        assertNull(RelayMedia.parseBody(body.clone().also { it[0] = 0; it[1] = 0 }))
        // Bad version in the inner v2 header.
        val badVersion = body.clone().also { it[2 + 2] = 1 }
        assertNull(RelayMedia.parseBody(badVersion))
        // payload_len mismatch: declared larger than present, smaller than present, zero.
        val declaredLarger = body.clone().also { FrameCodec.putShortLE(it, 2 + 12, 61) }
        assertNull(RelayMedia.parseBody(declaredLarger))
        val declaredSmaller = body.clone().also { FrameCodec.putShortLE(it, 2 + 12, 59) }
        assertNull(RelayMedia.parseBody(declaredSmaller))
        val zeroLen = body.clone().also { FrameCodec.putShortLE(it, 2 + 12, 0) }
        assertNull(RelayMedia.parseBody(zeroLen))
        // Truncated bodies.
        assertNull(RelayMedia.parseBody(ByteArray(3)))
        assertNull(RelayMedia.parseBody(body.copyOfRange(0, body.size - 1)))
        // Empty Opus payload is invalid too.
        val emptyPayload = FrameCodec.build(1, 480, FrameCodec.FLAG_OPUS, ByteArray(0))
        assertNull(RelayMedia.buildBody(7, emptyPayload))
    }

    @Test
    fun mediaFrameStaysWithin1500ByteLimit() {
        val maxOpus = ByteArray(FrameCodec.MAX_PAYLOAD) { it.toByte() }
        val frame = FrameCodec.build(0, 0, FrameCodec.FLAG_OPUS, maxOpus)
        val wire = RelayMedia.buildFrame(65535, frame)!!
        assertTrue(RelayFrame.getU32LE(wire, 0) <= RelayFrame.MAX_MEDIA_LEN)
        // 4 prefix + 1 type + 2 stream + 14 header + 1440 payload = 1461 bytes on the wire.
        assertEquals(1461, wire.size)
    }

    @Test
    fun backoffSequenceAndJitterBounds() {
        assertEquals(500L, RelayBackoff.baseMs(0))
        assertEquals(1000L, RelayBackoff.baseMs(1))
        assertEquals(2000L, RelayBackoff.baseMs(2))
        assertEquals(4000L, RelayBackoff.baseMs(3))
        assertEquals(8000L, RelayBackoff.baseMs(4))
        assertEquals(8000L, RelayBackoff.baseMs(5))
        assertEquals(8000L, RelayBackoff.baseMs(50))

        val rnd = Random(12345)
        for (attempt in 0..9) {
            val base = RelayBackoff.baseMs(attempt)
            val lo = (base * 0.8).toLong()
            val hi = minOf((base * 1.2).toLong() + 1, RelayBackoff.MAX_MS)
            var sawVariation = false
            val first = RelayBackoff.delayMs(attempt, rnd)
            repeat(500) {
                val d = RelayBackoff.delayMs(attempt, rnd)
                assertTrue("delay $d out of [$lo, $hi] for attempt $attempt", d in lo..hi)
                assertTrue(d <= RelayBackoff.MAX_MS)
                if (d != first) sawVariation = true
            }
            assertTrue("jitter should vary delays", sawVariation)
        }
    }

    @Test
    fun relayErrorNamesCoverSpecCodes() {
        assertEquals("BAD_REQUEST", RelayClient.relayErrorName(1))
        assertEquals("AUTH_FAILED", RelayClient.relayErrorName(2))
        assertEquals("AUTH_TIMEOUT", RelayClient.relayErrorName(3))
        assertEquals("REPLACED", RelayClient.relayErrorName(4))
        assertEquals("FORBIDDEN", RelayClient.relayErrorName(5))
        assertEquals("LIMIT_EXCEEDED", RelayClient.relayErrorName(6))
        assertEquals("UNSUPPORTED", RelayClient.relayErrorName(7))
        assertEquals("PROTOCOL_ERROR", RelayClient.relayErrorName(8))
        assertEquals("TIMEOUT", RelayClient.relayErrorName(9))
        assertEquals("INTERNAL", RelayClient.relayErrorName(10))
        assertFalse(RelayClient.relayErrorName(99).isEmpty())
    }

    @Test
    fun unknownAndInternalErrorCodesAreFatalOnlyExplicitSetRetries() {
        // Explicit retryable set: AUTH_TIMEOUT(3), LIMIT_EXCEEDED(6), TIMEOUT(9).
        assertFalse(RelayClient.isFatalErrorCode(0))
        assertFalse(RelayClient.isFatalErrorCode(3))
        assertFalse(RelayClient.isFatalErrorCode(6))
        assertFalse(RelayClient.isFatalErrorCode(9))
        // Everything else non-zero is fatal: bad token/replaced/forbidden/version/protocol/INTERNAL.
        for (code in intArrayOf(1, 2, 4, 5, 7, 8, 10)) {
            assertTrue("code $code should be fatal", RelayClient.isFatalErrorCode(code))
        }
        // Unknown future codes are treated as fatal as well (per audit: fail closed on unknown).
        for (code in intArrayOf(11, 12, 42, 255, -1)) {
            assertTrue("unknown code $code should be fatal", RelayClient.isFatalErrorCode(code))
        }
    }

    @Test
    fun sendResultTriStateAcceptedFlag() {
        assertTrue(RelaySendResult.QUEUED.accepted)
        assertTrue(RelaySendResult.DROPPED.accepted)
        assertFalse(RelaySendResult.CLOSED.accepted)
    }

    @Test
    fun publishResultPolicyClassifiesCurrentAndStaleResults() {
        fun cfg(kind: String, ch: Int = 2) = PublishConfig(
            channels = ch, bitrateBps = 160000, label = "Android", sourceKind = kind, frameMs = 10,
        )
        val mic = cfg("mic")
        val micEqual = cfg("mic")
        val device = cfg("device")

        // Current request: normal outcomes.
        assertEquals(RelayPublishAction.ACCEPT_SUCCESS, RelayPublishPolicy.onResult(true, mic, micEqual))
        assertEquals(RelayPublishAction.REPORT_FAILURE, RelayPublishPolicy.onResult(false, mic, micEqual))

        // User switched source while PUBLISH_REQ was in flight: an OK for the old config is stale,
        // the granted stream must be released and the new config requested; an ERR retries the new one.
        assertEquals(RelayPublishAction.STALE_RELEASE_AND_RETRY, RelayPublishPolicy.onResult(true, mic, device))
        assertEquals(RelayPublishAction.STALE_RETRY, RelayPublishPolicy.onResult(false, mic, device))
        // Same source kind but different channel count is a different config too.
        assertEquals(RelayPublishAction.STALE_RELEASE_AND_RETRY, RelayPublishPolicy.onResult(true, mic, cfg("mic", ch = 1)))
        assertEquals(RelayPublishAction.STALE_RETRY, RelayPublishPolicy.onResult(false, mic, cfg("mic", ch = 1)))

        // Publishing was turned off while in flight: success releases the grant, failure is dropped.
        assertEquals(RelayPublishAction.STALE_RELEASE_AND_RETRY, RelayPublishPolicy.onResult(true, mic, null))
        assertEquals(RelayPublishAction.STALE_DROP, RelayPublishPolicy.onResult(false, mic, null))

        // No request on record: never accepted, never reported.
        assertEquals(RelayPublishAction.STALE_DROP, RelayPublishPolicy.onResult(true, null, mic))
        assertEquals(RelayPublishAction.STALE_DROP, RelayPublishPolicy.onResult(false, null, mic))
        assertEquals(RelayPublishAction.STALE_DROP, RelayPublishPolicy.onResult(true, null, null))
    }
}
