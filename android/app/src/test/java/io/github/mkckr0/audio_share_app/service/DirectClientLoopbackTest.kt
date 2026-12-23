package io.github.mkckr0.audio_share_app.service

import io.github.mkckr0.audio_share_app.relay.pb.AuthRequest
import io.github.mkckr0.audio_share_app.relay.pb.Error as PbError
import io.github.mkckr0.audio_share_app.relay.pb.Grants
import io.github.mkckr0.audio_share_app.relay.pb.Welcome
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * Real-socket loopback tests for [DirectClient] over 127.0.0.1 (ADP/1, docs/20-direct-lan.md).
 *
 * DirectClient only uses `android.util.Log` from the framework, which returns defaults in local
 * JVM unit tests (`testOptions.unitTests.isReturnDefaultValues = true`); the wire framing and
 * protobuf-lite messages run for real over loopback TCP. The 10 s auth timeout and the 20 s
 * liveness timeout are intentionally not exercised here.
 */
class DirectClientLoopbackTest {

    // ------------------------------------------------------------------ recorder

    private data class PublishResultEvent(val ok: Boolean, val streamId: Int, val reason: String)

    private class MediaEvent(
        val streamId: Int,
        val header: FrameHeader,
        val payload: ByteArray,
        val offset: Int,
        val length: Int,
    ) {
        fun payloadBytes(): ByteArray = payload.copyOfRange(offset, offset + length)
    }

    private class Recorder(private val name: String) : DirectClient.Listener {
        private val lock = Object()
        val states = ArrayList<Pair<DirectClient.State, String?>>()
        val readies = ArrayList<Pair<String, Long>>()
        val streamLists = ArrayList<List<RelayStreamInfo>>()
        val publishResults = ArrayList<PublishResultEvent>()
        val mediaEvents = ArrayList<MediaEvent>()
        val rtts = ArrayList<Int>()

        val state: DirectClient.State get() = synchronized(lock) { states.lastOrNull()?.first ?: DirectClient.State.IDLE }
        val lastError: String? get() = synchronized(lock) { states.lastOrNull()?.second }
        val streams: List<RelayStreamInfo> get() = synchronized(lock) { streamLists.lastOrNull() ?: emptyList() }
        val lastReady: Pair<String, Long>? get() = synchronized(lock) { readies.lastOrNull() }
        val lastPublishResult: PublishResultEvent? get() = synchronized(lock) { publishResults.lastOrNull() }
        val readyCount: Int get() = synchronized(lock) { readies.size }
        val publishCount: Int get() = synchronized(lock) { publishResults.size }
        val mediaCount: Int get() = synchronized(lock) { mediaEvents.size }

        fun stateCount(s: DirectClient.State): Int = synchronized(lock) { states.count { it.first == s } }
        fun stateSummary(): String = synchronized(lock) { states.joinToString(",") { it.first.name + (it.second?.let { e -> "($e)" } ?: "") } }

        override fun onState(state: DirectClient.State, error: String?) {
            synchronized(lock) {
                states.add(state to error)
                lock.notifyAll()
            }
        }

        override fun onReady(peerDevice: String, sessionId: Long) {
            synchronized(lock) {
                readies.add(peerDevice to sessionId)
                lock.notifyAll()
            }
        }

        override fun onStreamsChanged(streams: List<RelayStreamInfo>) {
            synchronized(lock) {
                streamLists.add(streams)
                lock.notifyAll()
            }
        }

        override fun onPublishResult(ok: Boolean, streamId: Int, reason: String) {
            synchronized(lock) {
                publishResults.add(PublishResultEvent(ok, streamId, reason))
                lock.notifyAll()
            }
        }

        override fun onMedia(streamId: Int, header: FrameHeader, payload: ByteArray, offset: Int, length: Int) {
            synchronized(lock) {
                mediaEvents.add(MediaEvent(streamId, header, payload, offset, length))
                lock.notifyAll()
            }
        }

        override fun onRtt(rttMs: Int) {
            synchronized(lock) {
                rtts.add(rttMs)
                lock.notifyAll()
            }
        }

        fun await(timeoutMs: Long = 5_000, cond: () -> Boolean): Boolean {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            synchronized(lock) {
                while (!cond()) {
                    val remain = deadline - System.nanoTime()
                    if (remain <= 0) return false
                    lock.wait(remain / 1_000_000L, (remain % 1_000_000L).toInt())
                }
                return true
            }
        }

        fun assertAwait(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
            val ok = await(timeoutMs, cond)
            assertTrue(
                "$name: timed out waiting for $what (state=$state, lastError=$lastError, states=${stateSummary()})",
                ok,
            )
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun startHostOnFreePort(host: DirectClient, rec: Recorder, code: String): Int {
        repeat(5) {
            val port = freePort()
            val listeningBefore = rec.stateCount(DirectClient.State.LISTENING)
            val failedBefore = rec.stateCount(DirectClient.State.FAILED)
            host.startHost(port, code)
            rec.await(3_000) {
                rec.stateCount(DirectClient.State.LISTENING) > listeningBefore ||
                    rec.stateCount(DirectClient.State.FAILED) > failedBefore
            }
            if (rec.stateCount(DirectClient.State.LISTENING) > listeningBefore) return port
            Thread.sleep(20)
        }
        throw AssertionError("could not bind a free loopback port: ${rec.lastError}")
    }

    private fun opusFrame(seq: Int, ts: Int, payload: ByteArray, first: Boolean = false): ByteArray {
        val flags = FrameCodec.FLAG_OPUS or if (first) FrameCodec.FLAG_RESET else 0
        return FrameCodec.build(seq, ts, flags, payload)
    }

    private fun publishConfig(
        channels: Int = 1,
        bitrateBps: Int = 48_000,
        label: String = "Android Test",
        sourceKind: String = "mic",
    ) = PublishConfig(
        channels = channels,
        bitrateBps = bitrateBps,
        label = label,
        sourceKind = sourceKind,
        frameMs = 10,
    )

    /** A connected host+guest pair on a free 127.0.0.1 port; [close] stops both clients. */
    private inner class PairFixture(
        hostDevice: String = "Host Phone",
        guestDevice: String = "Android Guest One",
        val code: String = "123456",
    ) : Closeable {
        val hostRec = Recorder("host")
        val guestRec = Recorder("guest")
        val host = DirectClient(hostDevice, hostRec)
        val guest = DirectClient(guestDevice, guestRec)
        val port: Int

        init {
            port = startHostOnFreePort(host, hostRec, code)
            guest.connect("127.0.0.1", port, code)
            hostRec.assertAwait("host CONNECTED") {
                hostRec.state == DirectClient.State.CONNECTED && hostRec.readyCount == 1
            }
            guestRec.assertAwait("guest CONNECTED") {
                guestRec.state == DirectClient.State.CONNECTED && guestRec.readyCount == 1
            }
        }

        override fun close() {
            runCatching { guest.stop() }
            runCatching { host.stop() }
        }
    }

    /** Raw wire peer used to inject malformed frames the DirectClient API itself never sends. */
    private inner class RawPeer(port: Int, code: String, device: String) : Closeable {
        val socket = Socket()
        private val input: InputStream
        private val out: OutputStream
        private val decoder = RelayFrameDecoder()
        private val buf = ByteArray(4096)
        val welcome: Welcome

        init {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress("127.0.0.1", port), 3_000)
            socket.soTimeout = 5_000
            input = socket.getInputStream()
            out = socket.getOutputStream()
            val auth = AuthRequest.newBuilder()
                .setToken(code)
                .setDevice(device)
                .setProtoMin(1)
                .setProtoMax(1)
                .setCaps(0)
                .build()
            send(RelayFrame.encode(RelayFrame.TYPE_AUTH, auth.toByteArray()))
            val frame = readFrame() ?: throw AssertionError("raw peer: no WELCOME reply")
            assertEquals(RelayFrame.TYPE_WELCOME, frame.type)
            welcome = Welcome.parseFrom(frame.body)
        }

        fun send(frame: ByteArray) {
            out.write(frame)
            out.flush()
        }

        fun readFrame(timeoutMs: Long = 5_000): RelayWireFrame? {
            decoder.next()?.let { return it }
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) return null
                socket.soTimeout = remain.toInt().coerceAtLeast(1)
                val n = try {
                    input.read(buf)
                } catch (_: SocketTimeoutException) {
                    return null
                } catch (_: IOException) {
                    return null
                }
                if (n < 0) return null
                if (n > 0) {
                    decoder.append(buf, 0, n)
                    decoder.next()?.let { return it }
                }
            }
        }

        /** Waits for the peer to close the connection (EOF / reset). Extra trailing bytes are drained. */
        fun awaitClosed(timeoutMs: Long = 5_000): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) return false
                socket.soTimeout = remain.toInt().coerceAtLeast(1)
                val n = try {
                    input.read(buf)
                } catch (_: SocketTimeoutException) {
                    return false
                } catch (_: IOException) {
                    return true
                }
                if (n < 0) return true
            }
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    // ------------------------------------------------------------------ (a) wrong pairing code

    @Test
    fun wrongCodeIsRejectedWithAuthFailedAndHostReturnsToListening() {
        val code = "123456"
        val hostRec = Recorder("host")
        val guestRec = Recorder("guest")
        val host = DirectClient("Host Phone", hostRec)
        val guest = DirectClient("Android Guest One", guestRec)
        try {
            val port = startHostOnFreePort(host, hostRec, code)
            guest.connect("127.0.0.1", port, "654321")
            guestRec.assertAwait("guest FAILED") { guestRec.state == DirectClient.State.FAILED }
            val guestError = guestRec.lastError.orEmpty()
            assertTrue("guest error should name AUTH_FAILED: $guestError", guestError.contains("AUTH_FAILED"))
            assertTrue("guest error should carry the reason: $guestError", guestError.contains("pairing code mismatch"))
            assertEquals(DirectClient.State.FAILED, guest.state)

            hostRec.assertAwait("host back to LISTENING after rejecting the guest") {
                hostRec.state == DirectClient.State.LISTENING && hostRec.stateCount(DirectClient.State.LISTENING) >= 2
            }
            assertTrue(
                "host error should surface the pairing mismatch: ${hostRec.lastError}",
                hostRec.lastError.orEmpty().contains("pairing code mismatch"),
            )
            // Host saw exactly one auth attempt and never became CONNECTED.
            assertEquals(1, hostRec.stateCount(DirectClient.State.AUTHENTICATING))
            assertEquals(0, hostRec.stateCount(DirectClient.State.CONNECTED))
            assertEquals(0, hostRec.readyCount)
            // The listener stays usable after a rejected guest.
            assertEquals(DirectClient.State.LISTENING, host.state)

            guest.stop()
            hostRec.assertAwait("guest stop emits IDLE") { guestRec.state == DirectClient.State.IDLE }
            assertEquals(DirectClient.State.IDLE, guest.state)
        } finally {
            runCatching { guest.stop() }
            runCatching { host.stop() }
        }
        hostRec.assertAwait("host stop emits IDLE") { hostRec.state == DirectClient.State.IDLE }
        assertEquals(DirectClient.State.IDLE, host.state)
    }

    // ------------------------------------------------------------------ (b) right code + busy reject

    @Test
    fun rightCodeConnectsAndSecondGuestGetsLimitExceededWithoutDisturbingSession() {
        val code = "042424"
        val hostRec = Recorder("host")
        val guest1Rec = Recorder("guest1")
        val guest2Rec = Recorder("guest2")
        val host = DirectClient("Host Phone", hostRec)
        val guest1 = DirectClient("Android Guest One", guest1Rec)
        val guest2 = DirectClient("Android Guest Two", guest2Rec)
        try {
            val port = startHostOnFreePort(host, hostRec, code)
            guest1.connect("127.0.0.1", port, code)

            hostRec.assertAwait("host CONNECTED + onReady") {
                hostRec.state == DirectClient.State.CONNECTED && hostRec.readyCount == 1
            }
            guest1Rec.assertAwait("guest1 CONNECTED + onReady") {
                guest1Rec.state == DirectClient.State.CONNECTED && guest1Rec.readyCount == 1
            }
            val hostReady = hostRec.lastReady!!
            val guestReady = guest1Rec.lastReady!!
            assertEquals("Android Guest One", hostReady.first) // from AuthRequest.device
            assertEquals("host", guestReady.first)
            assertTrue("session id must be non-zero", hostReady.second != 0L)
            assertEquals(hostReady.second, guestReady.second)

            // Second guest while the first session is active: refused, session untouched.
            val hostStatesBefore = hostRec.stateCount(DirectClient.State.AUTHENTICATING)
            guest2.connect("127.0.0.1", port, code)
            guest2Rec.assertAwait("guest2 FAILED (busy)") { guest2Rec.state == DirectClient.State.FAILED }
            val busyError = guest2Rec.lastError.orEmpty()
            assertTrue("expected LIMIT_EXCEEDED: $busyError", busyError.contains("LIMIT_EXCEEDED"))
            assertTrue("expected busy message: $busyError", busyError.contains("host already has a guest"))
            // The extra connection never reached AUTHENTICATING on the host, and both sides of
            // the active session are still CONNECTED.
            assertEquals(hostStatesBefore, hostRec.stateCount(DirectClient.State.AUTHENTICATING))
            assertEquals(DirectClient.State.CONNECTED, hostRec.state)
            assertEquals(DirectClient.State.CONNECTED, guest1Rec.state)

            // The active session still works: guest1 publishes, host receives the stream.
            guest1.requestPublish(publishConfig(label = "Android Guest One"))
            hostRec.assertAwait("host stream from guest1 after busy reject") { hostRec.streams.size == 1 }
            guest1Rec.assertAwait("guest1 publish granted") { guest1Rec.lastPublishResult?.ok == true }
            assertEquals(1, guest1Rec.lastPublishResult!!.streamId)

            guest2.stop()
            guest2Rec.assertAwait("guest2 IDLE") { guest2Rec.state == DirectClient.State.IDLE }
        } finally {
            runCatching { guest2.stop() }
            runCatching { guest1.stop() }
            runCatching { host.stop() }
        }
    }

    // ------------------------------------------------------------------ (c) guest publish / MEDIA / UNPUBLISH / re-publish

    @Test
    fun guestPublishMediaUnpublishAndRepublishGetsNewStreamId() {
        PairFixture().use { f ->
            val guest = f.guest
            val hostRec = f.hostRec
            val guestRec = f.guestRec

            // Publish (2 channels, 160 kbps, mic).
            guest.requestPublish(publishConfig(channels = 2, bitrateBps = 160_000, label = "Android Guest", sourceKind = "mic"))
            guestRec.assertAwait("guest publish granted") { guestRec.lastPublishResult?.ok == true }
            val grant1 = guestRec.lastPublishResult!!
            assertEquals("receiver-local stream ids start at 1", 1, grant1.streamId)
            assertEquals("", grant1.reason)
            assertEquals(1, guest.publishedStreamId)

            hostRec.assertAwait("host registers the stream") { hostRec.streams.size == 1 }
            val info1 = hostRec.streams[0]
            assertEquals(1, info1.streamId)
            assertEquals("Android Guest One", info1.identity)
            assertEquals("Android Guest", info1.label)
            assertEquals("mic", info1.sourceKind)
            assertEquals(2, info1.channels)
            assertEquals(10, info1.frameMs)
            assertEquals(160_000, info1.bitrateBps)

            // Valid Opus v2 frames flow guest -> host unchanged.
            val payload1 = ByteArray(60) { (it * 3 + 1).toByte() }
            val frame1 = opusFrame(seq = 10, ts = 0, payload = payload1, first = true)
            assertEquals(RelaySendResult.QUEUED, guest.sendMedia(1, frame1))
            hostRec.assertAwait("host receives first MEDIA frame") { hostRec.mediaCount == 1 }
            val media1 = hostRec.mediaEvents[0]
            assertEquals(1, media1.streamId)
            assertEquals(10, media1.header.seq)
            assertEquals(0, media1.header.ts)
            assertEquals(FrameCodec.FLAG_RESET or FrameCodec.FLAG_OPUS, media1.header.flags)
            assertEquals(60, media1.header.payloadLen)
            assertEquals(60, media1.length)
            assertArrayEquals(payload1, media1.payloadBytes())

            val payload2 = ByteArray(75) { (it * 5 + 2).toByte() }
            val frame2 = opusFrame(seq = 11, ts = 480, payload = payload2)
            assertEquals(RelaySendResult.QUEUED, guest.sendMedia(1, frame2))
            hostRec.assertAwait("host receives second MEDIA frame") { hostRec.mediaCount == 2 }
            val media2 = hostRec.mediaEvents[1]
            assertEquals(11, media2.header.seq)
            assertEquals(480, media2.header.ts)
            assertEquals(FrameCodec.FLAG_OPUS, media2.header.flags)
            assertArrayEquals(payload2, media2.payloadBytes())

            // A stream id that was not granted is refused client-side (no frame is sent).
            assertEquals(RelaySendResult.CLOSED, guest.sendMedia(2, frame1))
            assertEquals(RelaySendResult.CLOSED, guest.sendMedia(0, frame1))

            // UNPUBLISH: host removes the stream immediately; the client stream id is cleared.
            guest.requestPublish(null)
            hostRec.assertAwait("host removes the unpublished stream") { hostRec.streamLists.size >= 2 && hostRec.streams.isEmpty() }
            guestRec.assertAwait("client publishedStreamId cleared after UNPUBLISH") { guest.publishedStreamId == 0 }
            assertEquals(2, hostRec.mediaCount)
            assertEquals(RelaySendResult.CLOSED, guest.sendMedia(1, frame1))

            // Re-publish (now mono / 48 kbps): receiver assigns the next local id (2).
            guest.requestPublish(publishConfig(channels = 1, bitrateBps = 48_000, label = "Android Guest", sourceKind = "mic"))
            guestRec.assertAwait("second publish granted") { guestRec.publishCount == 2 && guestRec.lastPublishResult?.ok == true }
            val grant2 = guestRec.lastPublishResult!!
            assertEquals("re-publish gets a new receiver-local id", 2, grant2.streamId)
            hostRec.assertAwait("host registers stream #2") { hostRec.streams.size == 1 && hostRec.streams[0].streamId == 2 }
            val info2 = hostRec.streams[0]
            assertEquals(1, info2.channels)
            assertEquals(48_000, info2.bitrateBps)
            assertEquals("Android Guest", info2.label)

            // MEDIA must use the new granted id; the old id is refused.
            assertEquals(RelaySendResult.CLOSED, guest.sendMedia(1, frame1))
            assertEquals(RelaySendResult.QUEUED, guest.sendMedia(2, frame2))
            hostRec.assertAwait("host receives MEDIA on stream #2") { hostRec.mediaCount == 3 }
            val media3 = hostRec.mediaEvents[2]
            assertEquals(2, media3.streamId)
            assertEquals(11, media3.header.seq)
            assertArrayEquals(payload2, media3.payloadBytes())
        }
    }

    // ------------------------------------------------------------------ (d) bidirectional publish

    @Test
    fun hostAndGuestPublishConcurrentlyAndReceiveEachOther() {
        PairFixture(hostDevice = "Host Phone", guestDevice = "Android Guest One").use { f ->
            val host = f.host
            val guest = f.guest
            val hostRec = f.hostRec
            val guestRec = f.guestRec

            host.requestPublish(publishConfig(channels = 1, bitrateBps = 48_000, label = "Host Phone", sourceKind = "mic"))
            guest.requestPublish(publishConfig(channels = 2, bitrateBps = 160_000, label = "Guest Phone", sourceKind = "device"))

            hostRec.assertAwait("host publish granted by guest") { hostRec.lastPublishResult?.ok == true }
            guestRec.assertAwait("guest publish granted by host") { guestRec.lastPublishResult?.ok == true }
            val hostGrant = hostRec.lastPublishResult!!
            val guestGrant = guestRec.lastPublishResult!!
            // Each receiver has its own counter starting at 1.
            assertEquals(1, hostGrant.streamId)
            assertEquals(1, guestGrant.streamId)

            hostRec.assertAwait("host sees guest stream") {
                hostRec.streams.any { it.streamId == guestGrant.streamId && it.label == "Guest Phone" }
            }
            guestRec.assertAwait("guest sees host stream") {
                guestRec.streams.any { it.streamId == hostGrant.streamId && it.label == "Host Phone" }
            }
            val guestAtHost = hostRec.streams.first { it.streamId == guestGrant.streamId }
            assertEquals("Android Guest One", guestAtHost.identity)
            assertEquals(2, guestAtHost.channels)
            assertEquals("device", guestAtHost.sourceKind)
            assertEquals(160_000, guestAtHost.bitrateBps)
            val hostAtGuest = guestRec.streams.first { it.streamId == hostGrant.streamId }
            assertEquals("host", hostAtGuest.identity)
            assertEquals(1, hostAtGuest.channels)
            assertEquals("mic", hostAtGuest.sourceKind)
            assertEquals(48_000, hostAtGuest.bitrateBps)

            val hostPayload = ByteArray(40) { (0xA0 + it).toByte() }
            val guestPayload = ByteArray(55) { (0x30 + it).toByte() }
            assertEquals(RelaySendResult.QUEUED, host.sendMedia(hostGrant.streamId, opusFrame(1, 0, hostPayload, first = true)))
            assertEquals(RelaySendResult.QUEUED, guest.sendMedia(guestGrant.streamId, opusFrame(7, 960, guestPayload, first = true)))

            guestRec.assertAwait("guest receives host MEDIA") {
                guestRec.mediaEvents.any { it.streamId == hostGrant.streamId && it.length == hostPayload.size }
            }
            hostRec.assertAwait("host receives guest MEDIA") {
                hostRec.mediaEvents.any { it.streamId == guestGrant.streamId && it.length == guestPayload.size }
            }
            val atGuest = guestRec.mediaEvents.first { it.streamId == hostGrant.streamId }
            assertEquals(1, atGuest.header.seq)
            assertEquals(0, atGuest.header.ts)
            assertArrayEquals(hostPayload, atGuest.payloadBytes())
            val atHost = hostRec.mediaEvents.first { it.streamId == guestGrant.streamId }
            assertEquals(7, atHost.header.seq)
            assertEquals(960, atHost.header.ts)
            assertArrayEquals(guestPayload, atHost.payloadBytes())

            // Cross ids are invalid for each publisher: host only owns hostGrant.streamId and the
            // guest only owns guestGrant.streamId.
            if (hostGrant.streamId != guestGrant.streamId) {
                assertEquals(RelaySendResult.CLOSED, host.sendMedia(guestGrant.streamId, opusFrame(2, 480, hostPayload)))
            }
        }
    }

    // ------------------------------------------------------------------ (e) guest stop -> host LISTENING -> new guest

    @Test
    fun guestStopReturnsHostToListeningAndANewGuestCanConnect() {
        val code = "998877"
        val hostRec = Recorder("host")
        val guest1Rec = Recorder("guest1")
        val guest2Rec = Recorder("guest2")
        val host = DirectClient("Host Phone", hostRec)
        val guest1 = DirectClient("Android Guest One", guest1Rec)
        val guest2 = DirectClient("Android Guest Two", guest2Rec)
        try {
            val port = startHostOnFreePort(host, hostRec, code)
            guest1.connect("127.0.0.1", port, code)
            hostRec.assertAwait("host CONNECTED (guest1)") {
                hostRec.state == DirectClient.State.CONNECTED && hostRec.readyCount == 1
            }
            guest1Rec.assertAwait("guest1 CONNECTED") { guest1Rec.state == DirectClient.State.CONNECTED }
            val session1 = guest1Rec.lastReady!!.second

            // Guest disconnects: guest goes IDLE, host returns to LISTENING without error.
            guest1.stop()
            guest1Rec.assertAwait("guest1 IDLE") { guest1Rec.state == DirectClient.State.IDLE }
            assertEquals(DirectClient.State.IDLE, guest1.state)
            hostRec.assertAwait("host back to LISTENING after guest1 left") {
                hostRec.state == DirectClient.State.LISTENING && hostRec.stateCount(DirectClient.State.LISTENING) >= 2
            }
            assertNull("clean guest disconnect must not report an error", hostRec.lastError)
            assertEquals(DirectClient.State.LISTENING, host.state)

            // A new guest connects with the same code; host keeps listening across guests.
            guest2.connect("127.0.0.1", port, code)
            guest2Rec.assertAwait("guest2 CONNECTED") { guest2Rec.state == DirectClient.State.CONNECTED && guest2Rec.readyCount == 1 }
            hostRec.assertAwait("host CONNECTED (guest2)") {
                hostRec.state == DirectClient.State.CONNECTED && hostRec.readyCount == 2
            }
            val ready2 = guest2Rec.lastReady!!
            assertEquals("host", ready2.first)
            assertTrue("session id must be non-zero", ready2.second != 0L)
            assertEquals(session1, hostRec.readies[0].second)
            assertEquals(ready2.second, hostRec.readies[1].second)
            assertEquals("Android Guest Two", hostRec.readies[1].first)
            assertEquals(2, hostRec.stateCount(DirectClient.State.AUTHENTICATING))
            assertEquals(2, hostRec.stateCount(DirectClient.State.CONNECTED))

            // The host still publishes to the new guest after a guest change.
            host.requestPublish(publishConfig(label = "Host Phone"))
            guest2Rec.assertAwait("guest2 sees host stream") { guest2Rec.streams.any { it.label == "Host Phone" } }
            hostRec.assertAwait("host publish granted by guest2") {
                hostRec.publishCount == 1 && hostRec.lastPublishResult?.ok == true
            }

            guest2.stop()
            guest2Rec.assertAwait("guest2 IDLE") { guest2Rec.state == DirectClient.State.IDLE }
            hostRec.assertAwait("host back to LISTENING after guest2 left") {
                hostRec.state == DirectClient.State.LISTENING && hostRec.stateCount(DirectClient.State.LISTENING) >= 3
            }
        } finally {
            runCatching { guest2.stop() }
            runCatching { guest1.stop() }
            runCatching { host.stop() }
        }
        hostRec.assertAwait("host stop emits IDLE") { hostRec.state == DirectClient.State.IDLE }
        assertEquals(DirectClient.State.IDLE, host.state)
        // stop() is idempotent.
        host.stop()
        assertEquals(DirectClient.State.IDLE, host.state)
    }

    // ------------------------------------------------------------------ reuse across stop / restart

    @Test
    fun clientsAreReusableAcrossStopAndRestart() {
        val code = "112233"
        val hostRec = Recorder("host")
        val guestRec = Recorder("guest")
        val host = DirectClient("Host Phone", hostRec)
        val guest = DirectClient("Android Guest One", guestRec)
        try {
            val port1 = startHostOnFreePort(host, hostRec, code)
            guest.connect("127.0.0.1", port1, code)
            hostRec.assertAwait("host CONNECTED (first run)") {
                hostRec.state == DirectClient.State.CONNECTED && hostRec.readyCount == 1
            }
            guestRec.assertAwait("guest CONNECTED (first run)") {
                guestRec.state == DirectClient.State.CONNECTED && guestRec.readyCount == 1
            }

            // Guest stops; the same DirectClient object reconnects (run token bumped, state reset).
            guest.stop()
            guestRec.assertAwait("guest IDLE after stop") { guestRec.state == DirectClient.State.IDLE }
            hostRec.assertAwait("host LISTENING after guest stop") {
                hostRec.state == DirectClient.State.LISTENING && hostRec.stateCount(DirectClient.State.LISTENING) >= 2
            }
            guest.connect("127.0.0.1", port1, code)
            guestRec.assertAwait("guest CONNECTED (second run)") {
                guestRec.state == DirectClient.State.CONNECTED && guestRec.readyCount == 2
            }
            hostRec.assertAwait("host CONNECTED (second run)") {
                hostRec.state == DirectClient.State.CONNECTED && hostRec.readyCount == 2
            }
            assertEquals(guestRec.lastReady!!.second, hostRec.lastReady!!.second)
            assertTrue(guestRec.lastReady!!.second != 0L)

            // Host stops while connected: guest fails, both objects can start over cleanly.
            host.stop()
            hostRec.assertAwait("host IDLE after stop") { hostRec.state == DirectClient.State.IDLE }
            guestRec.assertAwait("guest FAILED after host stop") { guestRec.state == DirectClient.State.FAILED }
            assertTrue(
                "guest should report the host going away: ${guestRec.lastError}",
                guestRec.lastError.orEmpty().contains("connection closed"),
            )
            guest.stop()
            guestRec.assertAwait("guest IDLE") { guestRec.state == DirectClient.State.IDLE }

            val port2 = startHostOnFreePort(host, hostRec, "445566")
            assertEquals(DirectClient.State.LISTENING, hostRec.state)
            guest.connect("127.0.0.1", port2, "445566")
            guestRec.assertAwait("guest CONNECTED to restarted host") {
                guestRec.state == DirectClient.State.CONNECTED && guestRec.readyCount == 3
            }
            hostRec.assertAwait("host CONNECTED after re-start") {
                hostRec.state == DirectClient.State.CONNECTED && hostRec.readyCount == 3
            }
            assertEquals(guestRec.lastReady!!.second, hostRec.lastReady!!.second)
        } finally {
            runCatching { guest.stop() }
            runCatching { host.stop() }
        }
    }

    // ------------------------------------------------------------------ (f) malformed MEDIA / unknown stream id

    @Test
    fun hostClosesSessionWithProtocolErrorOnUnknownStreamIdOrMalformedMedia() {
        val code = "135790"
        val hostRec = Recorder("host")
        val host = DirectClient("Host Phone", hostRec)
        try {
            val port = startHostOnFreePort(host, hostRec, code)
            var listeningCount = hostRec.stateCount(DirectClient.State.LISTENING)
            val validFrame = opusFrame(1, 0, ByteArray(32) { it.toByte() }, first = true)

            // 1. Unknown stream id (validly framed MEDIA for a stream that was never granted).
            RawPeer(port, code, "Raw Guest 1").use { peer ->
                val w = peer.welcome
                assertTrue("WELCOME session_id must be non-zero", w.sessionId != 0L)
                assertEquals(DirectProtocol.HEARTBEAT_MS, w.heartbeatMs)
                assertEquals(DirectProtocol.MAX_FRAME_BYTES, w.maxFrameBytes)
                assertTrue(w.grants.pub)
                assertTrue(w.grants.sub)
                assertEquals(0, w.streamsCount)
                assertEquals(0, w.peersCount)
                hostRec.assertAwait("host CONNECTED (raw guest 1)") {
                    hostRec.state == DirectClient.State.CONNECTED && hostRec.readyCount == 1
                }
                assertEquals("Raw Guest 1", hostRec.lastReady!!.first)

                peer.send(RelayMedia.buildFrame(7, validFrame)!!)
                val errFrame = peer.readFrame()
                assertNotNull("host must answer unknown-stream MEDIA with ERROR", errFrame)
                assertEquals(RelayFrame.TYPE_ERROR, errFrame!!.type)
                val err = PbError.parseFrom(errFrame.body)
                assertEquals(PbError.Code.PROTOCOL_ERROR_VALUE, err.codeValue)
                assertTrue("error message should name the stream", err.message.contains("unknown stream 7"))
                assertTrue("host closes the socket after ERROR", peer.awaitClosed())
                hostRec.assertAwait("host back to LISTENING after unknown stream id") {
                    hostRec.state == DirectClient.State.LISTENING && hostRec.stateCount(DirectClient.State.LISTENING) > listeningCount
                }
                listeningCount = hostRec.stateCount(DirectClient.State.LISTENING)
            }

            // 2. Malformed MEDIA body (too short / bad header).
            RawPeer(port, code, "Raw Guest 2").use { peer ->
                hostRec.assertAwait("host CONNECTED (raw guest 2)") {
                    hostRec.state == DirectClient.State.CONNECTED && hostRec.readyCount == 2
                }
                peer.send(RelayFrame.encode(RelayFrame.TYPE_MEDIA, byteArrayOf(1, 2, 3, 4, 5)))
                val errFrame = peer.readFrame()
                assertNotNull("host must answer malformed MEDIA with ERROR", errFrame)
                assertEquals(RelayFrame.TYPE_ERROR, errFrame!!.type)
                val err = PbError.parseFrom(errFrame.body)
                assertEquals(PbError.Code.PROTOCOL_ERROR_VALUE, err.codeValue)
                assertTrue(peer.awaitClosed())
                hostRec.assertAwait("host back to LISTENING after malformed MEDIA") {
                    hostRec.state == DirectClient.State.LISTENING && hostRec.stateCount(DirectClient.State.LISTENING) > listeningCount
                }
                listeningCount = hostRec.stateCount(DirectClient.State.LISTENING)
            }

            // 3. MEDIA frame longer than the 1500-byte MEDIA limit (body 1500 -> len 1501).
            RawPeer(port, code, "Raw Guest 3").use { peer ->
                hostRec.assertAwait("host CONNECTED (raw guest 3)") {
                    hostRec.state == DirectClient.State.CONNECTED && hostRec.readyCount == 3
                }
                peer.send(RelayFrame.encode(RelayFrame.TYPE_MEDIA, ByteArray(1500)))
                val errFrame = peer.readFrame()
                assertNotNull("host must answer oversized MEDIA with ERROR", errFrame)
                assertEquals(RelayFrame.TYPE_ERROR, errFrame!!.type)
                val err = PbError.parseFrom(errFrame.body)
                assertEquals(PbError.Code.PROTOCOL_ERROR_VALUE, err.codeValue)
                assertTrue(peer.awaitClosed())
                hostRec.assertAwait("host back to LISTENING after oversized MEDIA") {
                    hostRec.state == DirectClient.State.LISTENING && hostRec.stateCount(DirectClient.State.LISTENING) > listeningCount
                }
            }

            // A normal DirectClient guest can still connect after all protocol-error sessions.
            val guestRec = Recorder("guest")
            val guest = DirectClient("Android Guest After Errors", guestRec)
            try {
                guest.connect("127.0.0.1", port, code)
                guestRec.assertAwait("normal guest CONNECTED after raw error sessions") {
                    guestRec.state == DirectClient.State.CONNECTED && guestRec.readyCount == 1
                }
                assertEquals("host", guestRec.lastReady!!.first)
            } finally {
                guest.stop()
                guestRec.assertAwait("guest IDLE") { guestRec.state == DirectClient.State.IDLE }
            }
        } finally {
            runCatching { host.stop() }
        }
        assertEquals(DirectClient.State.IDLE, host.state)
    }

    // ------------------------------------------------------------------ (g) guest side fails on bad MEDIA from the host

    @Test
    fun guestFailsWithProtocolErrorWhenHostSendsMediaForUnknownStream() {
        val code = "024680"
        val server = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serverError = AtomicReference<Throwable?>(null)
        val seenAuth = AtomicReference<AuthRequest?>(null)
        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    sock.soTimeout = 5_000
                    val input = sock.getInputStream()
                    val out = sock.getOutputStream()
                    val dec = RelayFrameDecoder()
                    val buf = ByteArray(4096)
                    fun read(timeoutMs: Long = 5_000): RelayWireFrame? {
                        dec.next()?.let { return it }
                        val deadline = System.currentTimeMillis() + timeoutMs
                        while (System.currentTimeMillis() < deadline) {
                            sock.soTimeout = (deadline - System.currentTimeMillis()).coerceAtLeast(1).toInt()
                            val n = try {
                                input.read(buf)
                            } catch (_: IOException) {
                                return null
                            }
                            if (n < 0) return null
                            if (n > 0) {
                                dec.append(buf, 0, n)
                                dec.next()?.let { return it }
                            }
                        }
                        return null
                    }
                    val authFrame = read() ?: throw AssertionError("fake host: no AUTH frame")
                    assertEquals(RelayFrame.TYPE_AUTH, authFrame.type)
                    val auth = AuthRequest.parseFrom(authFrame.body)
                    seenAuth.set(auth)
                    val welcome = Welcome.newBuilder()
                        .setSessionId(0x0102030405060708L)
                        .setHeartbeatMs(5000)
                        .setMaxFrameBytes(16384)
                        .setGrants(Grants.newBuilder().setPub(true).setSub(true).build())
                        .build()
                    // Pipelined WELCOME + MEDIA for stream 5 (never granted by the guest).
                    val media = RelayMedia.buildFrame(5, opusFrame(1, 0, ByteArray(20) { 7 }, first = true))!!
                    out.write(RelayFrame.encode(RelayFrame.TYPE_WELCOME, welcome.toByteArray()) + media)
                    out.flush()
                    val errFrame = read() ?: throw AssertionError("fake host: guest did not send ERROR")
                    assertEquals(RelayFrame.TYPE_ERROR, errFrame.type)
                    val err = PbError.parseFrom(errFrame.body)
                    assertEquals(PbError.Code.PROTOCOL_ERROR_VALUE, err.codeValue)
                }
            } catch (t: Throwable) {
                serverError.set(t)
            }
        }.apply { start() }

        val rec = Recorder("guest")
        val guest = DirectClient("Android Guest Test", rec)
        try {
            guest.connect("127.0.0.1", port, code)
            rec.assertAwait("guest FAILED on unknown-stream MEDIA from host") { rec.state == DirectClient.State.FAILED }
            serverThread.join(5_000)
            assertFalse("fake host thread still running", serverThread.isAlive)
            assertNull("fake host saw: ${serverError.get()}", serverError.get())

            // The guest's first frame was a valid AUTH for ADP/1.
            val auth = seenAuth.get()
            assertNotNull(auth)
            assertEquals(code, auth!!.token)
            assertEquals("Android Guest Test", auth.device)
            assertEquals(1, auth.protoMin)
            assertEquals(1, auth.protoMax)
            assertEquals(0, auth.caps)
            assertEquals("", auth.room)
            assertEquals("", auth.identity)

            // The guest surfaced the local protocol violation and reported FAILED.
            assertTrue("guest error: ${rec.lastError}", rec.lastError.orEmpty().contains("unknown stream 5"))
            assertEquals(DirectClient.State.FAILED, guest.state)
            // The guest emitted CONNECTED (WELCOME) before the MEDIA violation.
            assertTrue(rec.stateCount(DirectClient.State.CONNECTED) == 1)
        } finally {
            runCatching { guest.stop() }
            runCatching { server.close() }
            runCatching { serverThread.join(2_000) }
        }
        rec.assertAwait("guest stop emits IDLE") { rec.state == DirectClient.State.IDLE }
    }
}
