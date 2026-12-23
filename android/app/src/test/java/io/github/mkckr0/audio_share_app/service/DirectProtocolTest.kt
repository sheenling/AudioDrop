package io.github.mkckr0.audio_share_app.service

import io.github.mkckr0.audio_share_app.relay.pb.AuthRequest
import io.github.mkckr0.audio_share_app.relay.pb.Codec
import io.github.mkckr0.audio_share_app.relay.pb.Error as PbError
import io.github.mkckr0.audio_share_app.relay.pb.Grants
import io.github.mkckr0.audio_share_app.relay.pb.Ping
import io.github.mkckr0.audio_share_app.relay.pb.Pong
import io.github.mkckr0.audio_share_app.relay.pb.PublishRequest
import io.github.mkckr0.audio_share_app.relay.pb.PublishResult
import io.github.mkckr0.audio_share_app.relay.pb.Unpublish
import io.github.mkckr0.audio_share_app.relay.pb.Welcome
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.Random

class DirectProtocolTest {

    // ------------------------------------------------------------------ pairing code

    @Test
    fun pairingCodeKeepsLeadingZerosAndUsesSixDigits() {
        val zeros = object : Random() {
            override fun nextInt(bound: Int): Int {
                assertEquals(10, bound)
                return 0
            }
        }
        assertEquals("000000", DirectProtocol.generatePairingCode(zeros))

        val digits = intArrayOf(0, 0, 0, 1, 2, 3)
        var idx = 0
        val seq = object : Random() {
            override fun nextInt(bound: Int): Int {
                assertEquals(10, bound)
                return digits[idx++]
            }
        }
        assertEquals("000123", DirectProtocol.generatePairingCode(seq))
        assertEquals(digits.size, idx)

        val rnd = Random(20261223)
        repeat(1000) {
            val code = DirectProtocol.generatePairingCode(rnd)
            assertEquals(6, code.length)
            assertTrue("invalid code '$code'", DirectProtocol.isValidPairingCode(code))
            assertTrue(code.all { it in '0'..'9' })
        }
    }

    @Test
    fun pairingCodeValidityAcceptsOnlySixAsciiDigits() {
        assertTrue(DirectProtocol.isValidPairingCode("000000"))
        assertTrue(DirectProtocol.isValidPairingCode("999999"))
        assertTrue(DirectProtocol.isValidPairingCode("427401"))
        assertFalse(DirectProtocol.isValidPairingCode(""))
        assertFalse(DirectProtocol.isValidPairingCode("12345"))
        assertFalse(DirectProtocol.isValidPairingCode("1234567"))
        assertFalse(DirectProtocol.isValidPairingCode("12345a"))
        assertFalse(DirectProtocol.isValidPairingCode("12 345"))
        assertFalse(DirectProtocol.isValidPairingCode("-12345"))
        assertFalse(DirectProtocol.isValidPairingCode("12345\n"))
        // Full-width digits are not ASCII digits.
        assertFalse(DirectProtocol.isValidPairingCode("\uFF11\uFF12\uFF13\uFF14\uFF15\uFF16"))
    }

    @Test
    fun constantTimeEqualsMatchesByteEquality() {
        assertTrue(DirectProtocol.constantTimeEquals("012345", "012345"))
        assertFalse(DirectProtocol.constantTimeEquals("012345", "012346"))
        assertFalse(DirectProtocol.constantTimeEquals("012345", "01234"))
        assertFalse(DirectProtocol.constantTimeEquals("012345", "112345"))
        assertFalse(DirectProtocol.constantTimeEquals("", "0"))
        assertTrue(DirectProtocol.constantTimeEquals("", ""))
        assertTrue(DirectProtocol.constantTimeEquals("配对码", "配对码"))
        assertFalse(DirectProtocol.constantTimeEquals("配对码", "配对吗"))
    }

    @Test
    fun nonzeroSessionIdNeverReturnsZero() {
        val rnd = SecureRandom()
        repeat(200) { assertTrue(DirectProtocol.nonzeroSessionId(rnd) != 0L) }
        // A source that yields zero first must be skipped, not returned.
        val zeroFirst = object : SecureRandom() {
            private var first = true
            override fun nextLong(): Long {
                if (first) {
                    first = false
                    return 0L
                }
                return 0x0102030405060708L
            }
        }
        assertEquals(0x0102030405060708L, DirectProtocol.nonzeroSessionId(zeroFirst))
    }

    // ------------------------------------------------------------------ auth decision policy (docs/20 §3)

    @Test
    fun authDecisionFollowsDocumentedValidationOrder() {
        // 1. No AUTH within the 10 s window wins over everything else.
        assertEquals(
            DirectProtocol.AuthDecision.AUTH_TIMEOUT,
            DirectProtocol.decideAuth(
                timedOut = true, isAuthFrame = false, malformed = true,
                protoMin = 0, protoMax = 0, busy = true, codeMatches = false,
            ),
        )
        // 2. First frame is not AUTH beats malformed / version / busy / code checks.
        assertEquals(
            DirectProtocol.AuthDecision.PROTOCOL_ERROR,
            DirectProtocol.decideAuth(
                timedOut = false, isAuthFrame = false, malformed = true,
                protoMin = 1, protoMax = 1, busy = true, codeMatches = true,
            ),
        )
        // 3. Malformed AUTH protobuf -> BAD_REQUEST.
        assertEquals(
            DirectProtocol.AuthDecision.BAD_REQUEST,
            DirectProtocol.decideAuth(
                timedOut = false, isAuthFrame = true, malformed = true,
                protoMin = 1, protoMax = 1, busy = false, codeMatches = true,
            ),
        )
        // 3b. Bad proto_min / proto_max range -> BAD_REQUEST (checked before UNSUPPORTED).
        for ((min, max) in listOf(0 to 0, 0 to 1, 1 to 0, 2 to 1, 0 to 2, 5 to 3)) {
            assertEquals(
                "range $min..$max",
                DirectProtocol.AuthDecision.BAD_REQUEST,
                DirectProtocol.decideAuth(
                    timedOut = false, isAuthFrame = true, malformed = false,
                    protoMin = min, protoMax = max, busy = true, codeMatches = false,
                ),
            )
        }
        // 4. No overlap with version 1 -> UNSUPPORTED (checked before busy / code).
        for ((min, max) in listOf(2 to 2, 2 to 3, 3 to 9)) {
            assertEquals(
                "range $min..$max",
                DirectProtocol.AuthDecision.UNSUPPORTED,
                DirectProtocol.decideAuth(
                    timedOut = false, isAuthFrame = true, malformed = false,
                    protoMin = min, protoMax = max, busy = true, codeMatches = false,
                ),
            )
        }
        // 5. Another guest is connected -> LIMIT_EXCEEDED (checked before the code compare).
        assertEquals(
            DirectProtocol.AuthDecision.LIMIT_EXCEEDED,
            DirectProtocol.decideAuth(
                timedOut = false, isAuthFrame = true, malformed = false,
                protoMin = 1, protoMax = 1, busy = true, codeMatches = false,
            ),
        )
        assertEquals(
            DirectProtocol.AuthDecision.LIMIT_EXCEEDED,
            DirectProtocol.decideAuth(
                timedOut = false, isAuthFrame = true, malformed = false,
                protoMin = 1, protoMax = 2, busy = true, codeMatches = true,
            ),
        )
        // 6. Wrong pairing code -> AUTH_FAILED.
        assertEquals(
            DirectProtocol.AuthDecision.AUTH_FAILED,
            DirectProtocol.decideAuth(
                timedOut = false, isAuthFrame = true, malformed = false,
                protoMin = 1, protoMax = 1, busy = false, codeMatches = false,
            ),
        )
        // 7. Valid AUTH (exact version 1, or a range that includes 1).
        assertEquals(
            DirectProtocol.AuthDecision.OK,
            DirectProtocol.decideAuth(
                timedOut = false, isAuthFrame = true, malformed = false,
                protoMin = 1, protoMax = 1, busy = false, codeMatches = true,
            ),
        )
        assertEquals(
            DirectProtocol.AuthDecision.OK,
            DirectProtocol.decideAuth(
                timedOut = false, isAuthFrame = true, malformed = false,
                protoMin = 1, protoMax = 2, busy = false, codeMatches = true,
            ),
        )
    }

    // ------------------------------------------------------------------ publish validation (same as Go relay server)

    @Test
    fun publishValidationMatrixMatchesRelayServer() {
        fun v(
            codec: Int = DirectProtocol.CODEC_OPUS,
            rate: Int = 48000,
            channels: Int = 2,
            frameMs: Int = 10,
            bitrate: Int = 160000,
        ): String? = DirectProtocol.validatePublish(codec, rate, channels, frameMs, bitrate)

        // Baseline + full accepted matrix.
        assertNull(v())
        for (ch in intArrayOf(1, 2)) {
            for (frame in intArrayOf(10, 20)) {
                for (bitrate in intArrayOf(6000, 48000, 160000, 256000)) {
                    assertNull("ch=$ch frame=$frame bitrate=$bitrate", v(channels = ch, frameMs = frame, bitrate = bitrate))
                }
            }
        }
        // Codec: only CODEC_OPUS (1).
        assertEquals("unsupported codec (only CODEC_OPUS is supported)", v(codec = 0))
        assertEquals("unsupported codec (only CODEC_OPUS is supported)", v(codec = 2))
        // Sample rate is pinned to 48000 (checked before channels/frame/bitrate).
        assertEquals("sample_rate must be 48000", v(rate = 44100, channels = 3, frameMs = 5, bitrate = 1))
        assertEquals("sample_rate must be 48000", v(rate = 96000))
        assertEquals("sample_rate must be 48000", v(rate = 0))
        // Channels: 1 or 2.
        assertEquals("channels must be 1 or 2", v(channels = 0))
        assertEquals("channels must be 1 or 2", v(channels = 3))
        assertEquals("channels must be 1 or 2", v(channels = 0xFFFFFFFF.toInt()))
        // Frame length: 10 or 20 ms.
        assertEquals("frame_ms must be 10 or 20", v(frameMs = 0))
        assertEquals("frame_ms must be 10 or 20", v(frameMs = 5))
        assertEquals("frame_ms must be 10 or 20", v(frameMs = 40))
        // Bitrate bounds are inclusive: 6000..256000.
        assertEquals("bitrate_bps must be in [6000, 256000]", v(bitrate = 5999))
        assertEquals("bitrate_bps must be in [6000, 256000]", v(bitrate = 256001))
        assertEquals("bitrate_bps must be in [6000, 256000]", v(bitrate = 0))
        // Validation order matches the Go server: codec -> rate -> channels -> frame -> bitrate.
        assertEquals("unsupported codec (only CODEC_OPUS is supported)", v(codec = 7, rate = 1, channels = 7, frameMs = 7, bitrate = 1))
        assertEquals("channels must be 1 or 2", v(channels = 7, frameMs = 7, bitrate = 1))
        assertEquals("frame_ms must be 10 or 20", v(frameMs = 7, bitrate = 1))
        assertEquals("bitrate_bps must be in [6000, 256000]", v(bitrate = 1))
    }

    // ------------------------------------------------------------------ helpers

    @Test
    fun truncateUtf8NeverSplitsCodePoints() {
        assertEquals("", DirectProtocol.truncateUtf8("abc", 0))
        assertEquals("abc", DirectProtocol.truncateUtf8("abc", 3))
        assertEquals("abc", DirectProtocol.truncateUtf8("abc", 10))
        assertEquals("ab", DirectProtocol.truncateUtf8("abc", 2))
        // 48 ASCII bytes: exactly the label limit.
        val longAscii = "Android ".repeat(10)
        val cut = DirectProtocol.truncateUtf8(longAscii, DirectProtocol.MAX_LABEL_BYTES)
        assertEquals(48, cut.toByteArray(Charsets.UTF_8).size)
        assertEquals(longAscii.take(48), cut)
        // CJK: 3 UTF-8 bytes each -> 16 chars = 48 bytes, the 17th would exceed the cap.
        val cjk = "山".repeat(20)
        val cutCjk = DirectProtocol.truncateUtf8(cjk, DirectProtocol.MAX_LABEL_BYTES)
        assertEquals(16, cutCjk.length)
        assertEquals(48, cutCjk.toByteArray(Charsets.UTF_8).size)
        // 4-byte emoji does not fit into a 3-byte budget after "a".
        assertEquals("a", DirectProtocol.truncateUtf8("a\uD83C\uDFB5", 3))
        assertEquals("a\uD83C\uDFB5", DirectProtocol.truncateUtf8("a\uD83C\uDFB5", 5))
    }

    @Test
    fun protocolConstantsMatchDocs20() {
        assertEquals(42740, DirectProtocol.DEFAULT_PORT)
        assertEquals(6, DirectProtocol.PAIRING_CODE_LENGTH)
        assertEquals(1, DirectProtocol.PROTOCOL_VERSION)
        assertEquals(10_000, DirectProtocol.AUTH_WINDOW_MS)
        assertEquals(5_000, DirectProtocol.HEARTBEAT_MS)
        assertEquals(20_000, DirectProtocol.LIVENESS_TIMEOUT_MS)
        assertEquals(16384, DirectProtocol.MAX_FRAME_BYTES)
        assertEquals(1500, DirectProtocol.MAX_MEDIA_FRAME_BYTES)
        assertEquals(48, DirectProtocol.MAX_LABEL_BYTES)
        // ADP/1 uses a subset of the ARP/1 type bytes.
        assertEquals(0x01, RelayFrame.TYPE_AUTH)
        assertEquals(0x02, RelayFrame.TYPE_WELCOME)
        assertEquals(0x03, RelayFrame.TYPE_PUBLISH_REQ)
        assertEquals(0x04, RelayFrame.TYPE_PUBLISH_RESULT)
        assertEquals(0x07, RelayFrame.TYPE_PING)
        assertEquals(0x08, RelayFrame.TYPE_PONG)
        assertEquals(0x09, RelayFrame.TYPE_ERROR)
        assertEquals(0x0A, RelayFrame.TYPE_UNPUBLISH)
        assertEquals(0x10, RelayFrame.TYPE_MEDIA)
    }

    // ------------------------------------------------------------------ protobuf control frames over ARP framing

    private fun encodeDecode(type: Int, body: ByteArray): RelayWireFrame {
        val wire = RelayFrame.encode(type, body)
        val dec = RelayFrameDecoder()
        // Feed in two chunks to exercise the incremental decoder too.
        val half = wire.size / 2
        dec.append(wire, 0, half)
        assertNull(dec.next())
        dec.append(wire, half, wire.size - half)
        val frame = dec.next()
        assertNotNull(frame)
        assertNull(dec.next())
        assertEquals(0, dec.buffered())
        return frame!!
    }

    @Test
    fun controlFramesRoundTripThroughRelayFraming() {
        // 0x01 AUTH / AuthRequest
        val auth = AuthRequest.newBuilder()
            .setToken("000123")
            .setDevice("Android Test")
            .setProtoMin(1)
            .setProtoMax(1)
            .setCaps(0)
            .build()
        val authFrame = encodeDecode(RelayFrame.TYPE_AUTH, auth.toByteArray())
        assertEquals(RelayFrame.TYPE_AUTH, authFrame.type)
        val authParsed = AuthRequest.parseFrom(authFrame.body)
        assertEquals("000123", authParsed.token)
        assertEquals("Android Test", authParsed.device)
        assertEquals(1, authParsed.protoMin)
        assertEquals(1, authParsed.protoMax)
        assertEquals(0, authParsed.caps)
        assertEquals("", authParsed.room)
        assertEquals("", authParsed.identity)

        // 0x02 WELCOME / Welcome (heartbeat 5000, max frame 16384, pub+sub grants, no streams/peers)
        val sessionId = 0x0102030405060708L
        val welcome = Welcome.newBuilder()
            .setSessionId(sessionId)
            .setHeartbeatMs(5000)
            .setMaxFrameBytes(16384)
            .setGrants(Grants.newBuilder().setPub(true).setSub(true).build())
            .build()
        val welcomeFrame = encodeDecode(RelayFrame.TYPE_WELCOME, welcome.toByteArray())
        assertEquals(RelayFrame.TYPE_WELCOME, welcomeFrame.type)
        val welcomeParsed = Welcome.parseFrom(welcomeFrame.body)
        assertEquals(sessionId, welcomeParsed.sessionId)
        assertEquals(5000, welcomeParsed.heartbeatMs)
        assertEquals(16384, welcomeParsed.maxFrameBytes)
        assertTrue(welcomeParsed.grants.pub)
        assertTrue(welcomeParsed.grants.sub)
        assertEquals(0, welcomeParsed.streamsCount)
        assertEquals(0, welcomeParsed.peersCount)

        // 0x03 PUBLISH_REQ / PublishRequest
        val publish = PublishRequest.newBuilder()
            .setCodec(Codec.CODEC_OPUS)
            .setSampleRate(48000)
            .setChannels(2)
            .setFrameMs(10)
            .setBitrateBps(160000)
            .setLabel("Android Test")
            .setSourceKind("device")
            .build()
        val pubFrame = encodeDecode(RelayFrame.TYPE_PUBLISH_REQ, publish.toByteArray())
        assertEquals(RelayFrame.TYPE_PUBLISH_REQ, pubFrame.type)
        val pubParsed = PublishRequest.parseFrom(pubFrame.body)
        assertEquals(Codec.CODEC_OPUS, pubParsed.codec)
        assertEquals(DirectProtocol.CODEC_OPUS, pubParsed.codecValue)
        assertEquals(48000, pubParsed.sampleRate)
        assertEquals(2, pubParsed.channels)
        assertEquals(10, pubParsed.frameMs)
        assertEquals(160000, pubParsed.bitrateBps)
        assertEquals("Android Test", pubParsed.label)
        assertEquals("device", pubParsed.sourceKind)

        // 0x04 PUBLISH_RESULT / PublishResult (grant and rejection)
        val grant = PublishResult.newBuilder().setOk(true).setStreamId(7).build()
        val grantFrame = encodeDecode(RelayFrame.TYPE_PUBLISH_RESULT, grant.toByteArray())
        val grantParsed = PublishResult.parseFrom(grantFrame.body)
        assertTrue(grantParsed.ok)
        assertEquals(7, grantParsed.streamId)
        assertEquals("", grantParsed.reason)

        val reject = PublishResult.newBuilder()
            .setOk(false)
            .setStreamId(0)
            .setReason("stream already active")
            .build()
        val rejectFrame = encodeDecode(RelayFrame.TYPE_PUBLISH_RESULT, reject.toByteArray())
        val rejectParsed = PublishResult.parseFrom(rejectFrame.body)
        assertFalse(rejectParsed.ok)
        assertEquals(0, rejectParsed.streamId)
        assertEquals("stream already active", rejectParsed.reason)

        // 0x0A UNPUBLISH / Unpublish
        val unpub = Unpublish.newBuilder().setStreamId(7).build()
        val unpubFrame = encodeDecode(RelayFrame.TYPE_UNPUBLISH, unpub.toByteArray())
        assertEquals(RelayFrame.TYPE_UNPUBLISH, unpubFrame.type)
        assertEquals(7, Unpublish.parseFrom(unpubFrame.body).streamId)

        // 0x07 PING / 0x08 PONG
        val ping = Ping.newBuilder().setNonce(0x1122334455667788L).build()
        val pingFrame = encodeDecode(RelayFrame.TYPE_PING, ping.toByteArray())
        assertEquals(RelayFrame.TYPE_PING, pingFrame.type)
        assertEquals(0x1122334455667788L, Ping.parseFrom(pingFrame.body).nonce)
        val pong = Pong.newBuilder().setNonce(0x1122334455667788L).build()
        val pongFrame = encodeDecode(RelayFrame.TYPE_PONG, pong.toByteArray())
        assertEquals(RelayFrame.TYPE_PONG, pongFrame.type)
        assertEquals(0x1122334455667788L, Pong.parseFrom(pongFrame.body).nonce)

        // 0x09 ERROR / Error: every ADP/1 code value survives the round trip.
        val codes = listOf(
            PbError.Code.BAD_REQUEST_VALUE to "BAD_REQUEST",
            PbError.Code.AUTH_FAILED_VALUE to "AUTH_FAILED",
            PbError.Code.AUTH_TIMEOUT_VALUE to "AUTH_TIMEOUT",
            PbError.Code.LIMIT_EXCEEDED_VALUE to "LIMIT_EXCEEDED",
            PbError.Code.UNSUPPORTED_VALUE to "UNSUPPORTED",
            PbError.Code.PROTOCOL_ERROR_VALUE to "PROTOCOL_ERROR",
            PbError.Code.TIMEOUT_VALUE to "TIMEOUT",
            PbError.Code.INTERNAL_VALUE to "INTERNAL",
        )
        for ((code, name) in codes) {
            val message = if (code == PbError.Code.AUTH_FAILED_VALUE) "pairing code mismatch" else "detail $name"
            val err = PbError.newBuilder().setCodeValue(code).setMessage(message).build()
            val errFrame = encodeDecode(RelayFrame.TYPE_ERROR, err.toByteArray())
            assertEquals(RelayFrame.TYPE_ERROR, errFrame.type)
            val parsed = PbError.parseFrom(errFrame.body)
            assertEquals(code, parsed.codeValue)
            assertEquals(message, parsed.message)
            assertEquals(name, RelayClient.relayErrorName(parsed.codeValue))
        }
        // Fixed error code values from docs/20 §7.
        assertEquals(1, PbError.Code.BAD_REQUEST_VALUE)
        assertEquals(2, PbError.Code.AUTH_FAILED_VALUE)
        assertEquals(3, PbError.Code.AUTH_TIMEOUT_VALUE)
        assertEquals(6, PbError.Code.LIMIT_EXCEEDED_VALUE)
        assertEquals(7, PbError.Code.UNSUPPORTED_VALUE)
        assertEquals(8, PbError.Code.PROTOCOL_ERROR_VALUE)
        assertEquals(9, PbError.Code.TIMEOUT_VALUE)
        assertEquals(10, PbError.Code.INTERNAL_VALUE)
    }

    @Test
    fun mediaFramesRoundTripAndRespectSizeLimits() {
        val opus = ByteArray(120) { ((it * 7 + 3) and 0xFF).toByte() }
        val frame14 = FrameCodec.build(
            seq = 0x11223344,
            ts = 0x55667788,
            flags = FrameCodec.FLAG_RESET or FrameCodec.FLAG_OPUS,
            payload = opus,
        )
        val wire = RelayMedia.buildFrame(0x1234, frame14)
        assertNotNull(wire)
        val dec = RelayFrameDecoder()
        dec.append(wire!!, 0, wire.size)
        val frame = dec.next()!!
        assertEquals(RelayFrame.TYPE_MEDIA, frame.type)
        assertTrue(RelayFrame.getU32LE(wire, 0) <= RelayFrame.MAX_MEDIA_LEN)

        val parsed = RelayMedia.parseBody(frame.body)
        assertNotNull(parsed)
        assertEquals(0x1234, parsed!!.streamId)
        assertEquals(0x11223344, parsed.header.seq)
        assertEquals(0x55667788, parsed.header.ts)
        assertEquals(FrameCodec.FLAG_RESET or FrameCodec.FLAG_OPUS, parsed.header.flags)
        assertEquals(120, parsed.header.payloadLen)
        assertEquals(120, parsed.payloadLen)
        assertArrayEquals(opus, parsed.payload.copyOfRange(parsed.payloadOffset, parsed.payloadOffset + parsed.payloadLen))

        // Maximum valid MEDIA frame: 4 + 1 + 2 + 14 + 1440 = 1461 bytes, len 1457 <= 1500.
        val maxOpus = ByteArray(FrameCodec.MAX_PAYLOAD) { (it * 5).toByte() }
        val maxFrame = FrameCodec.build(65535, Int.MIN_VALUE, FrameCodec.FLAG_OPUS, maxOpus)
        val maxWire = RelayMedia.buildFrame(65535, maxFrame)!!
        assertEquals(1461, maxWire.size)
        assertEquals(1457, RelayFrame.getU32LE(maxWire, 0))
        assertTrue(RelayFrame.getU32LE(maxWire, 0) <= RelayFrame.MAX_MEDIA_LEN)

        // Oversized payload / invalid stream id / PCM frames are refused on build.
        assertNull(RelayMedia.buildFrame(1, FrameCodec.build(0, 0, FrameCodec.FLAG_OPUS, ByteArray(FrameCodec.MAX_PAYLOAD + 1))))
        assertNull(RelayMedia.buildFrame(0, frame14))
        assertNull(RelayMedia.buildFrame(1, FrameCodec.build(0, 0, FrameCodec.FLAG_RESET, ByteArray(120))))

        // Malformed bodies are rejected on parse: PCM (no Opus flag), unknown fields, truncated.
        val goodBody = RelayMedia.buildBody(9, frame14)!!
        assertNull(RelayMedia.parseBody(goodBody.clone().also { it[2 + 3] = 0 }))
        assertNull(RelayMedia.parseBody(goodBody.copyOfRange(0, goodBody.size - 1)))
        assertNull(RelayMedia.parseBody(ByteArray(0)))
    }

    @Test
    fun decoderSplitsBackToBackFramesFromOneChunk() {
        val auth = RelayFrame.encode(RelayFrame.TYPE_AUTH, byteArrayOf(1, 2, 3))
        val ping = RelayFrame.encode(RelayFrame.TYPE_PING, byteArrayOf(4, 5))
        val chunk = auth + ping
        val dec = RelayFrameDecoder()
        dec.append(chunk, 0, chunk.size)
        val first = dec.next()!!
        val second = dec.next()!!
        assertNull(dec.next())
        assertEquals(RelayFrame.TYPE_AUTH, first.type)
        assertArrayEquals(byteArrayOf(1, 2, 3), first.body)
        assertEquals(RelayFrame.TYPE_PING, second.type)
        assertArrayEquals(byteArrayOf(4, 5), second.body)
    }
}
