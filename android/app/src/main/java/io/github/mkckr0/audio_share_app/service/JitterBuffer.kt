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

/**
 * Phone-side adaptive jitter buffer for the PCM v2 downlink.
 *
 * push() runs on the receiver thread and only copies into an ordered small list; poll() runs on
 * the sink thread and returns the next in-order frame (or null so the caller can generate PLC /
 * silence). Everything is guarded by a single monitor; frames are few (<= maxMs / frameMs).
 */
class JitterBuffer(
    val frameMs: Float,
    targetMs: Int,
    val maxMs: Int = 80,
) {
    data class Frame(val seq: Int, val ts: Int, val flags: Int, val payload: ByteArray, val payloadLen: Int)

    private val lock = Object()
    private val frames = ArrayList<Frame>()
    private var started = false
    private var nextSeq = 0
    private var playAtNs = 0L
    private var nextGapNs = 0L
    private var prevArrivalNs = 0L
    /** Consecutive frames arriving behind nextSeq while no audio is buffered (clock-drift probe). */
    private var emptyLateStreak = 0
    private val frameNs = (frameMs * 1_000_000f).toLong().coerceAtLeast(1_000_000L)

    @Volatile
    var targetMs: Int = targetMs.coerceIn(5, maxMs)

    @Volatile
    var late: Int = 0
        private set

    @Volatile
    var missing: Int = 0
        private set

    @Volatile
    var plc: Int = 0
        private set

    @Volatile
    var dropped: Int = 0
        private set

    /** Smoothed arrival interval deviation in microseconds (diagnostics / stats report). */
    @Volatile
    var jitterUs: Int = 0
        private set

    private val maxFrames: Int
        get() = (maxMs / frameMs).toInt().coerceAtLeast(1)

    /**
     * @return 0 accepted, 1 duplicate/late, -1 dropped (too far ahead / unwindowable).
     */
    fun push(seq: Int, ts: Int, flags: Int, payload: ByteArray, off: Int, len: Int): Int {
        if (len < 0 || off < 0 || off + len > payload.size) {
            return -1
        }
        synchronized(lock) {
            val now = System.nanoTime()
            if ((flags and FrameCodec.FLAG_RESET) != 0) {
                // Stream reset (PC capture restarted or a new downlink attached): drop queued
                // audio and re-anchor on this first frame with a fresh pre-buffer.
                frames.clear()
                started = true
                nextSeq = seq
                playAtNs = now + targetMs * 1_000_000L
                nextGapNs = 0L
                prevArrivalNs = now
                jitterUs = 0
            } else if (!started) {
                started = true
                nextSeq = seq
                playAtNs = now + targetMs * 1_000_000L
                prevArrivalNs = now
            } else {
                if (prevArrivalNs != 0L) {
                    val delta = (now - prevArrivalNs).coerceAtLeast(0L)
                    val devUs = ((delta - frameNs) / 1000L).coerceAtLeast(0L).toInt()
                    jitterUs = ((jitterUs * 15 + devUs) / 16).coerceAtLeast(0)
                    prevArrivalNs = now
                }
                val earlyDiff = FrameCodec.seqDiff(seq, nextSeq)
                if (earlyDiff < 0) {
                    if (now < playAtNs && -earlyDiff <= maxFrames) {
                        // Before playback starts, an earlier seq that arrived slightly out of
                        // order moves the anchor back instead of being thrown away as late.
                        nextSeq = seq
                    } else if (frames.isEmpty()) {
                        // The buffer ran dry: time-based concealment (noteConcealedSlot) advanced
                        // nextSeq on the phone's clock while the PC's sequence ran on its own
                        // clock. After a long outage clock drift can leave the stream a few
                        // frames behind; dropping every future frame forever would be permanent
                        // silence. Require 3 consecutive behind frames (rules out a stray
                        // duplicate/late packet) or a clearly impossible offset, then re-anchor
                        // to the live stream.
                        if (-earlyDiff > maxFrames || ++emptyLateStreak >= 3) {
                            nextSeq = seq
                            nextGapNs = 0L
                            prevArrivalNs = now
                        } else {
                            late++
                            return 1
                        }
                    } else {
                        late++
                        return 1
                    }
                } else {
                    emptyLateStreak = 0
                }
            }
            // A reset frame starts from seq 0, so the first accepted frame must not be treated as
            // behind by a streak carried over from the previous stream.
            if (seq == nextSeq) {
                emptyLateStreak = 0
            }

            val diff = FrameCodec.seqDiff(seq, nextSeq)
            if (diff > maxFrames) {
                if (frames.isEmpty()) {
                    // A long outage or pause leaves nextSeq far behind; no buffered audio is at
                    // risk, so resync to the live stream instead of rejecting every future frame.
                    nextSeq = seq
                    nextGapNs = 0L
                    prevArrivalNs = now
                } else {
                    late++
                    return -1
                }
            }
            for (f in frames) {
                if (f.seq == seq) {
                    return 1
                }
            }
            val copy = ByteArray(len)
            System.arraycopy(payload, off, copy, 0, len)
            val frame = Frame(seq, ts, flags, copy, len)
            var insertAt = frames.size
            for (i in frames.indices) {
                if (FrameCodec.seqDiff(seq, frames[i].seq) < 0) {
                    insertAt = i
                    break
                }
            }
            frames.add(insertAt, frame)
            val cap = maxFrames
            while (frames.size > cap) {
                val droppedFrame = frames.removeAt(0)
                dropped++
                if (droppedFrame.seq == nextSeq) {
                    nextSeq++
                }
            }
            lock.notifyAll()
            return 0
        }
    }

    /** True once the pre-buffer has filled and playback should have started. */
    fun isActive(): Boolean {
        synchronized(lock) {
            return started && System.nanoTime() >= playAtNs
        }
    }

    /** True once a first frame has anchored the stream (before its pre-buffer has elapsed). */
    fun isStarted(): Boolean {
        synchronized(lock) {
            return started
        }
    }

    /**
     * Waits up to [timeoutMs] for the next due frame.
     *
     * Returns the frame when `front.seq == nextSeq`. Returns null when no frame is due (caller
     * decides PLC/silence by time) or when a gap was detected (nextSeq advanced, counters updated).
     */
    fun poll(timeoutMs: Long = 2L): Frame? {
        synchronized(lock) {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            while (true) {
                val now = System.nanoTime()
                if (!started) {
                    val waitNs = deadline - now
                    if (waitNs <= 0) {
                        return null
                    }
                    waitNs(waitNs)
                    continue
                }
                if (now < playAtNs) {
                    val waitNs = minOf(playAtNs - now, deadline - now)
                    if (waitNs <= 0) {
                        return null
                    }
                    waitNs(waitNs)
                    continue
                }
                if (frames.isNotEmpty()) {
                    val front = frames[0]
                    val diff = FrameCodec.seqDiff(front.seq, nextSeq)
                    if (diff == 0) {
                        frames.removeAt(0)
                        nextSeq++
                        nextGapNs = now + frameNs
                        return front
                    } else if (diff > 0) {
                        // Missing frame(s): advance at most one slot per frame period so gaps do
                        // not compress playback time when poll() is called rapidly.
                        if (now < nextGapNs) {
                            val waitNs = minOf(nextGapNs - now, deadline - now)
                            if (waitNs <= 0) {
                                return null
                            }
                            waitNs(waitNs)
                            continue
                        }
                        nextGapNs = now + frameNs
                        nextSeq++
                        missing++
                        plc++
                        return null
                    } else {
                        frames.removeAt(0)
                        continue
                    }
                }
                val waitNs = deadline - now
                if (waitNs <= 0) {
                    return null
                }
                waitNs(waitNs)
            }
        }
    }

    private fun waitNs(ns: Long) {
        val ms = ns / 1_000_000L
        val rem = (ns % 1_000_000L).toInt()
        try {
            lock.wait(ms, rem)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun bufferedMs(): Int = synchronized(lock) { (frames.size * frameMs).toInt() }

    /** Buffered audio in tenths of a millisecond (for the PC drift controller's feedback). */
    fun bufferedDeciMs(): Int = synchronized(lock) { (frames.size * frameMs * 10f).toInt() }

    /**
     * Records a concealed frame slot that elapsed with no buffered frame (sink-side time-based
     * PLC when the buffer ran dry). Advancing nextSeq here keeps the sequence clock aligned with
     * real time so the next packet that arrives is played in its own slot instead of being
     * preceded by a second round of gap concealment for the same outage.
     */
    fun noteConcealedSlot() {
        synchronized(lock) {
            if (!started || frames.isNotEmpty()) {
                return
            }
            val now = System.nanoTime()
            nextSeq++
            nextGapNs = now + frameNs
            missing++
            plc++
        }
    }

    fun reset() {
        synchronized(lock) {
            frames.clear()
            started = false
            nextSeq = 0
            playAtNs = 0L
            nextGapNs = 0L
            prevArrivalNs = 0L
            late = 0
            missing = 0
            plc = 0
            dropped = 0
            jitterUs = 0
            emptyLateStreak = 0
            lock.notifyAll()
        }
    }
}
