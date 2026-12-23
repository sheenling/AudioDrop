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

import android.content.Context
import android.util.Log
import com.google.protobuf.InvalidProtocolBufferException
import io.github.mkckr0.audio_share_app.relay.pb.AuthRequest
import io.github.mkckr0.audio_share_app.relay.pb.Codec
import io.github.mkckr0.audio_share_app.relay.pb.Error as PbError
import io.github.mkckr0.audio_share_app.relay.pb.Ping
import io.github.mkckr0.audio_share_app.relay.pb.Pong
import io.github.mkckr0.audio_share_app.relay.pb.PublishRequest
import io.github.mkckr0.audio_share_app.relay.pb.PublishResult
import io.github.mkckr0.audio_share_app.relay.pb.StreamEvent
import io.github.mkckr0.audio_share_app.relay.pb.StreamInfo
import io.github.mkckr0.audio_share_app.relay.pb.Subscribe
import io.github.mkckr0.audio_share_app.relay.pb.Unpublish
import io.github.mkckr0.audio_share_app.relay.pb.Welcome
import org.conscrypt.Conscrypt
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Random
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * TLS/TCP implementation of the AudioDrop Relay v1 (ARP/1) client side.
 *
 * Independent of the LAN [NetClient]; nothing here is used when the cloud feature is off.
 *
 * - TLS: Conscrypt provider, trust anchors = ONLY the CA certificate from the imported invite,
 *   wrapped in [RelayTrustManager] (chain validation + explicit SAN check against the connect
 *   host) and `endpointIdentificationAlgorithm = "HTTPS"`. TLS 1.3 preferred, TLS 1.2 minimum,
 *   AEAD cipher suites only, NO ALPN. No "ignore certificate" path exists.
 * - Framing: `u32le len | u8 type | body`, control bodies are protobuf-lite messages, MEDIA
 *   bodies are raw binary (`u16le stream_id | 14-byte v2 header | Opus payload`).
 * - Writer: one dedicated writer thread drains a priority control queue and a bounded media
 *   queue (20 frames ≈ 200 ms; overflow drops the oldest media frame and counts it), so socket
 *   writes are single-writer by construction.
 * - Heartbeat: replies PONG to server PINGs, sends PING roughly every heartbeat interval to
 *   measure RTT, and treats 20 s without any received traffic as a dead connection.
 * - Reconnect: exponential backoff 0.5/1/2/4/8 s ±20 % jitter, capped at 8 s; after every
 *   reconnect AUTH → (PUBLISH_REQ) → SUBSCRIBE is replayed. Server ERROR frames with a fatal
 *   code (BAD_REQUEST / AUTH_FAILED / REPLACED / FORBIDDEN / UNSUPPORTED) stop the retry loop.
 */
class RelayClient(
    private val context: Context,
    private val config: Config,
    private val listener: Listener,
) {
    private val tag = "RelayClient"

    data class Config(
        val host: String,
        val port: Int,
        val caDer: ByteArray,
        val token: String,
        val device: String = "Android",
    )

    enum class State { IDLE, CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING, FAILED }

    interface Listener {
        fun onState(state: State, error: String?) {}
        fun onWelcome(
            grantsPub: Boolean,
            grantsSub: Boolean,
            streams: List<RelayStreamInfo>,
            peerCount: Int,
            serverCertSha256: String?,
        ) {}
        fun onStreamsChanged(streams: List<RelayStreamInfo>) {}
        fun onPublishResult(ok: Boolean, streamId: Int, reason: String) {}
        fun onMedia(streamId: Int, header: FrameHeader, payload: ByteArray, offset: Int, length: Int) {}
        fun onServerError(code: Int, codeName: String, message: String) {}
        fun onRtt(rttMs: Int) {}
    }

    private val lifecycleLock = Any()
    private val ctrlLock = Any()
    private val waitLock = Object()

    @Volatile
    private var running = false
    private var supervisor: Thread? = null

    @Volatile
    private var current: Session? = null

    @Volatile
    private var sslContext: SSLContext? = null

    @Volatile
    private var skipBackoff = false

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    private var lastError: String? = null

    private val random = Random()
    private var sessionSeq = 0L
    private var pingNonce = 0L

    // Guarded by ctrlLock.
    private val desiredSubs = sortedSetOf<Int>()
    private var publishWanted: PublishConfig? = null

    /**
     * The config that was actually sent with the in-flight PUBLISH_REQ (guarded by ctrlLock).
     * A PUBLISH_RESULT is only accepted when [publishWanted] still equals this; otherwise it is
     * stale (user switched source / turned publishing off meanwhile) and reconciled.
     */
    private var publishSent: PublishConfig? = null

    // Statistics (AtomicLong: updated from reader, writer and publisher threads).
    private val txFrames = AtomicLong()
    private val txMedia = AtomicLong()
    private val rxFrames = AtomicLong()
    private val rxMedia = AtomicLong()
    private val mediaDropped = AtomicLong()
    private val txBytes = AtomicLong()
    private val rxBytes = AtomicLong()
    @Volatile
    private var rttMs = -1

    val stats: PeerLinkStats
        get() = PeerLinkStats(
            rttMs = rttMs,
            txFrames = txFrames.get(),
            txMedia = txMedia.get(),
            rxFrames = rxFrames.get(),
            rxMedia = rxMedia.get(),
            mediaDropped = mediaDropped.get(),
            txBytes = txBytes.get(),
            rxBytes = rxBytes.get(),
            queuedMs = current?.queuedMs() ?: 0,
        )

    /** Stream id currently assigned by the server for our own publish (0 = not publishing). */
    val publishedStreamId: Int get() = current?.publishedStreamId ?: 0

    // ------------------------------------------------------------------ public control API

    /** Starts the connect/reconnect supervisor. Idempotent. */
    fun start() {
        synchronized(lifecycleLock) {
            if (running) return
            running = true
            lastError = null
            txFrames.set(0); txMedia.set(0); rxFrames.set(0); rxMedia.set(0)
            mediaDropped.set(0); txBytes.set(0); rxBytes.set(0); rttMs = -1
            synchronized(waitLock) { skipBackoff = false }
            emitState(State.CONNECTING, null)
            supervisor = Thread({ runLoop() }, "relay-client").also { it.start() }
        }
    }

    /** Stops the supervisor, closes the socket and waits briefly for the reader/writer threads. */
    fun stop() {
        val t: Thread?
        val toClose: Session?
        synchronized(lifecycleLock) {
            val wasActive = running || supervisor != null
            running = false
            // Detach only the session that belongs to this run: a new start() that raced in
            // keeps its own current session and is not closed or reset by this stop().
            toClose = current
            current = null
            toClose?.close("stopped")
            synchronized(waitLock) { waitLock.notifyAll() }
            t = supervisor
            supervisor = null
            if (!wasActive) {
                if (state != State.IDLE) emitState(State.IDLE, null)
                return
            }
        }
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(1500) }
        }
        // The supervisor may have installed its session after it was detached above.
        toClose?.close("stopped")
        if (!running && state != State.IDLE) {
            emitState(State.IDLE, null)
        }
    }

    /** Replaces the desired subscription set; sends the SUBSCRIBE diff when connected. */
    fun setSubscriptions(ids: Set<Int>) {
        synchronized(ctrlLock) {
            desiredSubs.clear()
            desiredSubs.addAll(ids)
            val s = current ?: return
            if (!s.welcomed) return
            sendSubscribeLocked(s)
        }
    }

    /**
     * Sets or clears (null) the publish request. When connected the PUBLISH_REQ / UNPUBLISH frame
     * is sent immediately; on reconnect the request is replayed after WELCOME.
     */
    fun requestPublish(config: PublishConfig?) {
        synchronized(ctrlLock) {
            publishWanted = config
            val s = current ?: return
            if (!s.welcomed) return
            reconcilePublishLocked(s)
        }
    }

    /**
     * Publisher path: wraps a complete 14-byte-header v2 Opus frame into a MEDIA frame for
     * [streamId] and queues it. Never blocks.
     *
     * @return [RelaySendResult.QUEUED] when the frame was queued, [RelaySendResult.DROPPED] when it
     *   was queued by dropping the oldest queued media frame (or when the frame is not a valid
     *   Opus v2 frame), and [RelaySendResult.CLOSED] when the frame was not queued at all because
     *   there is no live connection or [streamId] is not the assigned publisher stream.
     */
    fun sendMedia(streamId: Int, frame14: ByteArray): RelaySendResult {
        // Check + build + enqueue must be atomic with respect to releasePublishedLocked():
        // UNPUBLISH is queued under ctrlLock and the writer drains control before media, so a
        // MEDIA frame enqueued after UNPUBLISH would reach the server for a stream id the
        // connection no longer owns (fatal PROTOCOL_ERROR, closes the session). DirectClient
        // holds the same lock around its sendMedia for the same reason.
        synchronized(ctrlLock) {
            val s = current ?: return RelaySendResult.CLOSED
            if (s.closed || !s.welcomed) return RelaySendResult.CLOSED
            if (s.publishedStreamId != streamId) return RelaySendResult.CLOSED
            val frame = RelayMedia.buildFrame(streamId, frame14) ?: return RelaySendResult.DROPPED
            val result = s.enqueueMedia(frame)
            if (result == RelaySendResult.DROPPED) mediaDropped.incrementAndGet()
            return result
        }
    }

    /**
     * Network changed: abandon the current socket (if any) and retry immediately instead of
     * waiting out the backoff timer.
     */
    fun reconnectNow() {
        if (!running) return
        synchronized(waitLock) {
            skipBackoff = true
            waitLock.notifyAll()
        }
        current?.close("network changed")
    }

    // ------------------------------------------------------------------ supervisor / session

    private class SessionEnd(val fatal: Boolean, val established: Boolean, val message: String?)

    private class Session(val id: Long) {
        @Volatile var socket: SSLSocket? = null
        @Volatile var raw: Socket? = null
        @Volatile var input: InputStream? = null
        @Volatile var output: OutputStream? = null
        @Volatile var closed = false
        @Volatile var closeReason: String? = null
        @Volatile var writer: Thread? = null
        @Volatile var welcomed = false
        @Volatile var publishedStreamId = 0
        @Volatile var certFp: String? = null
        @Volatile var lastRecvNs = System.nanoTime()
        @Volatile var lastPingSentNs = 0L
        @Volatile var pingIntervalNs = DEFAULT_PING_INTERVAL_MS * 1_000_000L
        @Volatile var pendingPingNonce = 0L
        @Volatile var pendingPingNs = 0L
        @Volatile var serverErrorCode = 0
        @Volatile var serverErrorMessage: String? = null
        @Volatile var ioError: String? = null

        // Guarded by the client's ctrlLock.
        var canPub = false
        var canSub = false
        var publishPending = false
        val serverSubs = sortedSetOf<Int>()
        val streams = LinkedHashMap<Int, RelayStreamInfo>()

        // Bounded priority write queue (control first, 20-frame media queue).
        private val queue = SessionWriteQueue(isClosed = { closed }, onOverflow = { close(it) })

        fun enqueueControl(frame: ByteArray) = queue.enqueueControl(frame)

        fun enqueueMedia(frame: ByteArray): RelaySendResult = queue.enqueueMedia(frame)

        fun takeNext(): Any? = queue.takeNext()

        fun queuedMs(): Int = queue.queuedMs()

        fun clearQueues() = queue.clearAll()

        fun close(reason: String) {
            if (closed) return
            closed = true
            closeReason = reason
            runCatching { socket?.close() }
            runCatching { raw?.close() }
            queue.wake()
        }
    }

    private fun runLoop() {
        var attempt = 0
        try {
            while (running) {
                val s = Session(++sessionSeq)
                val end = try {
                    runSession(s)
                } catch (t: Throwable) {
                    SessionEnd(false, s.welcomed, describeNetError("relay", t))
                }
                // Never leave a session half-open once runSession returned.
                s.close("session ended")
                val dropped = current === s
                if (dropped) current = null
                if (!running) break
                lastError = end.message
                if (end.fatal) {
                    emitState(State.FAILED, lastError)
                    synchronized(lifecycleLock) { running = false }
                    break
                }
                if (end.established) attempt = 0
                emitState(State.RECONNECTING, lastError)
                val delay = RelayBackoff.delayMs(attempt, random)
                attempt = (attempt + 1).coerceAtMost(8)
                if (!waitBackoff(delay)) break
            }
        } finally {
            // Defensive: whatever happened, do not leak the socket/thread.
            current?.let { s ->
                s.close("client loop ended")
                val w = s.writer
                if (w != null && w !== Thread.currentThread()) runCatching { w.join(300) }
            }
            current = null
        }
    }

    /** Waits [delayMs] for the next attempt; returns false when the client was stopped. */
    private fun waitBackoff(delayMs: Long): Boolean {
        val deadline = System.nanoTime() + delayMs * 1_000_000L
        synchronized(waitLock) {
            while (running) {
                if (skipBackoff) {
                    skipBackoff = false
                    return true
                }
                val remainMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainMs <= 0) return true
                try {
                    waitLock.wait(remainMs)
                } catch (_: InterruptedException) {
                    return running
                }
            }
            return false
        }
    }

    private fun runSession(s: Session): SessionEnd {
        // 1. TCP connect + TLS handshake (CA-only trust + SAN verification + HTTPS endpoint id).
        try {
            openTls(s)
        } catch (t: Throwable) {
            s.close("TLS failed")
            return SessionEnd(false, false, describeNetError("TLS connect", t))
        }
        if (!running) {
            // stop() raced the connect/TLS handshake: never authenticate on a stopped client.
            s.close("stopped")
            return SessionEnd(false, false, null)
        }

        synchronized(ctrlLock) {
            current = s
            s.canPub = false
            s.canSub = false
            s.publishPending = false
            s.publishedStreamId = 0
            publishSent = null
            s.serverSubs.clear()
            s.streams.clear()
        }
        if (!running) {
            // stop() raced the connect/TLS handshake: never authenticate on a stopped client.
            s.close("stopped")
            return SessionEnd(false, false, null)
        }

        // 2. AUTH is always the first frame of a connection.
        val auth = AuthRequest.newBuilder()
            .setToken(config.token)
            .setDevice(config.device)
            .setProtoMin(1)
            .setProtoMax(1)
            .setCaps(0)
            .build()
        s.enqueueControl(RelayFrame.encode(RelayFrame.TYPE_AUTH, auth.toByteArray()))
        s.lastRecvNs = System.nanoTime()
        emitState(State.AUTHENTICATING, null)
        startWriter(s)

        val decoder = RelayFrameDecoder()
        val buf = ByteArray(8192)
        try {
            s.socket?.soTimeout = READ_POLL_MS
            val input = s.input
            if (input == null) {
                s.ioError = "no input stream"
            } else {
                loop@ while (running && !s.closed) {
                    val n: Int = try {
                        input.read(buf)
                    } catch (_: SocketTimeoutException) {
                        0
                    } catch (t: Throwable) {
                        if (!s.closed) s.ioError = describeNetError("receive", t)
                        break@loop
                    }
                    val now = System.nanoTime()
                    if (n < 0) {
                        if (s.serverErrorCode == 0 && s.closeReason == null) {
                            s.ioError = "connection closed by server"
                        }
                        break@loop
                    }
                    if (n > 0) {
                        s.lastRecvNs = now
                        rxBytes.addAndGet(n.toLong())
                        decoder.append(buf, 0, n)
                        while (true) {
                            val frame = try {
                                decoder.next()
                            } catch (e: RelayProtocolException) {
                                s.ioError = e.message ?: "protocol error"
                                break@loop
                            } ?: break
                            rxFrames.incrementAndGet()
                            val abort = handleFrame(s, frame)
                            if (abort != null) {
                                s.ioError = abort
                                break@loop
                            }
                            if (s.closed) break@loop
                        }
                        if (s.serverErrorCode != 0) break@loop
                    } else {
                        // Read poll timed out: heartbeat / liveness timers.
                        if (s.welcomed) {
                            if (now - s.lastRecvNs >= LIVENESS_TIMEOUT_NS) {
                                s.ioError = "heartbeat timeout: no traffic for 20 s"
                                break@loop
                            }
                            if (now - s.lastPingSentNs >= s.pingIntervalNs) {
                                val nonce = ++pingNonce
                                s.lastPingSentNs = now
                                s.pendingPingNonce = nonce
                                s.pendingPingNs = now
                                s.enqueueControl(
                                    RelayFrame.encode(
                                        RelayFrame.TYPE_PING,
                                        Ping.newBuilder().setNonce(nonce).build().toByteArray(),
                                    )
                                )
                            }
                        } else if (now - s.lastRecvNs >= AUTH_DEADLINE_NS) {
                            s.ioError = "authentication timed out"
                            break@loop
                        }
                    }
                }
            }
        } finally {
            s.close(if (running) "session ended" else "stopped")
            val w = s.writer
            if (w != null && w !== Thread.currentThread()) runCatching { w.join(500) }
        }

        val established = s.welcomed
        val code = s.serverErrorCode
        var fatal = false
        val message: String?
        if (code != 0) {
            val name = relayErrorName(code)
            val detail = s.serverErrorMessage.orEmpty()
            message = if (detail.isEmpty()) "server error $name" else "server error $name: $detail"
            // Unknown future error codes and INTERNAL are fatal; only the explicit retryable set
            // (AUTH_TIMEOUT, LIMIT_EXCEEDED, TIMEOUT) goes back through the backoff loop.
            fatal = isFatalErrorCode(code)
            runCatching { listener.onServerError(code, name, detail) }
        } else {
            message = s.ioError ?: s.closeReason?.takeIf { it != "session ended" } ?: if (running) "connection closed" else null
        }

        synchronized(ctrlLock) {
            if (current === s) current = null
            s.streams.clear()
            s.serverSubs.clear()
            s.publishPending = false
            s.publishedStreamId = 0
            publishSent = null
        }
        // Keep desiredSubs across the reconnect: the next WELCOME prunes ids that vanished and
        // SUBSCRIBE is replayed for the rest. The upper layer clears its displayed stream list
        // when it sees the RECONNECTING/FAILED state.
        s.clearQueues()
        Log.i(tag, "session ${s.id} ended: ${message ?: "stopped"} (fatal=$fatal)")
        return SessionEnd(fatal, established, message)
    }

    private fun openTls(s: Session) {
        val host = RelayHost.normalize(config.host) ?: throw IllegalArgumentException("invalid host")
        val ctx = sslContext ?: RelayTls.createContext(config.caDer, host).also { sslContext = it }
        val raw = Socket()
        s.raw = raw
        runCatching { raw.tcpNoDelay = true }
        // Small buffers (best effort) keep kernel queuing low on the public path.
        runCatching { raw.sendBufferSize = SOCKET_BUFFER_BYTES }
        runCatching { raw.receiveBufferSize = SOCKET_BUFFER_BYTES }
        raw.connect(InetSocketAddress(host, config.port), CONNECT_TIMEOUT_MS)

        val ssl = ctx.socketFactory.createSocket(raw, host, config.port, true) as SSLSocket
        s.socket = ssl
        ssl.useClientMode = true
        val protocols = RelayTls.pickProtocols(ssl)
        if (protocols.isEmpty()) throw java.io.IOException("no TLS 1.2/1.3 support in provider")
        ssl.enabledProtocols = protocols
        val suites = RelayTls.pickCipherSuites(ssl)
        if (suites.isNotEmpty()) ssl.enabledCipherSuites = suites
        val params = ssl.sslParameters
        // Conscrypt enforces hostname/IP verification against the peer certificate as well.
        params.endpointIdentificationAlgorithm = "HTTPS"
        ssl.sslParameters = params
        ssl.soTimeout = HANDSHAKE_TIMEOUT_MS
        ssl.startHandshake()
        ssl.soTimeout = READ_POLL_MS

        s.input = ssl.inputStream
        s.output = ssl.outputStream
        s.certFp = runCatching {
            val leaf = ssl.session.peerCertificates.firstOrNull() as? X509Certificate
            leaf?.let { RelayFingerprint.sha256Hex(it.encoded) }
        }.getOrNull()
    }

    private fun startWriter(s: Session) {
        val t = Thread({
            try {
                while (true) {
                    val next = s.takeNext() ?: break
                    if (next === SessionWriteQueue.CLOSE_SENTINEL) break
                    val frame = next as ByteArray
                    val out = s.output ?: break
                    out.write(frame)
                    out.flush()
                    txFrames.incrementAndGet()
                    txBytes.addAndGet(frame.size.toLong())
                    if ((frame[RelayFrame.PREFIX_SIZE].toInt() and 0xFF) == RelayFrame.TYPE_MEDIA) {
                        txMedia.incrementAndGet()
                    }
                }
            } catch (t: Throwable) {
                if (!s.closed) s.ioError = describeNetError("send", t)
                s.close("writer failed")
            }
        }, "relay-writer").apply { start() }
        s.writer = t
    }

    /** Handles one complete frame. @return an abort message on a protocol violation, else null. */
    private fun handleFrame(s: Session, frame: RelayWireFrame): String? {
        try {
            when (frame.type) {
                RelayFrame.TYPE_WELCOME -> {
                    val w = Welcome.parseFrom(frame.body)
                    synchronized(ctrlLock) { onWelcomeLocked(s, w) }
                }
                RelayFrame.TYPE_STREAM_EVENT -> {
                    val ev = StreamEvent.parseFrom(frame.body)
                    var changed = false
                    synchronized(ctrlLock) { changed = onStreamEventLocked(s, ev) }
                    if (changed) {
                        val list = synchronized(ctrlLock) { s.streams.values.toList() }
                        runCatching { listener.onStreamsChanged(list) }
                    }
                }
                RelayFrame.TYPE_PUBLISH_RESULT -> {
                    val result = PublishResult.parseFrom(frame.body)
                    onPublishResult(s, result)
                }
                RelayFrame.TYPE_PING -> {
                    val ping = Ping.parseFrom(frame.body)
                    s.enqueueControl(
                        RelayFrame.encode(
                            RelayFrame.TYPE_PONG,
                            Pong.newBuilder().setNonce(ping.nonce).build().toByteArray(),
                        )
                    )
                }
                RelayFrame.TYPE_PONG -> {
                    val pong = Pong.parseFrom(frame.body)
                    synchronized(ctrlLock) {
                        if (s.pendingPingNonce != 0L && pong.nonce == s.pendingPingNonce) {
                            val rtt = ((System.nanoTime() - s.pendingPingNs) / 1_000_000L).toInt().coerceAtLeast(0)
                            s.pendingPingNonce = 0L
                            rttMs = rtt
                            runCatching { listener.onRtt(rtt) }
                        }
                    }
                }
                RelayFrame.TYPE_ERROR -> {
                    val err = PbError.parseFrom(frame.body)
                    s.serverErrorCode = err.codeValue
                    s.serverErrorMessage = err.message
                }
                RelayFrame.TYPE_MEDIA -> {
                    // docs/19 §8 (client receive validation): inbound MEDIA must respect the
                    // 1500-byte MEDIA limit and the §5 header/Opus payload rules; a violation is
                    // a protocol error that closes the connection (same as DirectClient).
                    if (frame.body.size + 1 > RelayFrame.MAX_MEDIA_LEN) {
                        return "oversized MEDIA frame from relay"
                    }
                    val media = RelayMedia.parseBody(frame.body)
                        ?: return "malformed MEDIA frame from relay"
                    rxMedia.incrementAndGet()
                    listener.onMedia(media.streamId, media.header, media.payload, media.payloadOffset, media.payloadLen)
                }
                else -> {
                    // Unknown control frame types are ignored for forward compatibility.
                }
            }
        } catch (e: InvalidProtocolBufferException) {
            return "malformed control frame (type 0x%02x)".format(frame.type)
        }
        return null
    }

    // ---- all *Locked methods run under ctrlLock (synchronized is reentrant).

    private fun onWelcomeLocked(s: Session, w: Welcome) {
        if (s.welcomed) return
        s.welcomed = true
        s.canPub = w.grants.pub
        s.canSub = w.grants.sub
        val heartbeatMs = w.heartbeatMs.takeIf { it in 1000..30000 } ?: DEFAULT_PING_INTERVAL_MS
        s.pingIntervalNs = heartbeatMs * 1_000_000L
        s.streams.clear()
        for (info in w.streamsList) {
            val model = info.toModel()
            if (model.streamId in 1..0xFFFF) s.streams[model.streamId] = model
        }
        // Room state is authoritative: forget subscriptions whose stream vanished while away.
        desiredSubs.retainAll(s.streams.keys)
        s.serverSubs.clear()
        val streams = s.streams.values.toList()
        val peers = w.peersCount
        emitState(State.CONNECTED, null)
        runCatching { listener.onWelcome(s.canPub, s.canSub, streams, peers, s.certFp) }
        // Protocol order: optional PUBLISH_REQ first; SUBSCRIBE goes out after PUBLISH_RESULT
        // when publishing was requested, otherwise right now.
        reconcilePublishLocked(s)
        if (!s.publishPending) sendSubscribeLocked(s)
    }

    private fun onStreamEventLocked(s: Session, ev: StreamEvent): Boolean {
        val id = when {
            ev.streamId != 0 -> ev.streamId
            ev.hasStream() -> ev.stream.streamId
            else -> 0
        }
        if (id !in 1..0xFFFF) return false
        return when (ev.kind) {
            StreamEvent.Kind.JOINED -> {
                val info = if (ev.hasStream()) ev.stream else null
                var model = info?.toModel()?.copy(streamId = id)
                if (model == null) {
                    model = RelayStreamInfo(id, ev.identity, "", "", 2, 10, 0)
                } else if (model.identity.isEmpty() && ev.identity.isNotEmpty()) {
                    model = model.copy(identity = ev.identity)
                }
                s.streams[id] = model
                true
            }
            StreamEvent.Kind.LEFT, StreamEvent.Kind.GONE -> {
                val removed = s.streams.remove(id) != null
                desiredSubs.remove(id)
                s.serverSubs.remove(id)
                removed
            }
            else -> false
        }
    }

    private fun onPublishResult(s: Session, result: PublishResult) {
        var notifyOk = false
        var notifyErr = false
        var grantedId = 0
        var errReason = ""
        synchronized(ctrlLock) {
            if (!s.publishPending) return
            s.publishPending = false
            val sent = publishSent
            publishSent = null
            val want = publishWanted
            val ok = result.ok && result.streamId in 1..0xFFFF
            when (RelayPublishPolicy.onResult(ok, sent, want)) {
                RelayPublishAction.ACCEPT_SUCCESS -> {
                    s.publishedStreamId = result.streamId
                    grantedId = result.streamId
                    notifyOk = true
                }
                RelayPublishAction.REPORT_FAILURE -> {
                    errReason = result.reason.ifEmpty {
                        if (result.ok) "server returned an invalid stream id" else "publish rejected by server"
                    }
                    notifyErr = true
                }
                RelayPublishAction.STALE_RELEASE_AND_RETRY -> {
                    // Result belongs to an older config: release the granted stream at once, then
                    // request the config that is wanted now (if any) and never report it as success.
                    releasePublishedLocked(s, result.streamId)
                    reconcilePublishLocked(s)
                }
                RelayPublishAction.STALE_RETRY -> {
                    // Stale failure for an older config: retry the current wish.
                    reconcilePublishLocked(s)
                }
                RelayPublishAction.STALE_DROP -> {
                    // Cancelled while in flight and failed: nothing to report.
                }
            }
            // The deferred SUBSCRIBE (held back while PUBLISH_REQ was in flight) goes out now
            // unless another PUBLISH_REQ is already pending again.
            sendSubscribeLocked(s)
        }
        if (notifyOk) runCatching { listener.onPublishResult(true, grantedId, "") }
        if (notifyErr) runCatching { listener.onPublishResult(false, 0, errReason) }
    }

    /** Sends UNPUBLISH for [streamId] and clears the published state. Caller holds ctrlLock. */
    private fun releasePublishedLocked(s: Session, streamId: Int) {
        if (streamId !in 1..0xFFFF) return
        if (s.publishedStreamId == streamId) s.publishedStreamId = 0
        s.enqueueControl(
            RelayFrame.encode(
                RelayFrame.TYPE_UNPUBLISH,
                Unpublish.newBuilder().setStreamId(streamId).build().toByteArray(),
            )
        )
    }

    private fun reconcilePublishLocked(s: Session) {
        val want = publishWanted
        if (want == null) {
            if (s.publishedStreamId != 0) {
                releasePublishedLocked(s, s.publishedStreamId)
            }
            return
        }
        if (s.publishedStreamId != 0 || s.publishPending) return
        if (!s.canPub) {
            runCatching { listener.onPublishResult(false, 0, "publishing is not permitted by this token") }
            return
        }
        s.publishPending = true
        publishSent = want
        val req = PublishRequest.newBuilder()
            .setCodec(Codec.CODEC_OPUS)
            .setSampleRate(48000)
            .setChannels(if (want.channels == 1) 1 else 2)
            .setFrameMs(if (want.frameMs == 20) 20 else 10)
            .setBitrateBps(want.bitrateBps)
            .setLabel(want.label)
            .setSourceKind(want.sourceKind)
            .build()
        s.enqueueControl(RelayFrame.encode(RelayFrame.TYPE_PUBLISH_REQ, req.toByteArray()))
    }

    private fun sendSubscribeLocked(s: Session) {
        if (!s.welcomed || s.closed) return
        if (s.publishPending) return // keep PUBLISH_REQ → PUBLISH_RESULT → SUBSCRIBE order
        val target = desiredSubs.toSortedSet()
        val add = target.filter { it !in s.serverSubs }
        val remove = s.serverSubs.filter { it !in target }
        if (add.isEmpty() && remove.isEmpty()) return
        val sub = Subscribe.newBuilder().addAllAdd(add).addAllRemove(remove).build()
        s.serverSubs.clear()
        s.serverSubs.addAll(target)
        s.enqueueControl(RelayFrame.encode(RelayFrame.TYPE_SUBSCRIBE, sub.toByteArray()))
    }

    private fun emitState(state: State, error: String?) {
        this.state = state
        runCatching { listener.onState(state, error) }
    }

    private fun StreamInfo.toModel(): RelayStreamInfo = RelayStreamInfo(
        streamId = streamId,
        identity = identity,
        label = label,
        sourceKind = sourceKind,
        channels = if (channels == 1) 1 else 2,
        frameMs = if (frameMs == 20) 20 else 10,
        bitrateBps = bitrateBps,
    )

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val READ_POLL_MS = 250
        private const val SOCKET_BUFFER_BYTES = 16 * 1024
        private const val DEFAULT_PING_INTERVAL_MS = 5_000
        private const val LIVENESS_TIMEOUT_NS = 20_000_000_000L
        private const val AUTH_DEADLINE_NS = 15_000_000_000L

        /**
         * Error codes that are retried with backoff: the server-side auth window, a transient
         * limit and a server heartbeat timeout. Every other non-zero code — including INTERNAL,
         * PROTOCOL_ERROR and unknown future codes — is fatal and stops the reconnect loop.
         */
        private val RETRYABLE_ERROR_CODES = setOf(
            PbError.Code.AUTH_TIMEOUT_VALUE,
            PbError.Code.LIMIT_EXCEEDED_VALUE,
            PbError.Code.TIMEOUT_VALUE,
        )

        /** True when a server ERROR [code] must stop retrying (unknown codes count as fatal). */
        fun isFatalErrorCode(code: Int): Boolean = code != 0 && code !in RETRYABLE_ERROR_CODES

        fun relayErrorName(code: Int): String = when (code) {
            PbError.Code.BAD_REQUEST_VALUE -> "BAD_REQUEST"
            PbError.Code.AUTH_FAILED_VALUE -> "AUTH_FAILED"
            PbError.Code.AUTH_TIMEOUT_VALUE -> "AUTH_TIMEOUT"
            PbError.Code.REPLACED_VALUE -> "REPLACED"
            PbError.Code.FORBIDDEN_VALUE -> "FORBIDDEN"
            PbError.Code.LIMIT_EXCEEDED_VALUE -> "LIMIT_EXCEEDED"
            PbError.Code.UNSUPPORTED_VALUE -> "UNSUPPORTED"
            PbError.Code.PROTOCOL_ERROR_VALUE -> "PROTOCOL_ERROR"
            PbError.Code.TIMEOUT_VALUE -> "TIMEOUT"
            PbError.Code.INTERNAL_VALUE -> "INTERNAL"
            else -> "ERROR($code)"
        }
    }
}

/**
 * TLS setup for the relay client: Conscrypt provider (TLS 1.3 + 1.2 on API 24+), a KeyStore holding
 * ONLY the imported CA certificate, wrapped by [RelayTrustManager]. No ALPN is configured.
 */
object RelayTls {
    /** Builds a client context trusting only [caDer] and verifying the leaf SAN against [host]. */
    fun createContext(caDer: ByteArray, host: String): SSLContext {
        val ca = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(caDer)) as? X509Certificate
            ?: throw IllegalArgumentException("CA certificate is not an X.509 certificate")
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        keyStore.setCertificateEntry("relay-ca", ca)
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(keyStore)
        val base = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: throw IllegalStateException("No X509TrustManager available")
        val provider = Conscrypt.newProvider()
        val ctx = SSLContext.getInstance("TLS", provider)
        ctx.init(null, arrayOf(RelayTrustManager(base, host)), null)
        return ctx
    }

    /** TLS 1.3 preferred, TLS 1.2 minimum, intersected with what the provider offers. */
    fun pickProtocols(ssl: SSLSocket): Array<String> {
        val supported = ssl.supportedProtocols.toSet()
        val out = ArrayList<String>(2)
        for (p in arrayOf("TLSv1.3", "TLSv1.2")) {
            if (p in supported) out.add(p)
        }
        return out.toTypedArray()
    }

    /** AEAD-only suites: GCM / ChaCha20-Poly1305 / CCM (TLS 1.3 suites are always AEAD). */
    fun pickCipherSuites(ssl: SSLSocket): Array<String> {
        return ssl.supportedCipherSuites.filter { c ->
            c.contains("_GCM_") || c.contains("_CHACHA20_") || c.contains("_CCM_")
        }.toTypedArray()
    }
}
