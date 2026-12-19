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
import android.media.AudioRecord
import android.util.Log
import io.github.mkckr0.audio_share_app.audio.MicCapture
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** One way to put a PCM block on the wire. UDP for Wi-Fi, TCP when `adb reverse` is in use. */
interface PacketSender {
    /** @return false when the packet could not be sent (socket gone, buffer full). */
    fun send(packet: ByteArray): Boolean
    fun close()
}

/**
 * Sender for phone microphone / phone output → PC.
 *
 * v2: AudioRecord blocks in READ_BLOCKING and may return short reads. Bytes accumulate in a carry
 * until one whole frame is available, then a 14-byte PCM v2 header is written (seq/timestamp per
 * lane) and the frame is queued. Mono PCM uses 10 ms (960 B), stereo 7.5 ms (1440 B), Opus 10 ms.
 * v1 (old PC) keeps bare PCM 1464 B packets, but also uses the carry so short reads can never
 * desynchronise `nBlockAlign`.
 *
 * No DSP, no resampling, no jitter buffer on the phone — the PC absorbs jitter and runs PLC.
 */
class UplinkSender(
    private val record: AudioRecord,
    private val channels: Int,
    private val sender: PacketSender,
    private val onStats: (sentBytes: Long, droppedFrames: Long, queuedMs: Int) -> Unit,
    private val onStopped: (() -> Unit)? = null,
    /** Capture-side failure (startRecording threw, read threw or returned < 0). */
    private val onFailed: ((String) -> Unit)? = null,
    private val onRoutedDevice: ((String?) -> Unit)? = null,
    private val v2: Boolean = false,
    private val codec: Int = 0,
    private val frameMsX10: Int = 100,
) {

    private val tag = "UplinkSender"

    private val blockAlign = channels * 2

    /** v1: 1464 = 1492 − 20(IP) − 8(UDP), frame-aligned. v2: fixed frame in bytes. */
    private val frameBytes: Int
    private val frameFrames: Int
    private val frameMs: Double

    init {
        if (v2) {
            frameFrames = when {
                codec == 1 -> 480 // Opus is always 10 ms
                frameMsX10 == 100 -> 480
                frameMsX10 == 50 -> 240
                else -> 360
            }
            frameBytes = frameFrames * blockAlign
            frameMs = frameFrames * 1000.0 / 48000.0
        } else {
            frameBytes = (1464 / blockAlign) * blockAlign
            frameFrames = frameBytes / blockAlign
            frameMs = frameBytes * 1000.0 / (channels * 2 * MicCapture.SAMPLE_RATE)
        }
    }

    /**
     * Queuing time (ms) before the last successful send — the phone side's only latency metric.
     */
    @Volatile
    var queuedMs: Int = 0
        private set

    private var captureThread: Thread? = null
    private var sendThread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    var isRunning: Boolean = false
        private set

    /**
     * Serializes teardown and worker exit. Resources are released only after BOTH workers have
     * exited: releasing an AudioRecord while the capture thread is still in read(), or closing the
     * native Opus encoder while it is inside encode(), is a native use-after-free. A 500 ms join
     * timeout is not a safety guarantee, so teardown never forces a release after a timeout.
     */
    private val teardownLock = Any()
    private var teardownRequested = false
    private var cleanupDone = false
    /** Workers still running (capture + send); cleanup waits until this reaches 0. */
    private var activeWorkers = 0

    private val sentBytes = AtomicLong(0)
    private val droppedFrames = AtomicLong(0)

    /** 4 frames ≈ 30–40 ms: absorbs a scheduling blip without adding perceptible latency. */
    private val queue = ArrayBlockingQueue<ByteArray>(4)

    @Volatile
    private var opusEncoder: OpusCodec.Encoder? = null
    private var seq = 0
    private var ts = 0
    private var firstFrame = true

    fun start(): Boolean = synchronized(teardownLock) {
        if (running) {
            return true
        }
        if (teardownRequested) {
            return false
        }
        if (v2 && codec == 1) {
            if (!OpusCodec.isAvailable()) {
                Log.e(tag, "Opus requested but libaudiodrop_opus is unavailable")
                return false
            }
            opusEncoder = runCatching { OpusCodec.Encoder(48000, channels, if (channels == 1) 48000 else 160000) }
                .onFailure { Log.e(tag, "opus encoder create failed: ${it.message}") }
                .getOrNull()
            if (opusEncoder == null) {
                return false
            }
        }
        running = true
        isRunning = true
        activeWorkers = 2
        queue.clear()
        sentBytes.set(0)
        droppedFrames.set(0)
        seq = 0
        ts = 0
        firstFrame = true

        captureThread = Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            }
            try {
                captureLoop()
            } finally {
                workerExited()
            }
        }, "uplink-capture").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        sendThread = Thread({
            try {
                sendLoop()
            } finally {
                workerExited()
            }
        }, "uplink-send").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
        return true
    }

    fun stop() {
        // Idempotent: a worker thread may already have requested teardown (link lost or capture
        // failure) before the controller calls stop().
        requestTeardown()
    }

    /**
     * Requests teardown and unblocks both workers. Resources are not released here: the last
     * worker to exit runs [finishTeardownIfReady], so nothing is released while still in use.
     *
     * @return true when this call initiated the teardown (used by capture failures to tell a real
     *   failure apart from a user stop that already won the race).
     */
    private fun requestTeardown(): Boolean {
        val first: Boolean
        synchronized(teardownLock) {
            running = false
            isRunning = false
            first = !teardownRequested
            teardownRequested = true
        }
        if (first) {
            // Unblocks a capture thread stuck in a blocking read, and wakes the sender's poll().
            runCatching { record.stop() }
            val s = sendThread
            if (s != null && s !== Thread.currentThread()) {
                runCatching { s.interrupt() }
            }
        }
        finishTeardownIfReady()
        return first
    }

    /** Called from each worker's `finally`, after its body has completely stopped touching resources. */
    private fun workerExited() {
        synchronized(teardownLock) {
            if (activeWorkers > 0) {
                activeWorkers--
            }
        }
        finishTeardownIfReady()
    }

    /** Releases record/encoder/queue exactly once, and only when teardown was requested and both workers are gone. */
    private fun finishTeardownIfReady() {
        val doCleanup: Boolean
        synchronized(teardownLock) {
            doCleanup = teardownRequested && activeWorkers == 0 && !cleanupDone
            if (doCleanup) {
                cleanupDone = true
            }
        }
        if (!doCleanup) {
            return
        }
        releaseRecord()
        queue.clear()
        runCatching { opusEncoder?.close() }
        opusEncoder = null
    }

    /**
     * Capture-side failure: the lane cannot produce audio any more. Teardown runs before notifying,
     * because the controller's finish(alreadyStopped = true) skips stop().
     */
    private fun fail(reason: String) {
        // A user stop already requested teardown: never report that as a failure.
        if (!requestTeardown()) {
            return
        }
        Log.w(tag, "capture failed: $reason")
        runCatching { onFailed?.invoke(reason) }
    }

    private fun releaseRecord() {
        MicCapture.onRecordReleased(record)
        runCatching { record.release() }
    }

    private fun captureLoop() {
        // carry is at least two frames so a partial read from the driver never desynchronises
        // the stream. Read exactly one frame per blocking call: a 4096-byte read emits 4–5 frames
        // in one burst, and the fifth offer overflows the 4-frame send queue (about 6 drops/s on
        // a 4096-byte min-buffer device, measured on the emulator). One frame per read also
        // removes the extra 40+ ms that waiting for a 4096-byte block used to add.
        val carry = ByteArray(frameBytes * 2 + 4096)
        var carryLen = 0
        val readBuf = ByteArray(frameBytes)
        val opusPcm = if (v2 && codec == 1) ShortArray(frameFrames * channels) else null
        val opusOut = if (v2 && codec == 1) ByteArray(1400) else null
        try {
            record.startRecording()
        } catch (t: Throwable) {
            Log.e(tag, "startRecording failed: ${t.javaClass.simpleName}: ${t.message}")
            // Without this the lane stayed RUNNING with a dead capture thread and the controller
            // never learned about it.
            fail("microphone start failed: ${t.javaClass.simpleName}")
            return
        }
        MicCapture.readRoutedDevice(record)
        runCatching { onRoutedDevice?.invoke(MicCapture.actualDevice) }

        while (running) {
            val n = try {
                record.read(readBuf, 0, readBuf.size, AudioRecord.READ_BLOCKING)
            } catch (t: Throwable) {
                Log.e(tag, "read threw: ${t.javaClass.simpleName}")
                // A throwing/unblocking read during stop() is a normal shutdown, not a failure.
                if (running) fail("microphone read failed: ${t.javaClass.simpleName}")
                return
            }
            if (n < 0) {
                Log.w(tag, "read error $n")
                if (running) fail("microphone read error $n")
                return
            }
            if (n == 0) {
                continue
            }
            val aligned = n - (n % blockAlign)
            if (aligned <= 0) {
                continue
            }
            if (carryLen + aligned > carry.size) {
                // Carry should never overflow at <= 2 frames; drop the unresolvable prefix.
                carryLen = 0
            }
            System.arraycopy(readBuf, 0, carry, carryLen, aligned)
            carryLen += aligned

            while (carryLen >= frameBytes) {
                val packet = buildPacket(carry, frameBytes, opusPcm, opusOut) ?: break
                enqueue(packet)
                System.arraycopy(carry, frameBytes, carry, 0, carryLen - frameBytes)
                carryLen -= frameBytes
            }
        }
        // Stopping: discard an incomplete tail frame.
        runCatching { record.stop() }
        Log.i(tag, "capture stopped")
    }

    /** Builds one v2 frame (header + payload) or one v1 bare-PCM packet from the carry prefix. */
    private fun buildPacket(carry: ByteArray, bytes: Int, opusPcm: ShortArray?, opusOut: ByteArray?): ByteArray? {
        if (!v2) {
            val packet = ByteArray(bytes)
            System.arraycopy(carry, 0, packet, 0, bytes)
            return packet
        }
        var flags = if (firstFrame) FrameCodec.FLAG_RESET else 0
        if (codec == 1) {
            val enc = opusEncoder ?: return null
            val pcm = opusPcm ?: return null
            val out = opusOut ?: return null
            var si = 0
            for (i in 0 until frameFrames * channels) {
                pcm[i] = ((carry[si].toInt() and 0xFF) or (carry[si + 1].toInt() shl 8)).toShort()
                si += 2
            }
            val n = enc.encode(pcm, frameFrames, out)
            if (n <= 0) {
                Log.w(tag, "opus encode failed $n")
                return null
            }
            val packet = ByteArray(FrameCodec.HEADER_SIZE + n)
            FrameCodec.writeHeader(packet, 0, seq, ts, flags or FrameCodec.FLAG_OPUS, n)
            System.arraycopy(out, 0, packet, FrameCodec.HEADER_SIZE, n)
            seq++
            ts += frameFrames
            firstFrame = false
            return packet
        }
        // PCM v2: header + raw 16-bit little-endian stereo/mono payload.
        if (bytes > FrameCodec.MAX_PAYLOAD) {
            Log.e(tag, "uplink frame too large: $bytes")
            return null
        }
        val packet = ByteArray(FrameCodec.HEADER_SIZE + bytes)
        FrameCodec.writeHeader(packet, 0, seq, ts, flags, bytes)
        System.arraycopy(carry, 0, packet, FrameCodec.HEADER_SIZE, bytes)
        seq++
        ts += frameFrames
        firstFrame = false
        return packet
    }

    private fun enqueue(packet: ByteArray) {
        if (!queue.offer(packet)) {
            queue.poll()
            droppedFrames.addAndGet(1)
            queue.offer(packet)
        }
    }

    private fun sendLoop() {
        var lastReport = System.nanoTime()
        var consecutiveFailures = 0

        while (running) {
            val packet = try {
                queue.poll(200, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            }
            if (packet == null) {
                queuedMs = 0
                continue
            }
            val waitedMs = (queue.size * frameMs).toInt()
            queuedMs = waitedMs

            if (sender.send(packet)) {
                consecutiveFailures = 0
                sentBytes.addAndGet(packet.size.toLong())
            } else {
                consecutiveFailures++
                if (consecutiveFailures >= 5) {
                    Log.w(tag, "send failing repeatedly, stopping")
                    // Release AudioRecord/encoder/queue AFTER both workers exit, then notify. The
                    // controller's finish(alreadyStopped = true) skips stop(); if the user stopped
                    // concurrently, requestTeardown returns false and no failure is reported.
                    if (requestTeardown()) {
                        runCatching { onStopped?.invoke() }
                    }
                    break
                }
            }

            val now = System.nanoTime()
            if (now - lastReport >= 1_000_000_000L) {
                lastReport = now
                onStats(sentBytes.get(), droppedFrames.get(), queuedMs)
            }
        }
        onStats(sentBytes.get(), droppedFrames.get(), queuedMs)
        Log.i(tag, "send stopped, sent=${sentBytes.get()} dropped=${droppedFrames.get()}")
    }
}
