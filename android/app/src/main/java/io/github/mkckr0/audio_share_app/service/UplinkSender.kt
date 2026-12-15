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
 * Sender for phone microphone → PC. Three constraints, encoded in the code:
 *
 *  1. Never block the capture thread: it only reads and offers, dropping the oldest when full —
 *     waiting would fill the mic driver's buffer and turn every later packet into latency.
 *  2. Constant packet length: a full packet is read before enqueueing, so the PC's `block_align`
 *     check always passes; fragments would fail the length check and force drops.
 *  3. Fixed stop order: set flag → stop() (interrupts the blocking read) → join → release().
 *     Reversed, it crashes at the native layer.
 *
 * No DSP, no resampling, no jitter buffer — the point of this path is "no processing, low latency".
 */
class UplinkSender(
    private val record: AudioRecord,
    private val channels: Int,
    private val sender: PacketSender,
    private val onStats: (sentBytes: Long, droppedFrames: Long, queuedMs: Int) -> Unit,
    /**
     * Called when the send thread stops on its own (consecutive send failures). Without it the UI
     * would keep showing "running" long after sending actually died.
     */
    private val onStopped: (() -> Unit)? = null,
    /**
     * Called with the real input device read back after recording starts. `setPreferredDevice` is
     * only a request; `getRoutedDevice()` reflects reality and is only meaningful after
     * `startRecording`, so the callback must come from here — reading it right after `start()`
     * returns is too early.
     */
    private val onRoutedDevice: ((String?) -> Unit)? = null,
) {

    private val tag = "UplinkSender"

    private val blockAlign = channels * 2
    /** 1464 = 1492 − 20(IP) − 8(UDP), frame-aligned. mono: 732 frames, stereo: 366 frames. */
    private val frameBytes = (1464 / blockAlign) * blockAlign

    /** How long one packet lasts on the sound-card clock; converts queue depth to milliseconds. */
    private val frameMs = frameBytes * 1000.0 / (channels * 2 * MicCapture.SAMPLE_RATE)

    /**
     * Queuing time (ms) before the last successful send — the phone side's only latency metric: from
     * the capture thread enqueueing a packet to the send thread writing it into the socket. Excludes
     * sound-card buffer, network and PC playback (not under our control); growth means the phone side
     * is piling up — the root of "sound drifting later". Computed from queue length, no timestamp APIs.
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

    private val sentBytes = AtomicLong(0)
    private val droppedFrames = AtomicLong(0)

    private val queue = ArrayBlockingQueue<ByteArray>(3)

    /**
     * Starts the two threads. `record` is opened by the caller (see [MicCapture.open]) so the channel
     * count can be reported to the PC first, and only one AudioRecord exists at a time — two would
     * fight over the exclusive microphone.
     */
    fun start(): Boolean {
        if (running) {
            return true
        }
        running = true
        isRunning = true
        queue.clear()
        sentBytes.set(0)
        droppedFrames.set(0)

        // The capture thread reads the AudioRecord directly; if a normal thread preempts it, the
        // buffer window (only tens of ms of ring buffer) is missed and samples drop (hiss/stutter).
        // Run at the platform's audio thread priority, not Java MAX_PRIORITY whose meaning varies by
        // ROM. Must be set inside the new thread: Process.setThreadPriority affects the caller only.
        captureThread = Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            }
            captureLoop()
        }, "uplink-capture").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        sendThread = Thread({ sendLoop() }, "uplink-send").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
        return true
    }

    /**
     * Stops and releases. Idempotent.
     *
     * The order is fixed — see constraint 3 in the class doc.
     */
    fun stop() {
        if (!running) {
            drainThreads()
            releaseRecord()
            return
        }
        running = false
        isRunning = false
        runCatching { record.stop() }
        drainThreads()
        releaseRecord()
        queue.clear()
    }

    private fun releaseRecord() {
        // Unregister from MicCapture before releasing: while injecting it may still be referenced by setPreferredDevice.
        MicCapture.onRecordReleased(record)
        runCatching { record.release() }
    }

    private fun drainThreads() {
        val c = captureThread
        val s = sendThread
        captureThread = null
        sendThread = null
        if (c != null) {
            runCatching { c.join(500) }
            if (c.isAlive) {
                // The read is stuck in the driver. release() (already queued above or next) makes it
                // return ERROR_DEAD_OBJECT; do not block the caller waiting for it.
                Log.w(tag, "capture thread still alive after 500 ms")
            }
        }
        if (s != null) {
            runCatching { s.join(500) }
        }
    }

    private fun captureLoop() {
        val buf = ByteArray(frameBytes)
        try {
            record.startRecording()
        } catch (t: Throwable) {
            Log.e(tag, "startRecording failed: ${t.javaClass.simpleName}: ${t.message}")
            running = false
            return
        }
        // getRoutedDevice() reflects the real device only after startRecording: setPreferredDevice is
        // just a request the ROM may ignore. Read it back here so the UI shows the actual microphone.
        MicCapture.readRoutedDevice(record)
        runCatching { onRoutedDevice?.invoke(MicCapture.actualDevice) }

        while (running) {
            val n = try {
                record.read(buf, 0, frameBytes, AudioRecord.READ_BLOCKING)
            } catch (t: Throwable) {
                Log.e(tag, "read threw: ${t.javaClass.simpleName}")
                break
            }
            if (n < 0) {
                // A negative value is an error code, not "no data yet". Looping would spin.
                Log.w(tag, "read error $n")
                break
            }
            if (n == 0) {
                continue
            }

            // Whole frames only; a partial frame at the end would misalign the very next packet.
            val usable = n - (n % blockAlign)
            if (usable <= 0) {
                continue
            }
            val packet = if (usable == buf.size) buf.copyOf() else buf.copyOf(usable)

            if (!queue.offer(packet)) {
                // Full: drop the oldest so the newest audio wins. Growing instead would turn a slow
                // link into permanent, unbounded latency.
                queue.poll()
                droppedFrames.addAndGet((usable / blockAlign).toLong())
                queue.offer(packet)
            }
        }

        runCatching { record.stop() }
        Log.i(tag, "capture stopped")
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
                // Empty queue = no backlog. Without resetting, the UI would keep showing the last peak.
                queuedMs = 0
                continue
            }

            // Depth *before* sending = how long this packet waited behind the others. Read it
            // first: after a successful send the queue may already have drained.
            val waitedMs = (queue.size * frameMs).toInt()
            queuedMs = waitedMs

            if (sender.send(packet)) {
                consecutiveFailures = 0
                sentBytes.addAndGet(packet.size.toLong())
            } else {
                consecutiveFailures++
                // Monotonic clock, not a packet counter: a modulo on a running total can skip a
                // whole second when a block size does not divide the period evenly.
                if (consecutiveFailures >= 5) {
                    Log.w(tag, "send failing repeatedly, stopping")
                    running = false
                    // Tell the owner: the switch must not stay on while nothing is being sent.
                    runCatching { onStopped?.invoke() }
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
