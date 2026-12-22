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
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.pb.Client.AudioFormat
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.BoundDatagramSocket
import io.ktor.network.sockets.ConnectedDatagramSocket
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.sockets.toJavaAddress
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.util.network.address
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.UnresolvedAddressException
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class NetClient(val context: Context) {

    private val tag = NetClient::class.simpleName

    private fun defaultScope(): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineName("NetClientCoroutine") + CoroutineExceptionHandler { _, cause ->
            Log.d(tag, cause.stackTraceToString())
            _callback?.launch {
                onError(cause.message, cause)
            }
        }
    )

    private var _callback: Callback? = null
    private var _scope: CoroutineScope? = null
    private val scope: CoroutineScope get() = _scope!!

    /**
     * Attempt generation. Bumped by every connect() and by stop(); an attempt remembers the value
     * it started with. Its late cleanup (cancelled connect, timeout, handshake failure, receiver
     * error) compares that value and becomes a no-op once stale — cleanups used to clear and close
     * whatever _selectorManager/_scope/_tcpSocket/_callback held at that moment, so a cancelled
     * attempt unwinding on IO right after stop() killed the fresh attempt a quick pause→play or a
     * retry had just started (no error delivered either, because _callback had been nulled):
     * the UI stayed on "connecting" until the user tried again.
     */
    private val _attemptGen = java.util.concurrent.atomic.AtomicInteger(0)

    private fun isCurrentAttempt(gen: Int): Boolean = _attemptGen.get() == gen

    private var _selectorManager: SelectorManager? = null
    private val selectorManager get() = _selectorManager!!
    private var _tcpSocket: Socket? = null
    private val tcpSocket get() = _tcpSocket!!

    /**
     * True once the control handshake has completed and the control reader is running. A socket
     * object exists earlier (right after TCP connect), but writing an uplink request before this
     * would interleave with the handshake bytes on the same stream.
     */
    @Volatile
    private var _ready = false

    /**
     * The control connection's ONLY write channel; valid after the handshake. Never call
     * `tcpSocket.openWriteChannel()` per command: it attaches a new channel each time, a socket
     * allows exactly one writer, and the second call throws
     * `IllegalStateException("writing channel has already been set")` — which runCatching swallowed,
     * so after the handshake the receive toggle and uplink start/stop silently never worked. A
     * ByteWriteChannel is also single-writer (concurrent writePacket interleaves bytes), so all
     * control writes are serialised under [_writeMutex].
     */
    @Volatile
    private var _tcpWrite: ByteWriteChannel? = null
    /** Serialises writes on [_tcpWrite]: heartbeat replies, receive toggle and uplink requests must not write concurrently. */
    private val _writeMutex = Mutex()
//    private var _udpSocket: ConnectedDatagramSocket? = null
    private var _udpSocket: BoundDatagramSocket? = null
    private val udpSocket get() = _udpSocket!!

    private var _heartbeatLastTick = TimeSource.Monotonic.markNow()

    // ---- uplink state
    //
    // Two lanes can run at once (microphone + phone output), each its own session on the PC with
    // its own id, transport and target device. They are indexed by [UplinkLane.source].
    /**
     * Requests in flight, FIFO. The control reader answers them in the order the PC replies, so a
     * queue is what pairs an answer with its request. Concurrent because the reader pops on the IO
     * coroutine while the lane coroutine pushes.
     */
    private val _uplinkPending = java.util.concurrent.ConcurrentLinkedQueue<UplinkPending>()
    private val _uplinkLanes = java.util.concurrent.ConcurrentHashMap<Int, UplinkLane>()
    /** Serialises start requests so two lanes cannot interleave their request bytes. */
    private val _uplinkStartMutex = Mutex()

    /**
     * One in-flight uplink start request. [closed] marks a request whose waiter gave up (timeout):
     * the entry stays in the FIFO so the PC's late reply is consumed by it instead of being paired
     * with a newer request, and the control reader drops that reply instead of completing anything.
     */
    private class UplinkPending {
        val deferred = CompletableDeferred<Int>()
        @Volatile
        var closed = false
    }

    /** One uplink session. `source` 0 = microphone, 1 = phone output. */
    private class UplinkLane(val source: Int) {
        @Volatile var id = 0
        @Volatile var overTcp = false
        var host = ""
        var port = 0
        var write: ByteWriteChannel? = null
        var datagram: BoundDatagramSocket? = null
        var socket: Socket? = null
        /** Reused send target address; see the sendUplink comment. */
        var target: InetSocketAddress? = null
        /** When the last UDP registration datagram was sent (System.nanoTime); see rawSendUplink's resend logic. */
        var lastRegistrationNs = 0L
        /**
         * Uplink send queue. The send thread is a plain thread ([UplinkSender]'s sendLoop) while
         * Ktor's `send` suspends; the old per-packet `runBlocking` built an event loop and blocked the
         * caller ~200-300×/s — jitter by itself on mid-range phones. Now: post to the queue, one
         * resident coroutine sends in order; the hot path is a single trySend, no blocking, no
         * coroutines created.
         */
        var outbox: kotlinx.coroutines.channels.Channel<ByteArray>? = null
        /** v2 framing parameters for this lane (negotiated on the control connection). */
        var v2: Boolean = false
        var codec: Int = 0
        var frameMsX10: Int = 100
    }

    /** Negotiated v2 AudioFormat; null = legacy v1 connection. */
    @Volatile
    private var _v2Format: AudioFormat? = null
    private var _mediaReceiver: MediaReceiverV2? = null
    private var _downlinkTcpSupported: Boolean = false

    val negotiatedV2: Boolean get() = _v2Format != null
    val negotiatedCodec: Int
        get() = if (_v2Format?.codec == AudioFormat.Codec.CODEC_OPUS) 1 else 0
    val downlinkTcpSupported: Boolean get() = _downlinkTcpSupported

    private companion object {
        /**
         * Downlink UDP receive buffer candidates, largest first. 48 kHz/stereo/16-bit is ~192 KB/s
         * while Android's default SO_RCVBUF is often only 64-128 KB (<half a second): delay the read
         * loop by a GC pause or a scheduling blip and the kernel drops packets — random crackles or
         * brief dropouts that look like "bad Wi-Fi" but are just a small local buffer. 1 MB costs
         * memory, not latency. Some ROMs reject large values with an exception, hence the step-down
         * in bindDownlinkUdp.
         */
        val UDP_RECEIVE_BUFFER_STEPS = intArrayOf(1 shl 20, 512 shl 10, 256 shl 10, 128 shl 10)

        /** Uplink send buffer candidates, largest first. */
        val UDP_SEND_BUFFER_STEPS = intArrayOf(512 shl 10, 256 shl 10, 128 shl 10)

        /**
         * Uplink registration resend interval. The PC learns the uplink's source address only from a
         * 4-byte datagram and discards the lane's audio until one arrives; losing that first UDP
         * packet is common during Wi-Fi power-state transitions. Re-registration is idempotent on the
         * PC (refreshes the same source's address), so resend every 2 s while sending — one small
         * packet per 2 s.
         */
        const val UPLINK_REGISTRATION_RESEND_NS = 2_000_000_000L

        /**
         * Dedicated thread for the audio hot path. The downlink read→AudioTrack.write chain used to
         * run on the shared `Dispatchers.IO` (a 64-thread pool where DataStore, uplink sends and log
         * writes queue too); once another task held a thread, the audio write ran a few ms late —
         * an occasional click. The platform does the same: AudioTrack's internal AudioTrackThread
         * sets THREAD_PRIORITY_AUDIO in-process, and ExoPlayer/WebRTC output threads are dedicated
         * high-priority threads too. Single-threaded, one per process: injection and playback share
         * the same feed(), so queueing them on one audio thread is more controllable than being
         * scattered across the IO pool. `Process.setThreadPriority` is refused on a few ROMs, hence
         * the runCatching — even without it, owning a thread is already the win.
         */
        private val audioDispatcher: CoroutineDispatcher by lazy {
            // The priority must be set INSIDE the new thread's runnable: the ThreadFactory lambda
            // runs on the creating thread, so calling setThreadPriority there would only boost the
            // caller (the first thread to use this dispatcher), leaving the new thread normal.
            Executors.newSingleThreadExecutor { r ->
                Thread({
                    runCatching {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                    }
                    r.run()
                }, "audiodrop-audio")
            }.asCoroutineDispatcher()
        }
    }


    enum class CMD {
        CMD_NONE,
        CMD_GET_FORMAT,
        CMD_START_PLAY,
        CMD_HEARTBEAT,

        // Uplink (phone microphone -> PC). Appended, never renumbered: the four above are what
        // every deployed PC already speaks.
        CMD_UPLINK_START,
        CMD_UPLINK_STOP,
        CMD_ERROR,

        /**
         * Playback switch, no payload. After connecting it toggles the audio stream on its own,
         * leaving the TCP connection and heartbeats alone — connect and receive are independent.
         */
        CMD_PLAY,
        CMD_PAUSE,

        // v2 (0.2.0), appended so v1 ordinals never change.
        CMD_GET_FORMAT_V2,
        CMD_STATS_REPORT,
        CMD_CLIENT_CAPS,
    }

    /** Capability bits exchanged in CMD_CLIENT_CAPS / AudioFormat.capabilities. */
    object Caps {
        const val PCM = 1 shl 0
        const val OPUS_DECODE = 1 shl 1
        const val OPUS_ENCODE = 1 shl 2
        const val TCP_DOWNLINK = 1 shl 3
        const val STATS = 1 shl 4
        const val FEC = 1 shl 5
    }

    /** Why the PC refused an uplink request. Mirrors the server's `reason` field. */
    object ErrorReason {
        const val UNKNOWN_COMMAND = 0
        const val PORT_BIND_FAILED = 1
        const val DEVICE_OPEN_FAILED = 2
        const val NO_ENDPOINT = 3
    }

    interface Callback {
        val scope: CoroutineScope
        suspend fun log(message: String)
        suspend fun onReceiveAudioFormat(format: AudioFormat)
        /** v2 format announcement (fixed 48 kHz/16-bit/stereo + negotiated codec/frame length). Defaults to v1. */
        suspend fun onReceiveFormatV2(format: AudioFormat) = onReceiveAudioFormat(format)
        /** One validated v2 media payload; called on the receiver thread, must not block. */
        fun onReceiveV2Frame(payload: ByteArray, offset: Int, length: Int, header: FrameHeader) {}
        suspend fun onPlaybackStarted()
        suspend fun onReceiveAudioData(audioData: ByteBuffer)
        suspend fun onError(message: String?, cause: Throwable?)

        /**
         * False when [onReceiveAudioFormat] could not open a sink (unsupported format, track refused).
         * The session then stops here instead of asking the PC to start sending into nothing.
         */
        val formatAccepted: Boolean get() = true

        // ---- uplink. Default no-ops so the playback callback does not have to implement any of it.
        /** PC accepted the uplink: `id` is the handle the audio must be tagged with. */
        suspend fun onUplinkStarted(id: Int) {}

        /** PC refused the uplink; `reason` is one of [ErrorReason]. */
        suspend fun onUplinkRejected(reason: Int) {}

        /** Control connection is gone, so the uplink cannot continue either. */
        suspend fun onUplinkStopped() {}

        fun launch(block: suspend Callback.() -> Unit): Job {
            return scope.launch {
                block()
            }
        }
    }

    /**
     * Starts the playback connection. [onReady] is invoked once the control handshake has
     * completed and the control channel (reader + write channel) is usable; it is never invoked
     * when the attempt fails or is stopped. Callers that borrow this connection for the uplink
     * (UplinkController.attachClient) must wait for it instead of attaching right after start():
     * the connect/handshake is asynchronous, and an uplink request sent before it ends would be
     * written into the handshake stream or fail against a not-yet-connected socket.
     */
    fun start(host: String, port: Int, callback: Callback, onReady: (() -> Unit)? = null) {
        connect(host, port, callback, withPlayback = true, onReady = onReady)
    }

    /**
     * Control-only connection: a TCP control channel with no format handshake and no playback.
     *
     * The uplink needs a control channel to ask the PC for a slot, but nothing else — so sending
     * must not require the user to start receiving first. The PC's `cmd_uplink_start` handler is
     * independent of `cmd_start_play`, so this connection is enough on its own.
     *
     * Suspends until the socket is actually connected: [startUplink] would refuse immediately
     * against a client whose connect coroutine has not finished yet.
     */
    suspend fun startControlOnly(host: String, port: Int, callback: Callback) {
        val ready = CompletableDeferred<Unit>()
        connect(host, port, callback, withPlayback = false, ready = ready)
        ready.await()
    }

    private fun connect(
        host: String,
        port: Int,
        callback: Callback,
        withPlayback: Boolean,
        ready: CompletableDeferred<Unit>? = null,
        onReady: (() -> Unit)? = null,
    ) {
        Log.d(tag, "$host:$port playback=$withPlayback")
        val gen = _attemptGen.incrementAndGet()
        val attemptScope = defaultScope()
        _scope = attemptScope
        attemptScope.launch {
            _callback = callback

            if (_selectorManager != null) {
                ready?.completeExceptionally(Exception("Repeat start"))
                throw Exception("Repeat start")
            }

            _callback?.launch {
                log("${context.getString(R.string.label_connecting)} $host:$port")
            }
            _selectorManager = SelectorManager(Dispatchers.IO)

            val socket = try {
                withTimeout(3.seconds) {
                    aSocket(selectorManager).tcp().connect(host, port)
                }
            } catch (e: TimeoutCancellationException) {
                if (isActive) {
                    failConnect(gen, callback, ready, context.getString(R.string.label_timeout), e)
                } else {
                    abortConnect(gen, ready, e)
                }
                return@launch
            } catch (e: UnresolvedAddressException) {
                if (isActive) {
                    failConnect(gen, callback, ready, context.getString(R.string.label_unresolved_address), e)
                } else {
                    abortConnect(gen, ready, e)
                }
                return@launch
            } catch (e: CancellationException) {
                // stop() cancelled this attempt (user disconnected): cleanup only, no error callback.
                abortConnect(gen, ready, e)
                return@launch
            } catch (e: Throwable) {
                if (isActive) {
                    failConnect(gen, callback, ready, e.message ?: e.javaClass.simpleName, e)
                } else {
                    abortConnect(gen, ready, e)
                }
                return@launch
            }
            if (!isCurrentAttempt(gen)) {
                // stop() ran while connect() was completing: this socket belongs to nobody.
                runCatching { socket.close() }
                return@launch
            }
            _tcpSocket = socket
            _connectedHost = host
            _callback?.launch {
                log("TCP connected")
            }

            val tcpReadChannel = tcpSocket.openReadChannel()
            // Opened exactly once here; every later write reuses it (see the _tcpWrite comment).
            _tcpWrite = tcpSocket.openWriteChannel()

            // ---- v2 handshake first; fall back to the v1 CMD_GET_FORMAT on older PCs.
            // This also runs for control-only connections (uplink-only send lanes) so the PC
            // negotiates v2 framing/codec even when the phone never opened playback.
            var negotiatedFormat: AudioFormat? = null
            var isV2 = false
            if (!writeControl { it.writeCMD(CMD.CMD_GET_FORMAT_V2) }) {
                failHandshake(gen, context.getString(R.string.label_link_broken))
                return@launch
            }
            var cmd = tcpReadChannel.readCMD()
            if (cmd == CMD.CMD_GET_FORMAT_V2) {
                val fmt = tcpReadChannel.readAudioFormat()
                if (fmt == null || fmt.protoVersion < 2) {
                    failHandshake(gen, "malformed v2 audio format")
                    return@launch
                }
                var caps = Caps.PCM or Caps.TCP_DOWNLINK or Caps.STATS or Caps.FEC
                if (OpusCodec.isAvailable(context)) {
                    caps = caps or Caps.OPUS_DECODE or Caps.OPUS_ENCODE
                }
                if (!writeControl { it.writeCMDWithCaps(CMD.CMD_CLIENT_CAPS, caps) }) {
                    failHandshake(gen, context.getString(R.string.label_link_broken))
                    return@launch
                }
                val cmd2 = tcpReadChannel.readCMD()
                if (cmd2 == CMD.CMD_ERROR) {
                    val reason = runCatching { tcpReadChannel.readIntLE() }.getOrDefault(0)
                    Log.w(tag, "PC refused CLIENT_CAPS reason=$reason")
                    failHandshake(gen, context.getString(R.string.label_format_not_ready))
                    return@launch
                }
                if (cmd2 != CMD.CMD_CLIENT_CAPS) {
                    failHandshake(gen, "unexpected cmd $cmd2 during CLIENT_CAPS")
                    return@launch
                }
                val finalFmt = tcpReadChannel.readAudioFormat()
                if (finalFmt == null) {
                    failHandshake(gen, "malformed v2 final format")
                    return@launch
                }
                negotiatedFormat = finalFmt
                isV2 = true
                _v2Format = finalFmt
            } else if (cmd == CMD.CMD_ERROR) {
                val reason = runCatching { tcpReadChannel.readIntLE() }.getOrDefault(0)
                if (reason == ErrorReason.UNKNOWN_COMMAND) {
                    // Old PC: unknown command, keep the connection and use v1 CMD_GET_FORMAT.
                    _v2Format = null
                    if (!writeControl { it.writeCMD(CMD.CMD_GET_FORMAT) }) {
                        failHandshake(gen, context.getString(R.string.label_link_broken))
                        return@launch
                    }
                    cmd = tcpReadChannel.readCMD()
                    if (cmd == CMD.CMD_ERROR) {
                        val reason2 = runCatching { tcpReadChannel.readIntLE() }.getOrDefault(0)
                        Log.w(tag, "PC refused get_format reason=$reason2")
                        _callback?.launch {
                            log(context.getString(R.string.label_format_not_ready))
                        }?.join()
                        failHandshake(gen, context.getString(R.string.label_format_not_ready))
                        return@launch
                    }
                    if (cmd != CMD.CMD_GET_FORMAT) {
                        failHandshake(gen, "unexpected cmd $cmd during GET_FORMAT")
                        return@launch
                    }
                    val fmt = tcpReadChannel.readAudioFormat()
                    if (fmt == null) {
                        failHandshake(gen, "malformed audio format")
                        return@launch
                    }
                    negotiatedFormat = fmt
                } else if (reason == ErrorReason.NO_ENDPOINT) {
                    // reason=3: new PC whose capture format is not ready yet (not an old PC).
                    Log.w(tag, "PC get_format_v2 not ready reason=$reason")
                    _callback?.launch {
                        log(context.getString(R.string.label_format_not_ready))
                    }?.join()
                    failHandshake(gen, context.getString(R.string.label_format_not_ready))
                    return@launch
                } else {
                    failHandshake(gen, "PC error reason=$reason during GET_FORMAT_V2")
                    return@launch
                }
            } else {
                failHandshake(gen, "unexpected cmd $cmd during GET_FORMAT_V2")
                return@launch
            }
            val audioFormat = negotiatedFormat
            if (audioFormat == null) {
                failHandshake(gen, "malformed audio format")
                return@launch
            }
            if (!withPlayback) {
                // Control-only (uplink send lane): v2 format/caps already negotiated above; do not
                // create an AudioTrack or start playback, only answer uplink requests.
                if (!isCurrentAttempt(gen)) return@launch
                _ready = true
                ready?.complete(Unit)
                launchControlReader(tcpReadChannel, attemptScope)
                return@launch
            }
            _callback?.launch {
                if (isV2) onReceiveFormatV2(audioFormat) else onReceiveAudioFormat(audioFormat)
            }?.join()   // wait AudioTrack created
            // The format callback now reports failure instead of throwing (throwing killed the app).
            // Without this check the stream would be asked to start and the PC would push audio into
            // a phone with no track.
            if (_callback?.formatAccepted == false) {
                Log.w(tag, "format not accepted; not starting playback")
                _v2Format = null
                failHandshake(gen, context.getString(R.string.label_unsupported_format))
                return@launch
            }

            _callback?.launch {
                log("get format success")
            }

            // start play
            if (!writeControl { it.writeCMD(CMD.CMD_START_PLAY) }) {
                failHandshake(gen, context.getString(R.string.label_link_broken))
                return@launch
            }
            cmd = tcpReadChannel.readCMD()
            if (cmd != CMD.CMD_START_PLAY) {
                failHandshake(gen, "PC did not acknowledge START_PLAY")
                return@launch
            }
            val id = tcpReadChannel.readIntLE()
            if (id <= 0) {
                failHandshake(gen, "PC returned playback id $id")
                return@launch
            }

            // The handshake just finished; only now does the PC-side peer exist. A receive toggle the
            // user flipped before this (almost certainly "off" right after connecting) must be
            // re-sent here — earlier commands found no peer and were dropped. Without this the PC
            // keeps pushing while the UI shows "not receiving": sound the moment you connect.
            writeControl {
                it.writeCMD(if (_wantedReceiving) CMD.CMD_PLAY else CMD.CMD_PAUSE)
            }
            // A writeControl cancelled by stop() reports false instead of throwing, so the
            // coroutine can reach this point after the attempt was already superseded.
            if (!isCurrentAttempt(gen)) return@launch

            _callback?.launch {
                onPlaybackStarted()
            }

            // Bind the downlink UDP to the TCP local address: on dual-SIM/multi-NIC machines this
            // keeps UDP on the same NIC as TCP, else the routing table may pick another one and the
            // PC never sees a source address it can reply to.
            val localInet = (tcpSocket.localAddress.toJavaAddress() as? java.net.InetSocketAddress)?.address

            // heartbeat loop
            attemptScope.launch {
                _heartbeatLastTick = TimeSource.Monotonic.markNow()
                while (true) {
                    Log.d(tag, "check heartbeat")
                    if (TimeSource.Monotonic.markNow() - _heartbeatLastTick > 5.seconds) {
                        throw Exception("heartbeat timeout")
                    }
                    delay(3.seconds)
                }
            }
            launchControlReader(tcpReadChannel, attemptScope)
            // Handshake complete and control reader running: the control channel (and therefore
            // the uplink borrow) can be used from here on.
            if (!isCurrentAttempt(gen)) return@launch
            _ready = true
            runCatching { onReady?.invoke() }

            if (isV2) {
                // v2 downlink: MediaReceiverV2 reads frames into the AudioPlayer's JitterBuffer.
                // Loopback (adb reverse) uses the TCP downlink port+1 when the PC supports it;
                // otherwise UDP. An old PC on loopback keeps the "receive needs UDP" notice.
                val fmt = audioFormat
                val loopback = isLoopbackHost(host)
                val useTcpDownlink = loopback && (fmt.capabilities and Caps.TCP_DOWNLINK) != 0 &&
                    fmt.downlinkTcpPort > 0
                _downlinkTcpSupported = useTcpDownlink
                if (!(loopback && !useTcpDownlink)) {
                    val receiver = MediaReceiverV2(
                        host = host,
                        port = port,
                        tcpPort = if (useTcpDownlink) fmt.downlinkTcpPort else 0,
                        playbackId = id,
                        useTcp = useTcpDownlink,
                        bindAddress = localInet?.hostAddress,
                        onFrame = { payload, offset, length, header ->
                            // A receiver whose attempt was stopped or replaced must not feed the
                            // next session's jitter buffer.
                            if (isCurrentAttempt(gen)) {
                                _callback?.onReceiveV2Frame(payload, offset, length, header)
                            }
                        },
                        onError = { message ->
                            Log.w(tag, "v2 receiver error: $message")
                            val cb = _callback
                            if (cb != null && isCurrentAttempt(gen)) {
                                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                                    runCatching { cb.onError("downlink: $message", null) }
                                }
                            }
                        },
                    )
                    if (!isCurrentAttempt(gen)) {
                        receiver.stop()
                        return@launch
                    }
                    _mediaReceiver = receiver
                    receiver.start()
                } else {
                    Log.w(tag, "v2 on loopback but PC has no TCP downlink (port+1)")
                }
                return@launch
            }

            if (!isCurrentAttempt(gen)) return@launch
            val udp = bindDownlinkUdp(localInet)
            if (!isCurrentAttempt(gen)) {
                runCatching { udp.close() }
                return@launch
            }
            _udpSocket = udp

            // v1 audio data read loop
            //
            // Runs on the dedicated high-priority thread (see audioDispatcher): every step here is
            // audio hot path — receive, copy, `AudioTrack.write`. On the shared IO pool, DataStore or
            // uplink sends preempt it, and a few ms of write delay is an audible click.
            attemptScope.launch(audioDispatcher) {
                // The registration datagram must be re-sent: the PC marks "this UDP source address" as
                // our peer only upon receiving the first 4-byte datagram. Sent once and lost on Wi-Fi
                // (or dropped before the PC built the peer), there is silence forever with no error —
                // UI shows connected and the PC thinks so too. Resend while "wanting to receive but no
                // first packet yet"; stop once received.
                //
                // Not sent when not receiving: the PC pushes nothing then (playing=false), so
                // registering is useless traffic.
                val registration = ByteBuffer.allocate(4)
                    .order(ByteOrder.LITTLE_ENDIAN).putInt(id).array()
                val peerAddress = InetSocketAddress(host, port)
                // Instance field: setReceiving(true) resets it to false so resending starts again.
                // It used to be cancelled on first packet, so after toggling receive off/on nobody ever
                // re-registered and there was no sound. The loop stays, but no longer spins every
                // 200 ms: parked on [registrationWake] while registered or not wanting to receive —
                // zero wakeups (it can sit there overnight).
                udpRegistered.set(false)
                // The resend loop runs on the IO pool: it only sends a 4-byte packet every 200 ms and
                // has no business on the audio thread.
                launch(Dispatchers.IO) {
                    while (isActive) {
                        if (!_wantedReceiving || udpRegistered.get()) {
                            registrationWake.receive()
                            continue
                        }
                        runCatching {
                            udpSocket.send(
                                Datagram(
                                    kotlinx.io.Buffer().apply { write(registration) },
                                    peerAddress,
                                )
                            )
                        }
                        // Re-check after 200 ms, or immediately when the state changes.
                        kotlinx.coroutines.withTimeoutOrNull(200) { registrationWake.receive() }
                    }
                }
                while (true) {
                    // Reuse one receive buffer instead of allocating a ByteArray per packet. The old
                    // readByteArray() + ByteBuffer.wrap() copied three times (pooled direct buffer →
                    // Ktor Segment → fresh array); at ~130-260 datagrams/s that was hundreds of KB/s
                    // of short-lived garbage — a GC burst stalled this coroutine as an audible click.
                    // Now one copy, zero allocation in steady state.
                    //
                    // Contract: the callback must NOT retain this ByteBuffer (both consumers copy or
                    // write to the AudioTrack immediately); the next loop iteration overwrites it.
                    val buf = readDatagramIntoRxBuffer(port)
                    if (buf == null) {
                        continue
                    }
                    if (udpRegistered.compareAndSet(false, true)) {
                        Log.i(tag, "first audio datagram received, registration stopped")
                    }
                    // Called directly, not through `launch`. The callback scope is MainScope, so the
                    // old code posted one coroutine per datagram to the main looper — about 260 per
                    // second at 48 kHz / float32 / stereo — which is both a jank source and a
                    // reordering hazard: packets were written to the AudioTrack in whatever order the
                    // main thread happened to pick them up. Calling here keeps the whole path on this
                    // single audio thread, so datagrams stay in arrival order and off the UI thread.
                    // The bounded write retries give backpressure instead of dropping the packet.
                    _callback?.onReceiveAudioData(buf)
                }
            }
        }
    }

    /**
     * Downlink audio receive buffer, one per process. 2048 bytes: the PC fragments at mtu=1492, a
     * single datagram is at most 1464 bytes — ample margin. Only the UDP read coroutine touches it,
     * so no synchronisation needed.
     */
    private val _rxBytes = ByteArray(2048)
    private val _rxBuffer: ByteBuffer =
        ByteBuffer.wrap(_rxBytes).order(ByteOrder.LITTLE_ENDIAN)

    /**
     * Reads one datagram into the reusable buffer, returning a view of [0, n). A single copy
     * (Ktor's Source → our array) instead of readByteArray()'s allocate-then-wrap. null = empty
     * datagram; the caller just skips it.
     */
    private suspend fun readDatagramIntoRxBuffer(expectedPort: Int): ByteBuffer? {
        while (true) {
            val datagram = udpSocket.receive()
            val from = datagram.address
            // Ktor 3 wraps every java.net.InetSocketAddress in its own class
            // (JavaSocketAddressUtils.toSocketAddress), so testing for the java type alone would
            // reject *every* datagram. Accept both spellings; anything else is not an IP peer.
            val fromPort = when (from) {
                is io.ktor.network.sockets.InetSocketAddress -> from.port
                is java.net.InetSocketAddress -> from.port
                else -> -1
            }
            // The PC sends audio from the same socket that accepted our registration, so the
            // source port is the server port. The receive socket itself sits on an ephemeral
            // port, and without this check any stray datagram sent there would be played as PCM
            // (a click) and would mark the endpoint registered.
            if (fromPort != expectedPort) {
                Log.w(tag, "dropped UDP datagram from $from (expected port $expectedPort)")
                continue
            }
            val n = datagram.packet.readAtMostTo(_rxBytes, 0, _rxBytes.size)
            if (n <= 0) {
                return null
            }
            _rxBuffer.clear()
            _rxBuffer.limit(n)
            return _rxBuffer
        }
    }

    /**
     * The single entry point for all control-connection writes, guaranteeing both: reuse of the one
     * [ByteWriteChannel] (a socket allows only one attached writer), and serialisation of the whole
     * write under [_writeMutex] — the channel is single-writer, and concurrent writePacket from a
     * heartbeat reply, receive toggle or uplink request would interleave bytes into garbage
     * command words on the PC. False = no connection (or the write failed); treat as "connection lost".
     */
    private suspend fun writeControl(block: suspend (ByteWriteChannel) -> Unit): Boolean {
        _writeMutex.withLock {
            val ch = _tcpWrite ?: return false
            return try {
                block(ch)
                true
            } catch (t: Throwable) {
                Log.w(tag, "control write failed: ${t.javaClass.simpleName}: ${t.message}")
                false
            }
        }
    }

    /**
     * Single reader for the control channel. Everything the PC sends after the handshake arrives
     * here: heartbeats, uplink accept/reject, and errors. Keeping one reader is what lets a
     * request/response pair (uplink start) work without a second socket — and it is also what a
     * control-only connection runs, where there is no playback at all.
     */
    private fun launchControlReader(
        tcpReadChannel: io.ktor.utils.io.ByteReadChannel,
        owner: CoroutineScope,
    ) {
        owner.launch {
            while (true) {
                // null = unknown command byte (newer version on the other end, or a desynced
                // stream). Reading on by lengths only drifts further; disconnect and let the upper
                // layer reconnect rather than act on a phantom command.
                val cmd = tcpReadChannel.readCMD() ?: run {
                    Log.w(tag, "unknown command byte, closing control channel")
                    throw IllegalStateException("unknown command")
                }
                when (cmd) {
                    CMD.CMD_HEARTBEAT -> {
                        Log.d(tag, "receive heartbeat")
                        _heartbeatLastTick = TimeSource.Monotonic.markNow()
                        writeControl { it.writeCMD(CMD.CMD_HEARTBEAT) }
                    }
                    CMD.CMD_UPLINK_START -> {
                        val upId = tcpReadChannel.readIntLE()
                        Log.d(tag, "uplink accepted id=$upId")
                        val pending = _uplinkPending.poll()
                        if (pending == null || pending.closed) {
                            Log.w(tag, "dropping late uplink reply id=$upId (no live request)")
                        } else {
                            pending.deferred.complete(upId)
                        }
                    }
                    CMD.CMD_ERROR -> {
                        val reason = tcpReadChannel.readIntLE()
                        Log.w(tag, "PC error reason=$reason")
                        val pending = _uplinkPending.poll()
                        if (pending != null && !pending.closed) {
                            pending.deferred.complete(-reason - 1)   // negative carries the reason
                        }
                        _callback?.launch { onUplinkRejected(reason) }
                    }
                    CMD.CMD_UPLINK_STOP -> {
                        Log.d(tag, "uplink stop acknowledged")
                    }
                    else -> {
                        // A handshake-only command (CMD_GET_FORMAT / CMD_START_PLAY etc.) arriving on
                        // the control channel means the two state machines desynced; log it, never swallow.
                        Log.w(tag, "unexpected cmd on control channel: $cmd")
                    }
                }
            }
        }
    }

    /**
     * A connect attempt that failed leaves a live selector thread and an io scope behind. Without
     * this, every retry (the uplink opens its own client each time) leaks one.
     */
    private fun releaseHalfOpen(gen: Int) {
        // A superseded attempt must not touch the state a newer attempt now owns.
        if (!isCurrentAttempt(gen)) return
        _ready = false
        runCatching { _selectorManager?.close() }
        _selectorManager = null
        runCatching { _scope?.cancel() }
        _scope = null
        _callback = null
        runCatching { _tcpSocket?.close() }
        _tcpSocket = null
        _tcpWrite = null
    }

    /**
     * A connect attempt failed before the handshake started (refused, timeout, unresolvable).
     * Deliver the error on an independent scope instead of throwing it out of the coroutine:
     * releaseHalfOpen() cancels that coroutine's scope and clears _callback, so the throw used to
     * be swallowed as a secondary failure — the UI stayed on "connecting" forever and
     * auto-reconnect never retried after a failed attempt.
     */
    private fun failConnect(gen: Int, callback: Callback, ready: CompletableDeferred<Unit>?, reason: String, cause: Throwable?) {
        val readyCause = when (cause) {
            null -> Exception(reason)
            is Exception -> cause
            else -> Exception(cause.message ?: cause.javaClass.simpleName)
        }
        if (!isCurrentAttempt(gen)) {
            // The attempt was stopped or replaced before it failed: only unblock a caller that
            // may still be awaiting `ready`; never report an error for a connection nobody wants.
            ready?.completeExceptionally(readyCause)
            return
        }
        abortConnect(gen, ready, readyCause)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { callback.onError(reason, cause) }
        }
    }

    private fun abortConnect(gen: Int, ready: CompletableDeferred<Unit>?, cause: Throwable) {
        releaseHalfOpen(gen)
        ready?.completeExceptionally(cause)
    }

    /**
     * Tears the session down when the handshake did not complete. A plain return leaves the socket
     * open: UI shows "connected + buffering" waiting for a stream that will never come, with no
     * reconnect. Routing through onError takes the same path as a disconnect (auto-reconnect plus a
     * readable reason), so the user at least learns what happened.
     */
    private fun failHandshake(gen: Int, reason: String) {
        if (!isCurrentAttempt(gen)) {
            Log.d(tag, "ignoring handshake failure of a superseded attempt: $reason")
            return
        }
        Log.w(tag, "handshake failed: $reason")
        val callback = _callback
        // stop() cancels the callback's own scope, so callback.launch would be cancelled before
        // onError ever runs (and auto-reconnect would never happen). Post via an independent scope.
        stop()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { callback?.onError(reason, null) }
        }
    }

    fun stop() {
        Log.d(tag, "stop")
        // Invalidate the current attempt first: any cleanup it still runs on IO (cancelled connect
        // or a late handshake failure) sees a stale generation and leaves the next attempt alone.
        _attemptGen.incrementAndGet()
        _ready = false
        // Cancelling a pending request wakes its waiter with a CancellationException instead of
        // leaving startUplink() hanging on a connection that no longer exists.
        while (true) {
            val pending = _uplinkPending.poll() ?: break
            pending.closed = true
            pending.deferred.cancel()
        }
        for (source in _uplinkLanes.keys.toList()) {
            closeLane(_uplinkLanes.remove(source))
        }
        runCatching { _mediaReceiver?.stop() }
        _mediaReceiver = null
        _v2Format = null
        _downlinkTcpSupported = false
        _callback?.scope?.cancel()
        _callback = null
        _scope?.cancel()
        _scope = null
        // The link is gone; "can this link receive" is meaningless now, and keeping it would let the
        // next connection's decision use the previous host.
        _connectedHost = null
        _selectorManager?.close()
        _selectorManager = null
        // Clear the socket references as well as closing them. They used to keep pointing at the
        // closed objects, so stop() twice threw on the second close, and a later start() could read
        // the stale socket through `udpSocket` before rebinding it.
        runCatching { _udpSocket?.close() }
        _udpSocket = null
        runCatching { _tcpSocket?.close() }
        _tcpSocket = null
        // The write channel belongs to this socket; once closed it is unusable, and keeping it would
        // make the next write throw and be misreported as a failed uplink/receive command.
        _tcpWrite = null
    }

    // ---------------------------------------------------------------- uplink

    /**
     * Uplink: requests a channel from the PC. Both lanes can coexist, distinguished by [source]:
     * 0 = phone mic, 1 = phone speaker output; the PC runs two independent sessions so each can bind
     * a different playback device. Transport is decided by host alone, not written into the protocol:
     * `adb reverse` can only forward TCP, so loopback uses TCP and everything else UDP — both ends
     * already know this; having the PC echo it back would only add one more way to disagree.
     *
     * @param channels the channel count actually obtained (1 or 2); the PC parses PCM by it, report honestly.
     * @param source   0 = mic, 1 = playback.
     * @return >0 channel id; <0 refused (-1 connection gone, -2 PC did not answer in time); 0 failed
     *         without a refusal (local socket would not open, connection not ready).
     */
    suspend fun startUplink(channels: Int, source: Int, host: String, port: Int): Int {
        _uplinkLanes[source]?.takeIf { it.id > 0 }?.let { return it.id }
        if (_tcpSocket == null || !_ready) {
            // Not connected yet or handshake still running: a request now would be written into
            // the handshake stream. Callers borrow a client only after its ready callback.
            return 0
        }

        // The request body and the answer must not interleave with the other lane's request, and
        // the control reader pops answers in the order the PC sends them.
        _uplinkStartMutex.withLock {
            val pending = UplinkPending()
            _uplinkPending.add(pending)

            val uplinkPort = port + 2   // must match the server's uplink listener
            val overTcp = isLoopbackHost(host)
            val v2 = negotiatedV2
            val upCodec = if (v2) negotiatedCodec else 0
            // PCM: mono uses 10 ms (960 B), stereo uses 7.5 ms (1440 B, fits one datagram).
            // Opus: always 10 ms.
            val upFrameMsX10 = if (!v2) 100 else if (upCodec == 1) 100 else if (channels == 1) 100 else 75
            val upFlags = if (v2 && upCodec == 1) 0x01 else 0
            // Command word and body must go out in one write: the PC reads channels + source right
            // after the command, and a heartbeat reply slipping between them desyncs the whole
            // control stream (see writeUplinkStart). writeControl reuses the handshake's single write
            // channel and serialises — never openWriteChannel again.
            if (!writeControl {
                    if (v2) it.writeUplinkStartV2(channels, source, 2, upFlags, upFrameMsX10, upCodec)
                    else it.writeUplinkStart(channels, source)
                }) {
                pending.closed = true
                _uplinkPending.remove(pending)
                Log.w(tag, "uplink request could not be sent source=$source")
                return 0
            }

            val answer = try {
                withTimeout(5.seconds) { pending.deferred.await() }
            } catch (t: TimeoutCancellationException) {
                // The PC did not answer in time. Keep the closed marker in the FIFO: a late reply
                // is consumed by it (and ignored) instead of being paired with the next request.
                pending.closed = true
                Log.w(tag, "uplink request timed out source=$source")
                return -2
            } catch (t: CancellationException) {
                // Genuine cancellation (stop() or the caller's scope): drop the entry and let it
                // propagate, so the caller's cancellation handling runs instead of a bogus result.
                pending.closed = true
                _uplinkPending.remove(pending)
                Log.w(tag, "uplink request cancelled source=$source")
                throw t
            }
            if (answer <= 0) {
                // Negative encodes the PC's reason: -reason - 1.
                val reason = -answer - 1
                Log.w(tag, "uplink refused source=$source reason=$reason")
                return if (reason >= 0) -reason - 1 else 0
            }

            val lane = UplinkLane(source).apply {
                id = answer
                this.overTcp = overTcp
                this.host = host
                this.port = uplinkPort
                this.v2 = v2
                this.codec = upCodec
                this.frameMsX10 = upFrameMsX10
            }
            if (!openUplinkTransport(lane)) {
                // Tell the PC to drop the renderer it just created if we cannot actually send.
                // Command word and id written together, reusing the handshake write channel.
                writeControl { it.writeCMDWithInt(CMD.CMD_UPLINK_STOP, answer) }
                return 0
            }

            // Resident send coroutine: the send thread only posts to the queue, this writes in order.
            // See UplinkLane.outbox. Queue of 8: absorbs one GC/scheduling hiccup without perceptible
            // added delay (8 × 7.6 ms ≈ 60 ms).
            lane.outbox = kotlinx.coroutines.channels.Channel(8)
            scope.launch {
                val out = lane.outbox ?: return@launch
                for (packet in out) {
                    if (!rawSendUplink(lane, packet)) {
                        // Consecutive failures are the upper layer's stats problem; drop this packet and keep reading.
                        Log.w(tag, "uplink packet dropped source=$source")
                    }
                }
            }

            _uplinkLanes[source] = lane
            Log.i(tag, "uplink ready source=$source id=$answer over ${if (overTcp) "TCP" else "UDP"} port=$uplinkPort v2=$v2 codec=$upCodec frameMsX10=$upFrameMsX10")
            return answer
        }
    }

    /**
     * Toggles the audio stream without touching the connection. Nothing is rebuilt phone-side:
     * connection, format negotiation and playback id all stay; only the PC decides whether to push.
     * With receiving off the PC skips this lane while heartbeats continue, so the connect button
     * stays "connected". Uses the same lock as uplink requests: the PC reads channels + source right
     * after `cmd_uplink_start`, and a 4-byte command in between would be read as channels, desyncing
     * the whole control stream.
     */
    suspend fun setReceiving(receiving: Boolean) {
        _wantedReceiving = receiving
        if (_tcpSocket == null) {
            // Connection not up yet. Remember the intent; connect() re-sends it after the handshake.
            return
        }
        _uplinkStartMutex.withLock {
            if (_tcpSocket == null) {
                return@withLock
            }
            // Two rapid taps queue two coroutines and scheduling does not guarantee open-before-close.
            // If the intent has changed by the time the lock is held, this command is stale: drop it,
            // else the PC gets "off" then "on" — the opposite of what the switch finally shows.
            if (_wantedReceiving != receiving) {
                return@withLock
            }
            // Reuse the handshake write channel (never openWriteChannel again; see _tcpWrite).
            writeControl { it.writeCMD(if (receiving) CMD.CMD_PLAY else CMD.CMD_PAUSE) }
            // Re-opening receiving requires re-registering the UDP endpoint. The PC keeps the peer's
            // udp_peer for the session but does not re-learn the address on a toggle; the phone's UDP
            // socket is the same one, so it usually still works. The case that actually needs a
            // resend is "the registration packet was once lost": registered was already true and the
            // resend loop exited, so re-opening would never receive. Reset the flag here to re-run
            // the read loop's resend logic (it stops again on the first packet).
            if (receiving) {
                rearmRegistration()
                // v2 UDP receiver: send the playback registration immediately instead of waiting
                // for its standby resend interval, so audio starts right away when receive is on.
                _mediaReceiver?.requestRegister()
            }
        }
    }

    /** Non-suspending variant for direct UI-thread calls: launches one coroutine and returns. */
    fun setReceivingAsync(receiving: Boolean) {
        val scope = _scope ?: run {
            // Not even a scope yet: record the intent at least; the handshake re-sends it.
            _wantedReceiving = receiving
            return
        }
        scope.launch { setReceiving(receiving) }
    }

    /** Desired state; re-sent once after the handshake once the socket is writable. */
    @Volatile
    private var _wantedReceiving = false

    /**
     * Whether the downlink UDP endpoint is registered (a first audio packet has arrived). The PC
     * learns our UDP source address from that first 4-byte registration datagram; send it once and
     * one lost packet means permanent silence, so the read loop resends every 200 ms while this is
     * false. setReceiving(true) resets it so a receive off→on toggle re-registers too.
     */
    private val udpRegistered = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Wakes the registration ticker. Conflated: two re-arms before it runs are the same as one,
     * and the token survives if the ticker is between its state check and `receive()`.
     */
    private val registrationWake =
        kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** Re-arms the resend loop (on the next setReceiving(true)). */
    private fun rearmRegistration() {
        udpRegistered.set(false)
        registrationWake.trySend(Unit)
    }

    /**
     * Whether this link can receive downlink audio at all. Downlink audio is raw-PCM UDP datagrams
     * (see broadcast_audio_data and its UDP read loop), while `adb reverse` only forwards
     * `tcp:` / `localabstract:` / `localreserved:` / `localfilesystem:` — no UDP. On a loopback
     * connection the phone's UDP packets only ever loop back to itself; the PC never receives them,
     * so "receive" cannot work on such a link and the UI must say so instead of staying silent.
     */
    val isUdpUnreachable: Boolean
        get() = _connectedHost?.let { isLoopbackHost(it) && !downlinkTcpSupported } ?: false

    /** Host of the most recent connection; null = never connected. */
    @Volatile
    private var _connectedHost: String? = null

    /**
     * Clears the "please push audio" intent without sending anything. On disconnect AudioPlayer
     * folds the receive state to off, but if the intent lingered here the next connect would resend
     * cmd_play right after the handshake — UI showing "not receiving" while sound starts playing.
     * Must NOT be cleared in stop(): handleSetPlayWhenReady(true) runs stop() then start(), which
     * would also wipe the receive intent the user just chose.
     */
    fun resetReceivingIntent() {
        _wantedReceiving = false
    }

    /** Stops one uplink lane. Touches neither the other lane, nor the TCP control connection, nor playback. */
    suspend fun stopUplink(source: Int) {
        // Same lock as startUplink: both write on the control connection, and a stop that lands in
        // the middle of another lane's start request would desynchronise the PC's command reader.
        _uplinkStartMutex.withLock {
            val lane = _uplinkLanes.remove(source) ?: return@withLock
            // closeLane() zeroes lane.id, so remember the wire id first: checking it afterwards
            // always saw 0 and the PC only cleaned the lane up after its 3 s uplink timeout.
            val id = lane.id
            closeLane(lane)
            if (id > 0 && _tcpSocket != null) {
                // Command word and id written together, reusing the handshake write channel.
                writeControl { it.writeCMDWithInt(CMD.CMD_UPLINK_STOP, id) }
            }
        }
    }

    private fun closeLane(lane: UplinkLane?) {
        if (lane == null) {
            return
        }
        lane.id = 0
        // Close the queue first: the resident send coroutine exits on it, else it hangs waiting for packets.
        runCatching { lane.outbox?.close() }
        lane.outbox = null
        runCatching { lane.write?.cancel(CancellationException("uplink stopped")) }
        lane.write = null
        runCatching { lane.datagram?.close() }
        lane.datagram = null
        runCatching { lane.socket?.close() }
        lane.socket = null
        lane.target = null
    }

    /**
     * Binds the downlink UDP, best-effort enlarging the receive buffer. Why enlarge: default
     * SO_RCVBUF is 64-128 KB on most ROMs while 48 kHz/stereo/16-bit runs ~192 KB/s — under half a
     * second; delay the read loop by a GC pause or a scheduling blip and the kernel drops datagrams
     * (random clicks or brief dropouts, easily misread as a bad network). Why the step-down retry:
     * oversized `receiveBufferSize` values are rejected on some ROMs/old kernels, and a throw would
     * kill the whole connection setup — so walk from 1 MB down to 128 KB and take the first tier
     * that binds. Only if every tier fails does the exception propagate: then UDP genuinely cannot
     * open, a real error.
     */
    private suspend fun bindDownlinkUdp(localAddress: java.net.InetAddress?): BoundDatagramSocket {
        // Fall back to the wildcard address if the TCP local address is unavailable (theoretically
        // impossible) — better than failing the whole connection. Use hostAddress (resolved literal
        // IP), not hostName: the latter can trigger a reverse DNS lookup in some implementations.
        val hostLiteral = localAddress?.hostAddress ?: "0.0.0.0"
        var lastError: Throwable? = null
        for (buffer in UDP_RECEIVE_BUFFER_STEPS) {
            try {
                val socket = aSocket(selectorManager).udp()
                    .bind(InetSocketAddress(hostLiteral, 0)) {
                        receiveBufferSize = buffer
                    }
                val localPort =
                    (socket.localAddress as? io.ktor.network.sockets.InetSocketAddress)?.port
                Log.i(
                    tag,
                    "downlink udp bound, receiveBufferSize=$buffer localPort=$localPort"
                )
                return socket
            } catch (t: Throwable) {
                lastError = t
                Log.w(tag, "udp bind with receiveBufferSize=$buffer failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        throw lastError ?: IllegalStateException("udp bind failed")
    }

    /**
     * Sends the 24-byte v2 CMD_STATS_REPORT (called about once per second by the sink thread).
     * Fire-and-forget: non-suspending, one short control write on the IO pool.
     */
    fun sendStatsReport(stats: IntArray) {
        if (!negotiatedV2) {
            return
        }
        val sc = _scope ?: return
        sc.launch(Dispatchers.IO) {
            runCatching {
                writeControl { it.writeStatsReport(stats) }
            }
        }
    }

    /** Posts one PCM packet. **Non-suspending**, callable directly from a plain thread.
     *
     * False = the packet did not enqueue (channel closed / full). The sender counts the drop but
     * never blocks: blocking the capture thread fills the mic driver's buffer and turns every later
     * packet into latency.
     */
    fun sendUplink(source: Int, packet: ByteArray): Boolean {
        val lane = _uplinkLanes[source] ?: return false
        if (lane.id == 0) {
            return false
        }
        val out = lane.outbox ?: return false
        // Queue full: drop the oldest so the newest audio wins — same policy as UplinkSender's queue.
        val queued = out.trySend(packet)
        if (queued.isSuccess) {
            return true
        }
        runCatching { out.tryReceive() }
        return out.trySend(packet).isSuccess
    }

    /** Actually writes one packet to the socket. Called only by the resident send coroutine. */
    private suspend fun rawSendUplink(lane: UplinkLane, packet: ByteArray): Boolean {
        return try {
            if (lane.overTcp) {
                val ch = lane.write ?: return false
                // Length prefix and payload in one packet, so a partial write cannot leave the
                // reader waiting for the rest of a frame header.
                ch.writeShortLEWith(packet)
            } else {
                // Reuse the target address object; the old per-packet `InetSocketAddress(...)` was a
                // few hundred short-lived objects per second (~130/s mono, ~260/s stereo).
                val target = lane.target
                    ?: InetSocketAddress(lane.host, lane.port).also { lane.target = it }
                // Sending the registration only once means one lost packet silences the whole lane
                // forever: the PC knows our address only from that 4-byte datagram and drops audio
                // until it arrives. Re-registration is idempotent on the PC (and only accepts
                // refreshes from the same source address), so resend while sending — see
                // UPLINK_REGISTRATION_RESEND_NS.
                val now = System.nanoTime()
                if (now - lane.lastRegistrationNs >= UPLINK_REGISTRATION_RESEND_NS) {
                    val registration = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(lane.id).array()
                    lane.datagram?.send(
                        Datagram(
                            kotlinx.io.Buffer().apply { write(registration) },
                            target
                        )
                    )
                    lane.lastRegistrationNs = now
                }
                lane.datagram?.send(
                    Datagram(
                        kotlinx.io.Buffer().apply { write(packet) },
                        target
                    )
                )
            }
            true
        } catch (t: Throwable) {
            Log.w(tag, "sendUplink source=${lane.source} failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * Opens the media transport for one lane.
     *
     * UDP: the first datagram is the 4-byte id, which registers our address on the PC.
     * TCP: the id is written first, then length-prefixed PCM frames.
     */
    private suspend fun openUplinkTransport(lane: UplinkLane): Boolean {
        return try {
            if (lane.overTcp) {
                // Loopback only (adb reverse): a filtered port would otherwise hang the connect
                // forever while startUplink holds _uplinkStartMutex, blocking the other lane too.
                val socket = withTimeout(3.seconds) {
                    aSocket(selectorManager).tcp().connect(lane.host, lane.port)
                }
                lane.socket = socket
                val ch = socket.openWriteChannel()
                lane.write = ch
                ch.writeIntLEPayload(lane.id)
                ch.flush()
                true
            } else {
                // Bind to 0.0.0.0: the playback socket binds to the TCP local address, which under
                // adb reverse is 127.0.0.1 — a UDP socket bound there can never reach the PC.
                val datagram = bindUplinkUdp()
                lane.datagram = datagram
                val registration = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(lane.id).array()
                datagram.send(
                    Datagram(
                        kotlinx.io.Buffer().apply { write(registration) },
                        InetSocketAddress(lane.host, lane.port)
                    )
                )
                lane.lastRegistrationNs = System.nanoTime()
                true
            }
        } catch (t: Throwable) {
            Log.w(tag, "uplink transport failed source=${lane.source}: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * Binds the uplink UDP send socket, enlarging the send buffer where possible; fall back to the
     * system default when refused. Bound to 0.0.0.0: the downlink socket binds the TCP local address,
     * which under adb reverse is 127.0.0.1 — UDP sent from there never reaches the PC.
     */
    private suspend fun bindUplinkUdp(): BoundDatagramSocket {
        for (buffer in UDP_SEND_BUFFER_STEPS) {
            try {
                return aSocket(selectorManager).udp().bind(InetSocketAddress("0.0.0.0", 0)) {
                    sendBufferSize = buffer
                }
            } catch (t: Throwable) {
                Log.w(tag, "uplink udp bind with sendBufferSize=$buffer failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        // Last tier: no buffer specified, let the system decide.
        return aSocket(selectorManager).udp().bind(InetSocketAddress("0.0.0.0", 0))
    }

    private fun isLoopbackHost(host: String): Boolean {
        val h = host.trim().lowercase()
        return h == "localhost" || h == "::1" || h == "127.0.0.1" || h.startsWith("127.")
    }
}