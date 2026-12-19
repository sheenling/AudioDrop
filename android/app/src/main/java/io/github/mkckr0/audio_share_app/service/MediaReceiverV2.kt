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
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector

/**
 * v2 downlink receiver. One dedicated thread reads raw UDP datagrams or length-prefixed TCP
 * frames, validates the 14-byte header and hands the payload to the sink's jitter buffer. It never
 * touches an AudioTrack.
 *
 * UDP: binds an ephemeral port on the same local IP as the control TCP socket and accepts only
 * datagrams whose source port is the PC server port.
 * TCP (adb reverse / loopback): connects to host:port+1, writes the u32 playback id, then reads
 * [u16 len][frame] until EOF.
 */
class MediaReceiverV2(
    private val host: String,
    private val port: Int,
    private val tcpPort: Int,
    private val playbackId: Int,
    private val useTcp: Boolean,
    private val bindAddress: String?,
    private val onFrame: (payload: ByteArray, offset: Int, length: Int, header: FrameHeader) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val tag = "MediaReceiverV2"

    @Volatile
    private var running = false
    private var thread: Thread? = null
    private var channel: DatagramChannel? = null
    private var socket: Socket? = null
    @Volatile
    private var selector: Selector? = null
    @Volatile
    private var registerRequested = true
    /** True once a valid UDP frame arrived: the registration loop then stops resending. */
    @Volatile
    private var registered = false

    fun start() {
        if (running) {
            return
        }
        registered = false
        registerRequested = true
        running = true
        thread = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
            try {
                if (useTcp) {
                    tcpLoop()
                } else {
                    udpLoop()
                }
            } catch (t: Throwable) {
                if (running) {
                    Log.w(tag, "receiver stopped: ${t.javaClass.simpleName}: ${t.message}")
                    onError(t.message ?: t.javaClass.simpleName)
                }
            }
        }, "audiodrop-rx-v2").apply { start() }
    }

    /**
     * Asks the UDP receiver to (re)send the 4-byte playback registration now and for the next
     * few seconds. Called when receiving is switched on so the PC learns/refreshes the endpoint
     * immediately instead of waiting for the slow standby resend interval.
     */
    fun requestRegister() {
        // A finished registration (registered == true) used to ignore this request, so re-enabling
        // receive on the same receiver never sent a fresh registration datagram. Clear the flag so
        // the loop enters the resend/burst branch again immediately.
        registered = false
        registerRequested = true
        runCatching { selector?.wakeup() }
    }

    fun stop() {
        running = false
        registered = false
        runCatching { selector?.wakeup() }
        runCatching { channel?.close() }
        runCatching { socket?.close() }
        channel = null
        socket = null
        thread?.let { t ->
            runCatching { t.join(500) }
        }
        thread = null
    }

    private fun udpLoop() {
        val ch = DatagramChannel.open()
        channel = ch
        var sel: Selector? = null
        try {
            ch.configureBlocking(false)
            ch.bind(InetSocketAddress(bindAddress ?: "0.0.0.0", 0))
            if (!running) {
                return
            }
            val bufferSteps = intArrayOf(1 shl 20, 512 shl 10, 256 shl 10, 128 shl 10)
            for (buf in bufferSteps) {
                try {
                    ch.setOption(StandardSocketOptions.SO_RCVBUF, buf)
                    Log.i(tag, "udp v2 bound receiveBufferSize=$buf local=${ch.localAddress}")
                    break
                } catch (t: Throwable) {
                    Log.w(tag, "udp v2 SO_RCVBUF=$buf refused: ${t.message}")
                }
            }
            // The PC only learns a playback peer's UDP endpoint from the 4-byte playback-id
            // registration datagram sent to its base port (the same registration the v1 receive loop
            // sends). Without it info->udp_peer stays empty and the PC silently sends no v2 UDP
            // frames (Wi-Fi playback would connect and stay silent). Send it from this bound channel
            // so the source address:port the PC stores is exactly this receiver's socket, and repeat
            // until the first valid frame arrives because one lost registration would otherwise
            // silence the session until reconnect.
            val peer = InetSocketAddress(host, port)
            val regBytes = ByteArray(4)
            FrameCodec.putIntLE(regBytes, 0, playbackId)
            var lastRegNs = 0L
            var burstUntilNs = 0L
            val s = Selector.open()
            sel = s
            selector = s
            ch.register(s, SelectionKey.OP_READ)
            val direct = ByteBuffer.allocateDirect(2048).order(ByteOrder.LITTLE_ENDIAN)
            val rx = ByteArray(2048)
            while (running) {
                var nowNs = System.nanoTime()
                if (registered) {
                    registerRequested = false
                } else {
                    if (registerRequested) {
                        // New request (startup or receive switched on): resend aggressively for a
                        // few seconds against packet loss, then fall back to a slow keepalive.
                        registerRequested = false
                        burstUntilNs = nowNs + 3_000_000_000L
                        lastRegNs = 0L
                    }
                    val intervalNs = if (nowNs < burstUntilNs) 200_000_000L else 2_000_000_000L
                    if (lastRegNs == 0L || nowNs - lastRegNs >= intervalNs) {
                        lastRegNs = nowNs
                        runCatching { ch.send(ByteBuffer.wrap(regBytes), peer) }
                    }
                }
                // Before registration sleep only until the next resend is due (plus wakeup on
                // request/stop); once frames flow, block until a datagram arrives or stop()
                // closes the channel, so playback costs no idle wakeups.
                val waitMs = if (registered) {
                    0L
                } else {
                    val intervalNs = if (nowNs < burstUntilNs) 200_000_000L else 2_000_000_000L
                    val remainNs = lastRegNs + intervalNs - System.nanoTime()
                    if (remainNs <= 0L) 0L else ((remainNs + 999_999L) / 1_000_000L).coerceAtMost(2_000L)
                }
                val ready = if (registered) s.select() else s.select(waitMs)
                if (!running) {
                    break
                }
                if (ready <= 0) {
                    continue
                }
                s.selectedKeys().clear()
                while (running) {
                    direct.clear()
                    val from = ch.receive(direct)
                    if (from == null) {
                        break
                    }
                    if (from !is InetSocketAddress || from.port != port) {
                        continue // only the PC media socket; stray datagrams are ignored
                    }
                    val n = direct.position()
                    if (n <= 0) {
                        continue
                    }
                    direct.flip()
                    direct.get(rx, 0, n)
                    val header = FrameCodec.parse(rx, 0, n) ?: continue
                    registered = true
                    onFrame(rx, FrameCodec.HEADER_SIZE, header.payloadLen, header)
                }
            }
        } finally {
            // Close the locally created channel/selector on every exit path: a bind failure used to
            // leak the channel, and a stop() race could leave stop() holding stale references.
            if (selector === sel) selector = null
            if (channel === ch) channel = null
            runCatching { ch.close() }
            sel?.let { runCatching { it.close() } }
        }
    }

    private fun tcpLoop() {
        val sock = Socket()
        socket = sock
        try {
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(host, tcpPort), 3000)
            if (!running) {
                return
            }
            val out = sock.getOutputStream()
            val idBytes = ByteArray(4)
            FrameCodec.putIntLE(idBytes, 0, playbackId)
            out.write(idBytes)
            out.flush()
            val input = BufferedInputStream(sock.getInputStream(), 8192)
            val lenBytes = ByteArray(2)
            val frame = ByteArray(FrameCodec.MAX_DATAGRAM)
            Log.i(tag, "tcp v2 downlink connected $host:$tcpPort id=$playbackId")
            while (running) {
                if (!readFully(input, lenBytes, 2)) {
                    break
                }
                val len = FrameCodec.getShortLE(lenBytes, 0)
                if (len < FrameCodec.HEADER_SIZE || len > FrameCodec.MAX_DATAGRAM) {
                    throw IOException("bad tcp frame length $len")
                }
                if (!readFully(input, frame, len)) {
                    break
                }
                val header = FrameCodec.parse(frame, 0, len) ?: continue
                onFrame(frame, FrameCodec.HEADER_SIZE, header.payloadLen, header)
            }
            if (running) {
                throw IOException("tcp downlink closed")
            }
        } finally {
            if (socket === sock) socket = null
            runCatching { sock.close() }
        }
    }

    private fun readFully(input: java.io.InputStream, dst: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = input.read(dst, off, len - off)
            if (n < 0) {
                return false
            }
            off += n
        }
        return true
    }
}
