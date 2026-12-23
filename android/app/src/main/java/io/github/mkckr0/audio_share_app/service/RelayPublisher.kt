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

import android.media.AudioRecord
import android.os.Process
import android.util.Log
import io.github.mkckr0.audio_share_app.audio.MicCapture
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cloud publishing lane: captures 48 kHz / 16-bit PCM from an already-opened [AudioRecord]
 * (microphone via [MicCapture] or device audio via [PlaybackCapture]), encodes 10 ms Opus frames
 * (480 samples per channel) with the existing [OpusCodec.Encoder] and hands complete 14-byte-header
 * v2 frames to [send] (the relay client wraps them into MEDIA frames with the PUBLISH_OK stream id).
 *
 * Bitrates follow the LAN uplink: mono 48 kbps, stereo 160 kbps. The first frame carries the v2
 * reset flag and always sets the Opus flag (bit 3); seq increments per frame and timestamp
 * increments by 480 samples. [record] and the encoder are released in the capture thread's
 * finally block, so [stop] can never close native resources under a running read/encode.
 */
class RelayPublisher(
    private val record: AudioRecord,
    private val channels: Int,
    private val streamId: Int,
    private val sourceKind: String,
    private val send: (streamId: Int, frame14: ByteArray) -> Boolean,
    private val onStopped: (reason: String?) -> Unit,
) {
    private val tag = "RelayPublisher"
    private val blockAlign = channels * 2
    private val frameFrames = FRAME_SAMPLES
    private val frameBytes = frameFrames * blockAlign

    @Volatile
    private var running = false
    private var encoder: OpusCodec.Encoder? = null
    private var thread: Thread? = null
    private val started = AtomicBoolean(false)

    @Volatile
    var sentFrames: Long = 0
        private set

    @Volatile
    var sentBytes: Long = 0
        private set

    @Volatile
    var encodeErrors: Long = 0
        private set

    /**
     * Set in the capture thread's finally block BEFORE [onStopped] runs. The service registers the
     * publisher before calling [start] and checks this flag before reporting it as live, so a
     * publisher whose `startRecording()` threw immediately can never be shown as publishing.
     */
    @Volatile
    var finished: Boolean = false
        private set

    /** Why the capture thread exited on its own (null = normal stop / still running). */
    @Volatile
    var stopReason: String? = null
        private set

    val bitrateBps: Int get() = bitrateFor(channels)

    /**
     * Opens the Opus encoder and starts the capture thread. Returns false when Opus is unavailable
     * or the encoder cannot be created; the caller still owns [record] in that case.
     */
    fun start(): Boolean {
        if (started.get()) return true
        if (!OpusCodec.isAvailable()) {
            Log.e(tag, "Opus unavailable")
            return false
        }
        val enc = runCatching { OpusCodec.Encoder(SAMPLE_RATE, channels, bitrateBps) }.getOrNull()
        if (enc == null) {
            Log.e(tag, "Opus encoder create failed")
            return false
        }
        encoder = enc
        running = true
        started.set(true)
        val t = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            captureLoop(enc)
        }, "relay-publish")
        thread = t
        t.start()
        return true
    }

    /** Requests stop and waits briefly; the capture thread itself releases the record/encoder. */
    fun stop() {
        running = false
        runCatching { record.stop() }
        val t = thread
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(1000) }
        }
    }

    private fun captureLoop(enc: OpusCodec.Encoder) {
        val carry = ByteArray(frameBytes * 2 + 4096)
        var carryLen = 0
        val readBuf = ByteArray(frameBytes)
        val pcm = ShortArray(frameFrames * channels)
        val opusOut = ByteArray(1400)
        var seq = 0
        var ts = 0
        var first = true
        var consecutiveFail = 0
        var stopReason: String? = null
        try {
            try {
                record.startRecording()
            } catch (t: Throwable) {
                stopReason = "capture start failed: ${t.javaClass.simpleName}"
                return
            }
            if (sourceKind == SOURCE_MIC) {
                runCatching { MicCapture.readRoutedDevice(record) }
            }
            while (running) {
                val n = try {
                    record.read(readBuf, 0, readBuf.size, AudioRecord.READ_BLOCKING)
                } catch (t: Throwable) {
                    if (running) stopReason = "capture read failed: ${t.javaClass.simpleName}"
                    break
                }
                if (n < 0) {
                    if (running) stopReason = "capture read error $n"
                    break
                }
                if (n == 0) continue
                val aligned = n - (n % blockAlign)
                if (aligned <= 0) continue
                if (carryLen + aligned > carry.size) carryLen = 0 // should never happen at <= 2 frames
                System.arraycopy(readBuf, 0, carry, carryLen, aligned)
                carryLen += aligned

                var lost = false
                while (carryLen >= frameBytes && running && !lost) {
                    var si = 0
                    val samples = frameFrames * channels
                    for (i in 0 until samples) {
                        pcm[i] = ((carry[si].toInt() and 0xFF) or (carry[si + 1].toInt() shl 8)).toShort()
                        si += 2
                    }
                    val encLen = enc.encode(pcm, frameFrames, opusOut)
                    if (encLen <= 0) {
                        encodeErrors++
                    } else {
                        // 14-byte v2 header: magic, version 2, flags (Opus + reset on first frame),
                        // seq, timestamp (samples), payload_len, then the Opus payload.
                        val flags = FrameCodec.FLAG_OPUS or (if (first) FrameCodec.FLAG_RESET else 0)
                        val frame = ByteArray(FrameCodec.HEADER_SIZE + encLen)
                        FrameCodec.writeHeader(frame, 0, seq, ts, flags, encLen)
                        System.arraycopy(opusOut, 0, frame, FrameCodec.HEADER_SIZE, encLen)
                        if (send(streamId, frame)) {
                            consecutiveFail = 0
                            sentFrames++
                            sentBytes += frame.size.toLong()
                        } else {
                            consecutiveFail++
                            if (consecutiveFail >= MAX_CONSECUTIVE_SEND_FAILURES) {
                                stopReason = "link lost"
                                lost = true
                            }
                        }
                        seq++
                        ts += frameFrames
                        first = false
                    }
                    System.arraycopy(carry, frameBytes, carry, 0, carryLen - frameBytes)
                    carryLen -= frameBytes
                }
                if (lost) break
            }
        } finally {
            running = false
            this.stopReason = stopReason
            // Publish the terminal state before notifying: the service checks `finished` under
            // its publish lock to decide whether reporting success is still valid.
            finished = true
            runCatching { record.stop() }
            // Release on the thread that used them: no native use-after-free possible.
            runCatching { MicCapture.onRecordReleased(record) }
            runCatching { record.release() }
            runCatching { enc.close() }
            encoder = null
            runCatching { onStopped(stopReason) }
        }
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val FRAME_SAMPLES = 480 // 10 ms at 48 kHz
        const val FRAME_MS = 10
        const val SOURCE_MIC = "mic"
        const val SOURCE_DEVICE = "device"

        /** Seconds per channel bitrate: mono 48 kbps, stereo 160 kbps (same as the LAN uplink). */
        fun bitrateFor(channels: Int): Int = if (channels == 1) 48_000 else 160_000

        private const val MAX_CONSECUTIVE_SEND_FAILURES = 25
    }
}
