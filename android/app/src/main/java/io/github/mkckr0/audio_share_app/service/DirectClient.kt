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

import android.util.Log
import com.google.protobuf.InvalidProtocolBufferException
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
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Plain-TCP peer for Direct LAN (ADP/1, docs/20-direct-lan.md). One instance is either a host
 * (listening for a single guest at a time) or a guest (one connection attempt), selected by
 * [startHost] / [connect].
 *
 * Differences from [RelayClient] (cloud ARP/1): no TLS, no reconnect/backoff, the pairing code is
 * the credential, both sides may publish and receive, and the host returns to LISTENING after a
 * guest leaves. Framing, MEDIA bodies, the protobuf messages, publish-result reconciliation
 * ([RelayPublishPolicy]) and the bounded writer queue are the same as the cloud client.
 *
 * Threading model:
 *  - host: one accept-loop thread ("direct-host") that only accepts / rejects-busy connections
 *    and spawns one session thread ("direct-host-session") per accepted guest, so a second
 *    connection is refused with ERROR{LIMIT_EXCEEDED} while a guest is still authenticating or
 *    connected. Guest: one thread ("direct-guest") doing connect + handshake + read loop.
 *  - one writer thread ("direct-writer") per session drains a priority control queue and a
 *    bounded media queue (20 frames ≈ 200 ms, overflow drops the oldest and counts it). A close
 *    sentinel queued behind an ERROR frame lets the writer flush the error before closing.
 *  - [ctrlLock] guards the publish wish / per-session publish and inbound-stream bookkeeping;
 *    [lifecycleLock] guards running/role/threads/current. Listener callbacks are never invoked
 *    while either lock is held.
 *  - [stop] closes sockets, joins threads with bounded timeouts and is safe to call from a
 *    listener callback (it skips joining the current thread). After it returns no further
 *    callbacks are emitted.
 */
class DirectClient(
    private val device: String,
    private val listener: Listener,
) {
    private val tag = "DirectClient"

    enum class State { IDLE, LISTENING, CONNECTING, AUTHENTICATING, CONNECTED, FAILED }

    interface Listener {
        fun onState(state: State, error: String?) {}
        fun onReady(peerDevice: String, sessionId: Long) {}
        fun onStreamsChanged(streams: List<RelayStreamInfo>) {}
        fun onPublishResult(ok: Boolean, streamId: Int, reason: String) {}
        fun onMedia(streamId: Int, header: FrameHeader, payload: ByteArray, offset: Int, length: Int) {}
        fun onRtt(rttMs: Int) {}
    }

    private enum class Role { NONE, HOST, GUEST }

    private val lifecycleLock = Any()
    private val ctrlLock = Any()

    @Volatile
    private var running = false

    @Volatile
    private var role = Role.NONE

    /**
     * Monotonic run token: incremented under [lifecycleLock] by every [startHost] / [connect] /
     * [stop]. Threads of an earlier run compare against it at every install / state-emission
     * point, so a stale thread (e.g. blocked in DNS or connect after stop()) closes its socket
     * and exits silently instead of hijacking a newer run.
     */
    @Volatile
    private var runToken = 0L

    private var hostThread: Thread? = null
    private var guestThread: Thread? = null
    private var sessionThread: Thread? = null
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var current: Session? = null

    @Volatile
    var state: State = State.IDLE
        private set

    private val secureRandom = SecureRandom()
    private var pingNonce = 0L

    // Guarded by ctrlLock.
    private var publishWanted: PublishConfig? = null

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

    /** Stream id granted by the peer for our own publish (0 = not publishing). */
    val publishedStreamId: Int get() = current?.publishedStreamId ?: 0

    // ------------------------------------------------------------------ public control API

    /**
     * Starts hosting on `0.0.0.0:[port]`, accepting one guest at a time for [pairingCode]
     * (6 ASCII digits). Callbacks report LISTENING once the socket is bound, FAILED when not.
     */
    fun startHost(port: Int, pairingCode: String) {
        var failure: String? = null
        synchronized(lifecycleLock) {
            if (running) return
            if (!DirectProtocol.isValidPairingCode(pairingCode)) {
                failure = "invalid pairing code"
            } else if (port !in 1..65535) {
                failure = "invalid port"
            } else {
                running = true
                role = Role.HOST
                val token = ++runToken
                resetStats()
                synchronized(ctrlLock) { publishWanted = null }
                val t = Thread({ runHost(port, pairingCode, token) }, "direct-host")
                hostThread = t
                try {
                    t.start()
                } catch (e: Throwable) {
                    hostThread = null
                    running = false
                    role = Role.NONE
                    failure = describeNetError("start", e)
                }
            }
        }
        if (failure != null) emitState(State.FAILED, failure)
    }

    /**
     * One connection attempt to `host:port` with [pairingCode]. No automatic reconnect: any
     * failure ends in FAILED with an error message.
     */
    fun connect(host: String, port: Int, pairingCode: String) {
        var failure: String? = null
        synchronized(lifecycleLock) {
            if (running) return
            running = true
            role = Role.GUEST
            val token = ++runToken
            resetStats()
            synchronized(ctrlLock) { publishWanted = null }
            val t = Thread({ runGuest(host, port, pairingCode, token) }, "direct-guest")
            guestThread = t
            try {
                t.start()
            } catch (e: Throwable) {
                guestThread = null
                running = false
                role = Role.NONE
                failure = describeNetError("start", e)
            }
        }
        if (failure != null) emitState(State.FAILED, failure)
    }

    /**
     * Stops the listener / connection, closes sockets and joins threads with bounded timeouts.
     * Idempotent; the object is reusable for a new [startHost] / [connect]. Safe to call from a
     * listener callback (the calling thread is not joined). The run token is bumped so a thread
     * still blocked in DNS / connect cannot install itself into a later run.
     */
    fun stop() {
        val threads = ArrayList<Thread>()
        var wasActive = false
        synchronized(lifecycleLock) {
            wasActive = running || hostThread != null || guestThread != null ||
                sessionThread != null || current != null
            running = false
            role = Role.NONE
            runToken++
            val ss = serverSocket
            serverSocket = null
            runCatching { ss?.close() }
            val c = current
            current = null
            if (c != null) {
                c.close("stopped")
                c.writer?.let { threads.add(it) }
            }
            hostThread?.let { threads.add(it) }
            guestThread?.let { threads.add(it) }
            sessionThread?.let { threads.add(it) }
            hostThread = null
            guestThread = null
            sessionThread = null
        }
        val me = Thread.currentThread()
        for (t in threads) {
            if (t !== me && t.isAlive) runCatching { t.join(JOIN_TIMEOUT_MS) }
        }
        synchronized(ctrlLock) { publishWanted = null }
        if (wasActive || state != State.IDLE) {
            emitState(State.IDLE, null)
        } else {
            state = State.IDLE
        }
    }

    /**
     * Sets or clears (null) the publish wish. When connected the PUBLISH_REQ / UNPUBLISH frame is
     * sent immediately; changing the config while a stream is active UNPUBLISHes it first, and a
     * host keeps the wish across a guest leaving so the next guest gets a fresh PUBLISH_REQ.
     */
    fun requestPublish(config: PublishConfig?) {
        synchronized(ctrlLock) {
            publishWanted = config
            val s = current ?: return
            if (s.welcomed && !s.closed) reconcilePublishLocked(s)
        }
    }

    /**
     * Publisher path: wraps a complete 14-byte-header v2 Opus frame into a MEDIA frame for
     * [streamId] and queues it. Never blocks.
     *
     * @return [RelaySendResult.CLOSED] when there is no live connection, [streamId] is not our
     *   granted publisher stream, or the frame is not a valid Opus v2 frame; [RelaySendResult.DROPPED]
     *   when queued after dropping the oldest queued media frame; else [RelaySendResult.QUEUED].
     */
    fun sendMedia(streamId: Int, frame14: ByteArray): RelaySendResult {
        // Check + build + enqueue are atomic with respect to releasePublishedLocked (UNPUBLISH)
        // under ctrlLock: a MEDIA frame for a stream being released can never be queued after the
        // release (lock order ctrlLock -> writeLock, same as every other enqueue site).
        synchronized(ctrlLock) {
            val s = current ?: return RelaySendResult.CLOSED
            if (s.closed || !s.welcomed) return RelaySendResult.CLOSED
            if (s.publishedStreamId != streamId) return RelaySendResult.CLOSED
            val frame = RelayMedia.buildFrame(streamId, frame14) ?: return RelaySendResult.CLOSED
            val result = s.enqueueMedia(frame)
            if (result == RelaySendResult.DROPPED) mediaDropped.incrementAndGet()
            return result
        }
    }

    // ------------------------------------------------------------------ host

    private fun runHost(port: Int, code: String, token: Long) {
        val server: ServerSocket
        try {
            server = bindHostListener(port, token)
        } catch (t: Throwable) {
            Log.w(tag, "listen on port $port failed: ${t.javaClass.simpleName}: ${t.message}")
            failHostStartup(hostBindError(port, t), token)
            return
        }
        val installed = synchronized(lifecycleLock) {
            if (running && role == Role.HOST && runToken == token) {
                serverSocket = server
                true
            } else {
                false
            }
        }
        if (!installed) {
            runCatching { server.close() }
            return
        }
        emitState(State.LISTENING, null, token)
        var listenerError: String? = null
        try {
            while (running && role == Role.HOST && runToken == token) {
                val sock = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (t: Throwable) {
                    if (running && role == Role.HOST && runToken == token) listenerError = describeNetError("listen", t)
                    break
                }
                if (!running || role != Role.HOST || runToken != token) {
                    runCatching { sock.close() }
                    break
                }
                val busy = synchronized(lifecycleLock) { current != null }
                if (busy) {
                    // A guest is still authenticating or connected: refuse without disturbing it.
                    rejectBusy(sock)
                    continue
                }
                val s = Session(Role.HOST, sock)
                val accepted = synchronized(lifecycleLock) {
                    if (running && role == Role.HOST && runToken == token &&
                        current == null && serverSocket === server) {
                        current = s
                        true
                    } else {
                        false
                    }
                }
                if (!accepted) {
                    runCatching { sock.close() }
                    continue
                }
                emitState(State.AUTHENTICATING, null, token)
                val t = Thread({ runHostSession(s, code, token) }, "direct-host-session")
                val started = synchronized(lifecycleLock) {
                    if (current === s && running && role == Role.HOST && runToken == token) {
                        sessionThread = t
                        true
                    } else {
                        false
                    }
                }
                if (!started) {
                    runCatching { sock.close() }
                } else if (runCatching { t.start() }.isFailure) {
                    // Thread.start() failure must not leave `current` set (the host would refuse
                    // every later guest) nor skip the state transition: clean up via endHostSession.
                    Log.w(tag, "session thread start failed")
                    if (s.ioError == null) s.ioError = "session thread failed to start"
                    synchronized(lifecycleLock) { if (sessionThread === t) sessionThread = null }
                    endHostSession(s, token)
                }
            }
        } finally {
            synchronized(lifecycleLock) { if (serverSocket === server) serverSocket = null }
            runCatching { server.close() }
        }
        if (listenerError != null) {
            val stillHost = synchronized(lifecycleLock) {
                if (running && role == Role.HOST && runToken == token) {
                    running = false
                    role = Role.NONE
                    true
                } else {
                    false
                }
            }
            if (stillHost) {
                current?.close("listener failed")
                emitState(State.FAILED, listenerError, token)
            }
        }
        synchronized(lifecycleLock) {
            if (hostThread === Thread.currentThread()) hostThread = null
        }
    }

    /**
     * Binds the host listener, retrying briefly while the port is transiently busy.
     *
     * The default Direct port 42740 lies inside Android's ephemeral port range (32768–60999), so an
     * unrelated outgoing connection can hold it for a moment (observed FIN_WAIT1) and make bind()
     * fail with EADDRINUSE even with reuseAddress = true: Linux only allows SO_REUSEADDR to share
     * a port with sockets that also set SO_REUSEADDR, and ordinary client sockets do not. Waiting
     * for that socket to go away fixes the real-device failure without changing the protocol
     * default; Stop / a new start token aborts the wait immediately.
     */
    private fun bindHostListener(port: Int, token: Long): ServerSocket {
        val deadlineNs = System.nanoTime() + HOST_BIND_RETRY_WINDOW_NS
        while (true) {
            val server = ServerSocket()
            try {
                server.reuseAddress = true
                server.bind(InetSocketAddress("0.0.0.0", port), 8)
                server.soTimeout = ACCEPT_POLL_MS
                return server
            } catch (t: Throwable) {
                runCatching { server.close() }
                val stillWanted = synchronized(lifecycleLock) {
                    running && role == Role.HOST && runToken == token
                }
                if (!stillWanted || t !is BindException || System.nanoTime() >= deadlineNs) {
                    throw t
                }
                Log.i(tag, "listen on port $port busy (${t.message}); retrying")
                Thread.sleep(HOST_BIND_RETRY_STEP_MS)
            }
        }
    }

    private fun hostBindError(port: Int, t: Throwable): String {
        val base = "listen on port $port failed: ${t.message ?: t.javaClass.simpleName}"
        return if (t is BindException && port in 32768..60999) {
            "$base (port in ephemeral range: wait a moment or pick another port)"
        } else {
            base
        }
    }

    private fun failHostStartup(message: String, token: Long) {
        val active = synchronized(lifecycleLock) {
            if (!running || role != Role.HOST || runToken != token) return
            running = false
            role = Role.NONE
            true
        }
        if (active) emitState(State.FAILED, message, token)
        synchronized(lifecycleLock) {
            if (hostThread === Thread.currentThread()) hostThread = null
        }
    }

    /** Refuses an extra connection while a guest is active; never touches the active session. */
    private fun rejectBusy(sock: Socket) {
        runCatching {
            sock.tcpNoDelay = true
            val out = sock.getOutputStream()
            val err = PbError.newBuilder()
                .setCodeValue(PbError.Code.LIMIT_EXCEEDED_VALUE)
                .setMessage(MSG_HOST_BUSY)
                .build()
            out.write(RelayFrame.encode(RelayFrame.TYPE_ERROR, err.toByteArray()))
            out.flush()
        }
        runCatching { sock.close() }
    }

    private fun runHostSession(s: Session, code: String, token: Long) {
        // The whole body sits inside try/finally: even an unexpected failure in startWriter or the
        // decoder must release `current` and report a state instead of wedging the host.
        try {
            try {
                s.socket.tcpNoDelay = true
                s.socket.soTimeout = READ_POLL_MS
                s.input = s.socket.getInputStream()
                s.output = s.socket.getOutputStream()
            } catch (t: Throwable) {
                if (!s.closed && s.ioError == null) s.ioError = describeNetError("accept", t)
            }
            if (s.input != null && s.output != null) {
                startWriter(s)
                val decoder = RelayFrameDecoder()
                val buf = ByteArray(8192)
                if (hostHandshake(s, code, token, decoder, buf)) {
                    runConnected(s, token, decoder, buf)
                }
            }
        } catch (t: Throwable) {
            if (!s.closed && s.ioError == null) s.ioError = describeNetError("session", t)
        } finally {
            endHostSession(s, token)
        }
    }

    /** Host side of the 10 s auth window. Returns true once the guest is connected. */
    private fun hostHandshake(s: Session, code: String, token: Long, decoder: RelayFrameDecoder, buf: ByteArray): Boolean {
        val input = s.input ?: return false
        val deadlineNs = System.nanoTime() + AUTH_WINDOW_NS
        while (running && !s.closed && runToken == token) {
            while (true) {
                val frame = try {
                    decoder.next()
                } catch (_: RelayProtocolException) {
                    failSession(s, PbError.Code.BAD_REQUEST_VALUE, "invalid frame length")
                    return false
                } ?: break
                rxFrames.incrementAndGet()
                // Liveness counts complete frames only, never raw bytes (docs/20 §6).
                s.lastRecvNs = System.nanoTime()
                return handleHostAuth(s, code, token, frame)
            }
            if (System.nanoTime() >= deadlineNs) {
                failSession(s, PbError.Code.AUTH_TIMEOUT_VALUE, "authentication timed out")
                return false
            }
            val n: Int = try {
                input.read(buf)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (t: Throwable) {
                if (!s.closed && running && runToken == token) s.ioError = describeNetError("receive", t)
                return false
            }
            if (n < 0) {
                // Peer closed before sending AUTH: nothing to report, listener keeps running.
                return false
            }
            if (n > 0) {
                rxBytes.addAndGet(n.toLong())
                decoder.append(buf, 0, n)
            }
        }
        return false
    }

    private fun handleHostAuth(s: Session, code: String, token: Long, frame: RelayWireFrame): Boolean {
        if (frame.type != RelayFrame.TYPE_AUTH) {
            failSession(s, PbError.Code.PROTOCOL_ERROR_VALUE, "first frame must be AUTH")
            return false
        }
        val auth = try {
            AuthRequest.parseFrom(frame.body)
        } catch (_: InvalidProtocolBufferException) {
            failSession(s, PbError.Code.BAD_REQUEST_VALUE, "malformed AUTH frame")
            return false
        }
        val decision = DirectProtocol.decideAuth(
            timedOut = false,
            isAuthFrame = true,
            malformed = false,
            protoMin = auth.protoMin,
            protoMax = auth.protoMax,
            busy = false,
            codeMatches = DirectProtocol.constantTimeEquals(auth.token, code),
        )
        when (decision) {
            DirectProtocol.AuthDecision.OK -> {}
            DirectProtocol.AuthDecision.AUTH_TIMEOUT -> {
                failSession(s, PbError.Code.AUTH_TIMEOUT_VALUE, "authentication timed out")
                return false
            }
            DirectProtocol.AuthDecision.PROTOCOL_ERROR -> {
                failSession(s, PbError.Code.PROTOCOL_ERROR_VALUE, "first frame must be AUTH")
                return false
            }
            DirectProtocol.AuthDecision.BAD_REQUEST -> {
                failSession(s, PbError.Code.BAD_REQUEST_VALUE, "invalid protocol version range")
                return false
            }
            DirectProtocol.AuthDecision.UNSUPPORTED -> {
                failSession(s, PbError.Code.UNSUPPORTED_VALUE, "unsupported protocol version")
                return false
            }
            DirectProtocol.AuthDecision.LIMIT_EXCEEDED -> {
                failSession(s, PbError.Code.LIMIT_EXCEEDED_VALUE, MSG_HOST_BUSY)
                return false
            }
            DirectProtocol.AuthDecision.AUTH_FAILED -> {
                failSession(s, PbError.Code.AUTH_FAILED_VALUE, "pairing code mismatch")
                return false
            }
        }

        // Valid AUTH: generate the session id, send WELCOME and become CONNECTED.
        val sessionId = DirectProtocol.nonzeroSessionId(secureRandom)
        val peer = DirectProtocol.truncateUtf8(auth.device.trim().ifEmpty { "guest" }, 64)
        synchronized(ctrlLock) {
            if (current !== s || s.closed) return false
            s.welcomed = true
            s.peerDevice = peer
            s.sessionId = sessionId
            s.publishPending = false
            s.publishSent = null
            s.publishGranted = null
            s.publishedStreamId = 0
            s.streams.clear()
            s.nextStreamId = 1
            s.lastRecvNs = System.nanoTime()
            s.pingIntervalNs = DirectProtocol.HEARTBEAT_MS * 1_000_000L
            val welcome = Welcome.newBuilder()
                .setSessionId(sessionId)
                .setHeartbeatMs(DirectProtocol.HEARTBEAT_MS)
                .setMaxFrameBytes(DirectProtocol.MAX_FRAME_BYTES)
                .setGrants(Grants.newBuilder().setPub(true).setSub(true).build())
                .build()
            s.enqueueControl(RelayFrame.encode(RelayFrame.TYPE_WELCOME, welcome.toByteArray()))
        }
        Log.i(tag, "guest authenticated")
        emitState(State.CONNECTED, null, token)
        runCatching { listener.onReady(peer, sessionId) }
        synchronized(ctrlLock) {
            if (current === s && s.welcomed && !s.closed) reconcilePublishLocked(s)
        }
        return true
    }

    private fun endHostSession(s: Session, token: Long) {
        if (!s.ended.compareAndSet(false, true)) return
        // A queued ERROR frame drains through the writer (which closes the socket afterwards).
        if (!s.closeAfterFlush) s.close("session ended")
        val w = s.writer
        if (w != null && w !== Thread.currentThread()) runCatching { w.join(WRITER_JOIN_MS) }
        s.close("session ended")

        val stillActive = running && role == Role.HOST && runToken == token
        val welcomed = s.welcomed
        val error = s.ioError

        synchronized(ctrlLock) {
            s.streams.clear()
            s.publishPending = false
            s.publishSent = null
            s.publishGranted = null
            s.publishedStreamId = 0
        }
        s.clearQueues()

        if (!stillActive) {
            synchronized(lifecycleLock) {
                if (current === s) current = null
                if (sessionThread === Thread.currentThread()) sessionThread = null
            }
            return
        }
        // Publish callbacks without holding a lock, but keep `current` set until they are done so
        // the accept loop cannot emit the next guest's AUTHENTICATING before this LISTENING.
        if (welcomed) runCatching { listener.onStreamsChanged(emptyList()) }
        Log.i(tag, "guest session ended: ${error ?: "guest disconnected"}")
        emitState(State.LISTENING, error, token)
        synchronized(lifecycleLock) {
            if (current === s) current = null
            if (sessionThread === Thread.currentThread()) sessionThread = null
        }
    }

    // ------------------------------------------------------------------ guest

    private fun runGuest(host: String, port: Int, code: String, token: Long) {
        if (!running || role != Role.GUEST || runToken != token) return
        emitState(State.CONNECTING, null, token)
        if (host.isBlank()) {
            failGuestStartup("invalid host", token)
            return
        }
        if (port !in 1..65535) {
            failGuestStartup("invalid port", token)
            return
        }
        val sock = Socket()
        val s = Session(Role.GUEST, sock)
        try {
            sock.tcpNoDelay = true
            val address = resolveGuestTarget(host.trim(), port)
            if (address == null) {
                runCatching { sock.close() }
                failGuestStartup("cannot resolve host ${host.trim()}", token)
                return
            }
            try {
                sock.connect(address, CONNECT_TIMEOUT_MS)
            } catch (t: Throwable) {
                runCatching { sock.close() }
                if (!running || role != Role.GUEST || runToken != token) return
                failGuestStartup(describeNetError("connect", t), token)
                return
            }
            val installed = synchronized(lifecycleLock) {
                if (running && role == Role.GUEST && runToken == token) {
                    current = s
                    true
                } else {
                    false
                }
            }
            if (!installed) {
                // stop() (or a newer connect()) superseded this run while connect() was blocked:
                // close the socket and exit silently, never touching the newer run's state.
                runCatching { sock.close() }
                return
            }
            try {
                sock.soTimeout = READ_POLL_MS
                s.input = sock.getInputStream()
                s.output = sock.getOutputStream()
                startWriter(s)
                val auth = AuthRequest.newBuilder()
                    .setToken(code)
                    .setDevice(DirectProtocol.truncateUtf8(device.trim().ifEmpty { "Android" }, 64))
                    .setProtoMin(DirectProtocol.PROTOCOL_VERSION)
                    .setProtoMax(DirectProtocol.PROTOCOL_VERSION)
                    .setCaps(0)
                    .build()
                s.enqueueControl(RelayFrame.encode(RelayFrame.TYPE_AUTH, auth.toByteArray()))
                emitState(State.AUTHENTICATING, null, token)
                val decoder = RelayFrameDecoder()
                val buf = ByteArray(8192)
                if (guestHandshake(s, token, decoder, buf)) {
                    runConnected(s, token, decoder, buf)
                }
            } catch (t: Throwable) {
                if (!s.closed && s.ioError == null) s.ioError = describeNetError("session", t)
            }
            endGuestSession(s, token)
        } catch (t: Throwable) {
            Log.w(tag, "guest failed: ${t.javaClass.simpleName}: ${t.message}")
            if (s.ioError == null) s.ioError = describeNetError("connect", t)
            runCatching { sock.close() }
            endGuestSession(s, token)
        }
    }

    /** Host binds 0.0.0.0 (IPv4): prefer an IPv4 answer when a host name resolves to both families. */
    private fun resolveGuestTarget(host: String, port: Int): InetSocketAddress? {
        val addrs = try {
            InetAddress.getAllByName(host)
        } catch (_: Throwable) {
            return null
        }
        val chosen = addrs.firstOrNull { it is Inet4Address } ?: addrs.firstOrNull() ?: return null
        return InetSocketAddress(chosen, port)
    }

    private fun failGuestStartup(message: String, token: Long) {        val active = synchronized(lifecycleLock) {
            if (!running || role != Role.GUEST || runToken != token || current != null) return
            running = false
            role = Role.NONE
            true
        }
        if (!active) return
        emitState(State.FAILED, message, token)
        synchronized(lifecycleLock) {
            if (guestThread === Thread.currentThread()) guestThread = null
        }
    }

    /** Guest side of the 10 s auth window: waits for WELCOME (or ERROR). */
    private fun guestHandshake(s: Session, token: Long, decoder: RelayFrameDecoder, buf: ByteArray): Boolean {
        val input = s.input ?: return false
        val deadlineNs = System.nanoTime() + AUTH_WINDOW_NS
        while (running && !s.closed && runToken == token) {
            while (true) {
                val frame = try {
                    decoder.next()
                } catch (_: RelayProtocolException) {
                    failSession(s, PbError.Code.BAD_REQUEST_VALUE, "invalid frame length")
                    return false
                } ?: break
                rxFrames.incrementAndGet()
                // Liveness counts complete frames only, never raw bytes (docs/20 §6).
                s.lastRecvNs = System.nanoTime()
                return handleWelcome(s, token, frame)
            }
            if (System.nanoTime() >= deadlineNs) {
                failSession(s, PbError.Code.TIMEOUT_VALUE, "authentication timed out")
                return false
            }
            val n: Int = try {
                input.read(buf)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (t: Throwable) {
                if (!s.closed && running && runToken == token && s.ioError == null) s.ioError = describeNetError("receive", t)
                return false
            }
            if (n < 0) {
                if (!s.closed && running && runToken == token && s.ioError == null) s.ioError = "connection closed by host"
                return false
            }
            if (n > 0) {
                rxBytes.addAndGet(n.toLong())
                decoder.append(buf, 0, n)
            }
        }
        return false
    }

    private fun handleWelcome(s: Session, token: Long, frame: RelayWireFrame): Boolean {
        when (frame.type) {
            RelayFrame.TYPE_WELCOME -> {
                val w = try {
                    Welcome.parseFrom(frame.body)
                } catch (_: InvalidProtocolBufferException) {
                    failSession(s, PbError.Code.BAD_REQUEST_VALUE, "malformed WELCOME frame")
                    return false
                }
                if (w.sessionId == 0L) {
                    failSession(s, PbError.Code.PROTOCOL_ERROR_VALUE, "WELCOME has session_id 0")
                    return false
                }
                val heartbeatMs = w.heartbeatMs.takeIf { it in 1000..30_000 }?.toLong()
                    ?: DirectProtocol.HEARTBEAT_MS.toLong()
                synchronized(ctrlLock) {
                    if (current !== s || s.closed) return false
                    s.welcomed = true
                    s.peerDevice = "host"
                    s.sessionId = w.sessionId
                    s.canPub = w.grants.pub
                    s.publishPending = false
                    s.publishSent = null
                    s.publishGranted = null
                    s.publishedStreamId = 0
                    s.streams.clear() // ADP/1: a new connection always starts with no streams
                    s.nextStreamId = 1
                    s.lastRecvNs = System.nanoTime()
                    s.pingIntervalNs = heartbeatMs * 1_000_000L
                }
                Log.i(tag, "connected to host")
                emitState(State.CONNECTED, null, token)
                runCatching { listener.onReady("host", w.sessionId) }
                synchronized(ctrlLock) {
                    if (current === s && s.welcomed && !s.closed) reconcilePublishLocked(s)
                }
                return true
            }
            RelayFrame.TYPE_ERROR -> {
                val err = try {
                    PbError.parseFrom(frame.body)
                } catch (_: InvalidProtocolBufferException) {
                    s.ioError = "malformed ERROR frame"
                    return false
                }
                s.ioError = formatPeerError(err.codeValue, err.message)
                return false
            }
            else -> {
                failSession(
                    s,
                    PbError.Code.PROTOCOL_ERROR_VALUE,
                    "expected WELCOME, got frame type 0x%02x".format(frame.type),
                )
                return false
            }
        }
    }

    private fun endGuestSession(s: Session, token: Long) {
        if (!s.ended.compareAndSet(false, true)) return
        if (!s.closeAfterFlush) s.close("session ended")
        val w = s.writer
        if (w != null && w !== Thread.currentThread()) runCatching { w.join(WRITER_JOIN_MS) }
        s.close("session ended")

        val welcomed = s.welcomed
        val error = s.ioError
        synchronized(ctrlLock) {
            s.streams.clear()
            s.publishPending = false
            s.publishSent = null
            s.publishGranted = null
            s.publishedStreamId = 0
        }
        s.clearQueues()

        val myThread = Thread.currentThread()
        val stillActive: Boolean
        synchronized(lifecycleLock) {
            stillActive = running && role == Role.GUEST && runToken == token
            if (current === s) current = null
            if (stillActive) {
                running = false
                role = Role.NONE
            }
            if (!stillActive && guestThread === myThread) guestThread = null
        }
        if (!stillActive) return
        if (welcomed) runCatching { listener.onStreamsChanged(emptyList()) }
        val message = error ?: "connection closed"
        Log.i(tag, "guest session ended: $message")
        emitState(State.FAILED, message, token)
        // Clear guestThread only after the final state callback, so stop() joining it cannot race
        // ahead of the FAILED emission (final state stays IDLE when stop() wins).
        synchronized(lifecycleLock) {
            if (guestThread === myThread) guestThread = null
        }
    }

    // ------------------------------------------------------------------ connected state

    private fun runConnected(s: Session, token: Long, decoder: RelayFrameDecoder, buf: ByteArray) {
        val input = s.input ?: return
        var needDrain = true
        while (running && !s.closed && runToken == token) {
            if (needDrain) {
                while (true) {
                    val frame = try {
                        decoder.next()
                    } catch (_: RelayProtocolException) {
                        failSession(s, PbError.Code.BAD_REQUEST_VALUE, "invalid frame length")
                        return
                    } ?: break
                    rxFrames.incrementAndGet()
                    // Liveness counts complete frames only, never raw bytes (docs/20 §6).
                    s.lastRecvNs = System.nanoTime()
                    if (!handleFrame(s, frame)) return
                    if (s.closed) return
                }
                needDrain = false
            }
            val now = System.nanoTime()
            if (now - s.lastRecvNs >= LIVENESS_TIMEOUT_NS) {
                failSession(s, PbError.Code.TIMEOUT_VALUE, "heartbeat timeout: no traffic for 20 s")
                return
            }
            if (now - s.lastSentNs >= s.pingIntervalNs) {
                if (s.pendingPingNonce == 0L || now - s.pendingPingNs >= s.pingIntervalNs) {
                    val nonce = ++pingNonce
                    s.pendingPingNonce = nonce
                    s.pendingPingNs = now
                    s.enqueueControl(
                        RelayFrame.encode(
                            RelayFrame.TYPE_PING,
                            Ping.newBuilder().setNonce(nonce).build().toByteArray(),
                        )
                    )
                }
            }
            val n: Int = try {
                input.read(buf)
            } catch (_: SocketTimeoutException) {
                0
            } catch (t: Throwable) {
                if (!s.closed && running && runToken == token && s.ioError == null) s.ioError = describeNetError("receive", t)
                break
            }
            if (n < 0) {
                // Host: clean guest disconnect (no error). Guest: the host went away -> failure.
                if (!s.closed && running && runToken == token && s.ioError == null && s.role == Role.GUEST) {
                    s.ioError = "connection closed by host"
                }
                break
            }
            if (n > 0) {
                // Raw bytes alone are NOT liveness (docs/20 §6); lastRecvNs is refreshed only when
                // a complete frame is decoded in the drain loop above.
                rxBytes.addAndGet(n.toLong())
                decoder.append(buf, 0, n)
                needDrain = true
            }
        }
    }

    /** Handles one complete frame in the connected state. @return false when the session ended. */
    private fun handleFrame(s: Session, frame: RelayWireFrame): Boolean {
        try {
            when (frame.type) {
                RelayFrame.TYPE_AUTH, RelayFrame.TYPE_WELCOME -> {
                    failSession(
                        s,
                        PbError.Code.PROTOCOL_ERROR_VALUE,
                        "unexpected frame type 0x%02x after handshake".format(frame.type),
                    )
                    return false
                }
                RelayFrame.TYPE_PUBLISH_REQ -> {
                    handlePublishRequest(s, PublishRequest.parseFrom(frame.body))
                }
                RelayFrame.TYPE_PUBLISH_RESULT -> {
                    handlePublishResult(s, PublishResult.parseFrom(frame.body))
                }
                RelayFrame.TYPE_UNPUBLISH -> {
                    handleUnpublish(s, Unpublish.parseFrom(frame.body))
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
                    if (s.pendingPingNonce != 0L && pong.nonce == s.pendingPingNonce) {
                        val rtt = ((System.nanoTime() - s.pendingPingNs) / 1_000_000L).toInt().coerceAtLeast(0)
                        s.pendingPingNonce = 0L
                        rttMs = rtt
                        runCatching { listener.onRtt(rtt) }
                    }
                }
                RelayFrame.TYPE_ERROR -> {
                    val err = PbError.parseFrom(frame.body)
                    s.ioError = formatPeerError(err.codeValue, err.message)
                    return false
                }
                RelayFrame.TYPE_MEDIA -> {
                    if (frame.body.size + 1 > RelayFrame.MAX_MEDIA_LEN) {
                        failSession(s, PbError.Code.PROTOCOL_ERROR_VALUE, "MEDIA frame too large")
                        return false
                    }
                    val media = RelayMedia.parseBody(frame.body)
                    if (media == null) {
                        failSession(s, PbError.Code.PROTOCOL_ERROR_VALUE, "malformed MEDIA frame")
                        return false
                    }
                    val known = synchronized(ctrlLock) { s.streams.containsKey(media.streamId) }
                    if (!known) {
                        failSession(
                            s,
                            PbError.Code.PROTOCOL_ERROR_VALUE,
                            "MEDIA for unknown stream ${media.streamId}",
                        )
                        return false
                    }
                    rxMedia.incrementAndGet()
                    runCatching {
                        listener.onMedia(media.streamId, media.header, media.payload, media.payloadOffset, media.payloadLen)
                    }
                }
                RelayFrame.TYPE_SUBSCRIBE, RelayFrame.TYPE_STREAM_EVENT -> {
                    // Not used in ADP/1 (docs/20 §2): ignored like any other non-media frame type.
                }
                else -> {
                    // Unknown non-media frame types are ignored for forward compatibility.
                }
            }
        } catch (_: InvalidProtocolBufferException) {
            failSession(
                s,
                PbError.Code.BAD_REQUEST_VALUE,
                "malformed control frame (type 0x%02x)".format(frame.type),
            )
            return false
        }
        return true
    }

    private fun handlePublishRequest(s: Session, req: PublishRequest) {
        val invalid = DirectProtocol.validatePublish(
            codec = req.codecValue,
            sampleRate = req.sampleRate,
            channels = req.channels,
            frameMs = req.frameMs,
            bitrateBps = req.bitrateBps,
        )
        var changed: List<RelayStreamInfo>? = null
        var reply: PublishResult? = null
        synchronized(ctrlLock) {
            if (current !== s || s.closed) return
            if (invalid != null) {
                reply = PublishResult.newBuilder().setOk(false).setStreamId(0).setReason(invalid).build()
            } else if (s.streams.isNotEmpty()) {
                reply = PublishResult.newBuilder()
                    .setOk(false)
                    .setStreamId(0)
                    .setReason("stream already active")
                    .build()
            } else {
                val id = allocStreamIdLocked(s)
                s.streams[id] = RelayStreamInfo(
                    streamId = id,
                    identity = s.peerDevice,
                    label = req.label,
                    sourceKind = req.sourceKind,
                    channels = req.channels,
                    frameMs = req.frameMs,
                    bitrateBps = req.bitrateBps,
                )
                changed = s.streams.values.toList()
                reply = PublishResult.newBuilder().setOk(true).setStreamId(id).build()
            }
        }
        // Tell the mixer/UI about the new stream before the publisher can receive its grant and
        // send MEDIA (otherwise the first frames are dropped while the mixer still has no stream).
        changed?.let { list -> runCatching { listener.onStreamsChanged(list) } }
        reply?.let { r ->
            s.enqueueControl(RelayFrame.encode(RelayFrame.TYPE_PUBLISH_RESULT, r.toByteArray()))
        }
    }

    /** Receiver-local stream id: starts at 1, increments per accepted PUBLISH_REQ, skips 0. */
    private fun allocStreamIdLocked(s: Session): Int {
        var id = if (s.nextStreamId in 1..0xFFFF) s.nextStreamId else 1
        var guard = 0
        while (s.streams.containsKey(id) && guard < 0xFFFF) {
            id = if (id >= 0xFFFF) 1 else id + 1
            guard++
        }
        s.nextStreamId = if (id >= 0xFFFF) 1 else id + 1
        return id
    }

    private fun handleUnpublish(s: Session, unp: Unpublish) {
        var changed: List<RelayStreamInfo>? = null
        synchronized(ctrlLock) {
            if (current !== s) return
            if (s.streams.remove(unp.streamId) != null) changed = s.streams.values.toList()
        }
        changed?.let { list -> runCatching { listener.onStreamsChanged(list) } }
    }

    private fun handlePublishResult(s: Session, result: PublishResult) {
        var notifyOk = false
        var notifyErr = false
        var grantedId = 0
        var errReason = ""
        synchronized(ctrlLock) {
            if (current !== s || !s.publishPending) return
            s.publishPending = false
            val sent = s.publishSent
            s.publishSent = null
            val want = publishWanted
            val ok = result.ok && result.streamId in 1..0xFFFF
            when (RelayPublishPolicy.onResult(ok, sent, want)) {
                RelayPublishAction.ACCEPT_SUCCESS -> {
                    s.publishedStreamId = result.streamId
                    s.publishGranted = want
                    grantedId = result.streamId
                    notifyOk = true
                }
                RelayPublishAction.REPORT_FAILURE -> {
                    errReason = result.reason.ifEmpty {
                        if (result.ok) "peer returned an invalid stream id" else "publish rejected by peer"
                    }
                    notifyErr = true
                }
                RelayPublishAction.STALE_RELEASE_AND_RETRY -> {
                    // Belongs to an older config: release the granted stream, retry the wish now.
                    releasePublishedLocked(s, result.streamId)
                    reconcilePublishLocked(s)
                }
                RelayPublishAction.STALE_RETRY -> reconcilePublishLocked(s)
                RelayPublishAction.STALE_DROP -> {}
            }
        }
        if (notifyOk) runCatching { listener.onPublishResult(true, grantedId, "") }
        if (notifyErr) runCatching { listener.onPublishResult(false, 0, errReason) }
    }

    /** Sends UNPUBLISH for [streamId] and clears the active publish state. Caller holds ctrlLock. */
    private fun releasePublishedLocked(s: Session, streamId: Int) {
        if (streamId !in 1..0xFFFF) return
        if (s.publishedStreamId == streamId) {
            s.publishedStreamId = 0
            s.publishGranted = null
            s.clearMediaQueue()
        }
        s.enqueueControl(
            RelayFrame.encode(
                RelayFrame.TYPE_UNPUBLISH,
                Unpublish.newBuilder().setStreamId(streamId).build().toByteArray(),
            )
        )
    }

    /** Drives the session towards [publishWanted]. Caller holds ctrlLock. */
    private fun reconcilePublishLocked(s: Session) {
        if (!s.welcomed || s.closed) return
        val want = publishWanted
        if (want == null) {
            if (s.publishedStreamId != 0) releasePublishedLocked(s, s.publishedStreamId)
            return
        }
        if (s.publishedStreamId != 0) {
            if (s.publishGranted == want) return
            // Descriptor changed while publishing: UNPUBLISH the old stream, then request anew.
            releasePublishedLocked(s, s.publishedStreamId)
        }
        if (s.publishPending) return // in-flight request for an older config: its result is stale
        if (!s.canPub) {
            runCatching { listener.onPublishResult(false, 0, "host did not grant publish") }
            return
        }
        s.publishPending = true
        s.publishSent = want
        val req = PublishRequest.newBuilder()
            .setCodec(Codec.CODEC_OPUS)
            .setSampleRate(DirectProtocol.SAMPLE_RATE)
            .setChannels(want.channels)
            .setFrameMs(want.frameMs)
            .setBitrateBps(want.bitrateBps)
            .setLabel(DirectProtocol.truncateUtf8(want.label, DirectProtocol.MAX_LABEL_BYTES))
            .setSourceKind(want.sourceKind)
            .build()
        s.enqueueControl(RelayFrame.encode(RelayFrame.TYPE_PUBLISH_REQ, req.toByteArray()))
    }

    // ------------------------------------------------------------------ writer / errors / helpers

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
                    s.lastSentNs = System.nanoTime()
                }
            } catch (t: Throwable) {
                if (!s.closed && s.ioError == null) s.ioError = describeNetError("send", t)
            } finally {
                s.close("writer done")
            }
        }, "direct-writer").apply { start() }
        s.writer = t
    }

    /** Queues an ERROR frame followed by a close sentinel; the writer flushes it, then closes. */
    private fun failSession(s: Session, code: Int, message: String) {
        if (s.ioError == null) s.ioError = message
        if (s.closed || s.closeAfterFlush) return
        s.closeAfterFlush = true
        val err = PbError.newBuilder().setCodeValue(code).setMessage(message).build()
        s.enqueueErrorAndClose(RelayFrame.encode(RelayFrame.TYPE_ERROR, err.toByteArray()))
    }

    /**
     * Emits a state transition. [token] defaults to the current run token; threads of an earlier
     * run pass their own token so a stale emission is dropped after stop() / a new start.
     */
    private fun emitState(state: State, error: String?, token: Long = runToken) {
        if (token != runToken) return
        this.state = state
        runCatching { listener.onState(state, error) }
    }

    private fun resetStats() {
        txFrames.set(0); txMedia.set(0); rxFrames.set(0); rxMedia.set(0)
        mediaDropped.set(0); txBytes.set(0); rxBytes.set(0); rttMs = -1
    }

    private fun formatPeerError(code: Int, message: String): String {
        val name = RelayClient.relayErrorName(code)
        return if (message.isEmpty()) "peer error $name" else "peer error $name: $message"
    }

    /** One TCP connection. Write queue is shared with RelayClient; ctrl fields guarded by ctrlLock. */
    private class Session(val role: Role, val socket: Socket) {
        @Volatile var input: InputStream? = null
        @Volatile var output: OutputStream? = null
        @Volatile var closed = false
        @Volatile var closeReason: String? = null
        @Volatile var writer: Thread? = null
        @Volatile var welcomed = false
        @Volatile var peerDevice: String = ""
        @Volatile var sessionId: Long = 0
        @Volatile var lastRecvNs = System.nanoTime()
        @Volatile var lastSentNs = System.nanoTime()
        @Volatile var pingIntervalNs = DirectProtocol.HEARTBEAT_MS * 1_000_000L
        @Volatile var pendingPingNonce = 0L
        @Volatile var pendingPingNs = 0L
        @Volatile var ioError: String? = null
        @Volatile var closeAfterFlush = false

        /** Set once by the session cleanup (endHostSession / endGuestSession): makes cleanup idempotent. */
        val ended = AtomicBoolean(false)

        // Guarded by the client's ctrlLock.
        var publishPending = false
        var publishSent: PublishConfig? = null
        var publishGranted: PublishConfig? = null
        var canPub = true
        @Volatile var publishedStreamId = 0
        val streams = LinkedHashMap<Int, RelayStreamInfo>()
        var nextStreamId = 1

        // Bounded priority write queue shared with RelayClient (control first, 20-frame media).
        private val queue = SessionWriteQueue(isClosed = { closed }, onOverflow = { close(it) })

        fun enqueueControl(frame: ByteArray) = queue.enqueueControl(frame)

        fun enqueueErrorAndClose(frame: ByteArray) = queue.enqueueErrorAndClose(frame)

        fun enqueueMedia(frame: ByteArray): RelaySendResult = queue.enqueueMedia(frame)

        fun takeNext(): Any? = queue.takeNext()

        fun queuedMs(): Int = queue.queuedMs()

        fun clearMediaQueue() = queue.clearMedia()

        fun clearQueues() = queue.clearAll()

        fun close(reason: String) {
            if (closed) return
            closed = true
            closeReason = reason
            runCatching { socket.close() }
            queue.wake()
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val ACCEPT_POLL_MS = 250
        private const val HOST_BIND_RETRY_WINDOW_NS = 5_000_000_000L
        private const val HOST_BIND_RETRY_STEP_MS = 250L
        private const val READ_POLL_MS = 250
        private const val JOIN_TIMEOUT_MS = 1_000L
        private const val WRITER_JOIN_MS = 500L
        private const val AUTH_WINDOW_NS = DirectProtocol.AUTH_WINDOW_MS * 1_000_000L
        private const val LIVENESS_TIMEOUT_NS = DirectProtocol.LIVENESS_TIMEOUT_MS * 1_000_000L
        private const val MSG_HOST_BUSY = "host already has a guest"
    }
}
