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
import android.media.AudioFormat
import android.os.Process
import android.util.Log
import io.github.mkckr0.audio_share_app.audio.PcmSink
import io.github.mkckr0.audio_share_app.audio.PlaybackCapture
import io.github.mkckr0.audio_share_app.inject.InjectRuntime
import io.github.mkckr0.audio_share_app.model.AudioMode
import io.github.mkckr0.audio_share_app.model.InjectionPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Cloud room mixer: receives relay MEDIA frames (via [pushMedia] from the [RelayClient] reader
 * thread), decodes them on ONE dedicated audio-priority thread per 10 ms tick and writes the
 * summed, soft-limited 48 kHz stereo PCM into the shared [PcmSink] (speaker + optional injection).
 *
 * Per subscribed-and-selected stream:
 *  - one [OpusCodec.Decoder] created, used and closed ONLY on the mixer thread,
 *  - a small bounded packet queue (cap 400 ms) filled by the network thread,
 *  - a timestamp-driven playout timeline: packets whose timestamp is behind the timeline are
 *    dropped as late (never chased), gaps/underruns are concealed with `decodePlc` (up to 40 ms)
 *    and then silence,
 *  - adaptive jitter target 60–250 ms (hard cap 400 ms, see [AdaptiveJitter]); after a long dry
 *    spell (80 ms) the stream re-primes to the current target.
 *
 * Playback: [start] creates the PcmSink, pushes the routing gates into it and calls
 * `applyPlayState()` (so the AudioTrack is PLAYING before the first blocking write), and
 * `refreshInjectionGate()` re-applies the play state whenever the gates change. [stop] halts the
 * sink (pause unblocks a blocking write) and joins the thread.
 *
 * Thread stop/start is safe: every start gets its own run token, state map and PcmSink. A stale
 * thread (join timed out on stop) only ever touches its own objects and never clears the fields
 * of a newer start; it releases its own sink and decoders in its `finally` block.
 */
class RelayMixer(
    context: Context,
    private val tag: String = "RelayMixer",
) {
    private val appContext = context.applicationContext
    private val injectionPrefs by lazy { InjectionPrefs(appContext) }

    data class Stats(
        val playing: Boolean = false,
        val activeStreams: Int = 0,
        val jitterTargetMs: Int = 60,
        val bufferedMs: Int = 0,
        val late: Long = 0,
        val plc: Long = 0,
        val underruns: Long = 0,
        val dropped: Long = 0,
        val rxPackets: Long = 0,
        val decodeErrors: Long = 0,
    )

    private class Packet(val seq: Int, val ts: Int, val flags: Int, val data: ByteArray, val len: Int)

    /** One stream. Queue methods are synchronized (network thread pushes, mixer thread pops). */
    private class StreamState(val streamId: Int) {
        @Volatile
        var meta: RelayStreamInfo? = null
        private val lock = Any()
        private val queue = ArrayDeque<Packet>()

        // The fields below are touched by the mixer thread that owns this state only.
        var decoder: OpusCodec.Decoder? = null
        var decoderChannels = 0
        var started = false
        var nextTs = 0
        var primeStartNs = 0L
        var missSlots = 0
        var plcGain = 1.0f
        val carry = ShortArray(RelayMix.FRAME_SAMPLES * 2)
        var pending: ShortArray? = null
        var pendingSamples = 0

        /** @return true when the oldest packet was dropped to stay within [capacity]. */
        fun offer(p: Packet, capacity: Int): Boolean {
            synchronized(lock) {
                var dropped = false
                while (queue.size >= capacity) {
                    queue.removeFirst()
                    dropped = true
                }
                queue.addLast(p)
                return dropped
            }
        }

        fun size(): Int = synchronized(lock) { queue.size }
        fun peekTs(): Int? = synchronized(lock) { queue.firstOrNull()?.ts }
        fun pop(): Packet? = synchronized(lock) { queue.removeFirstOrNull() }

        /** Drops queued packets whose timestamp is behind [expectedTs]; returns how many went. */
        fun pruneLate(expectedTs: Int): Int {
            synchronized(lock) {
                var n = 0
                while (true) {
                    val first = queue.firstOrNull() ?: break
                    if (FrameCodec.seqDiff(first.ts, expectedTs) < 0) {
                        queue.removeFirst()
                        n++
                    } else {
                        break
                    }
                }
                return n
            }
        }

        fun bufferedMs(frameMs: Int): Int = synchronized(lock) { queue.size * frameMs }
        fun clearQueue() = synchronized(lock) { queue.clear() }
    }

    private val jitter = AdaptiveJitter()

    @Volatile
    private var streams: List<RelayStreamInfo> = emptyList()

    @Volatile
    private var subscribed: Set<Int> = emptySet()

    @Volatile
    private var muted: Set<Int> = emptySet()

    @Volatile
    private var mode: RelayListenMode = RelayListenMode.SINGLE

    @Volatile
    private var selectedStreamId: Int = 0

    @Volatile
    private var injectToggle: Boolean = false

    /** Stream ids the current mixer thread rendered (or primed) on the last tick. */
    @Volatile
    private var desiredIds: Set<Int> = emptySet()

    /** Per-start stream states; [pushMedia] fills the map of the newest start. */
    @Volatile
    private var states: ConcurrentHashMap<Int, StreamState> = ConcurrentHashMap()

    private val lateCount = AtomicLong()
    private val plcCount = AtomicLong()
    private val underrunCount = AtomicLong()
    private val droppedCount = AtomicLong()
    private val rxPackets = AtomicLong()
    private val decodeErrors = AtomicLong()

    @Volatile
    private var playing = false

    @Volatile
    private var activeStreams = 0

    @Volatile
    private var bufferedMs = 0

    private val lifecycleLock = Any()
    private val wakeLock = Object()

    /** Run token of the current start; [stop] clears it so the thread exits its loop. */
    private var currentToken: AtomicBoolean? = null
    private var thread: Thread? = null

    @Volatile
    private var sink: PcmSink? = null

    val stats: Stats
        get() = Stats(
            playing = playing,
            activeStreams = activeStreams,
            jitterTargetMs = jitter.targetMs,
            bufferedMs = bufferedMs,
            late = lateCount.get(),
            plc = plcCount.get(),
            underruns = underrunCount.get(),
            dropped = droppedCount.get(),
            rxPackets = rxPackets.get(),
            decodeErrors = decodeErrors.get(),
        )

    // ------------------------------------------------------------------ configuration (any thread)

    /** Room stream list from the relay client (Welcome + STREAM_EVENT). */
    fun updateStreams(list: List<RelayStreamInfo>) {
        val copy = list.toList()
        streams = copy
        for (info in copy) {
            states[info.streamId]?.meta = info
        }
    }

    fun setSubscribed(ids: Set<Int>) {
        subscribed = ids.toSet()
    }

    fun setMuted(ids: Set<Int>) {
        muted = ids.toSet()
    }

    fun setMode(mode: RelayListenMode) {
        this.mode = mode
    }

    fun setSelectedStream(streamId: Int) {
        selectedStreamId = streamId
    }

    /**
     * Explicit "send cloud audio to injection" switch. Still gated by [InjectRuntime.isAttached]
     * (checked in PcmSink) and by the phone's receive mode including injection (INJECT / BOTH),
     * mirrored from how AudioPlayer opens its injection gate.
     */
    fun setFeedInjection(enabled: Boolean) {
        injectToggle = enabled
        refreshInjectionGate()
    }

    /**
     * Pushes the audio routing gates into the sink and applies the play state: the cloud sink
     * always plays on the speaker, injection follows the explicit toggle + receive mode.
     *
     * The injection source format (16-bit / stereo / 48 kHz) is announced lazily — only when audio
     * is really about to be fed into an attached injection runtime, and BEFORE `feedInjection` is
     * enabled — so a cloud session with injection off never touches another session's
     * `InjectRuntime` format, yet the first fed frame always sees the right format.
     */
    private fun refreshInjectionGate(pcm: PcmSink? = sink) {
        if (pcm == null) return
        val audioMode = runCatching { injectionPrefs.mode }.getOrNull()
        val modeAllows = audioMode == AudioMode.INJECT || audioMode == AudioMode.BOTH
        val feed = injectToggle && modeAllows
        if (feed) syncInjectionFormat()
        pcm.feedInjection = feed
        pcm.wantsSpeaker = true
        // Starts the track on first use / whenever wantsSpeaker changed; no-op when already playing.
        pcm.applyPlayState()
    }

    /**
     * Ensures the injection mix format matches what the mixer feeds (16-bit stereo 48 kHz) while
     * injection is attached. Mirrors the LAN v2 announcement; called before enabling the feed gate
     * and before every write so a later LAN v1 format change cannot make the mixer feed the wrong
     * interpretation for a tick.
     */
    private fun syncInjectionFormat() {
        if (!InjectRuntime.isAttached) return
        if (InjectRuntime.encoding != AudioFormat.ENCODING_PCM_16BIT ||
            InjectRuntime.channels != 2 ||
            InjectRuntime.sampleRate != RelayMix.SAMPLE_RATE
        ) {
            InjectRuntime.setSourceFormat(AudioFormat.ENCODING_PCM_16BIT, 2, RelayMix.SAMPLE_RATE)
        }
    }

    // ------------------------------------------------------------------ media input (network thread)

    /**
     * Called by the relay client reader thread for every MEDIA frame of a stream. Only Opus v2
     * frames are accepted; frames for streams the mixer is not currently rendering are ignored.
     */
    fun pushMedia(streamId: Int, header: FrameHeader, payload: ByteArray, offset: Int, length: Int) {
        if (streamId !in 1..0xFFFF) return
        if ((header.flags and FrameCodec.FLAG_OPUS) == 0) return
        if (header.payloadLen <= 0 || header.payloadLen != length || length > FrameCodec.MAX_PAYLOAD) return
        if (offset < 0 || length <= 0 || offset + length > payload.size) return
        if (streamId !in desiredIds) return
        val map = states
        val data = payload.copyOfRange(offset, offset + length)
        val st = map.computeIfAbsent(streamId) { StreamState(it) }
        if (st.meta == null) st.meta = streams.firstOrNull { it.streamId == streamId }
        val frameMs = (st.meta?.frameMs ?: 10).coerceAtLeast(10)
        val capacity = (jitter.capMs / frameMs).coerceAtLeast(4)
        if (st.offer(Packet(header.seq, header.ts, header.flags, data, length), capacity)) {
            droppedCount.incrementAndGet()
        }
        rxPackets.incrementAndGet()
    }

    // ------------------------------------------------------------------ lifecycle

    /**
     * Creates the shared PcmSink (48 kHz / stereo / 16-bit, same builder rules as LAN v2), starts
     * its playback before the first write and starts the mixer thread. Returns false when no
     * AudioTrack could be opened.
     */
    suspend fun start(): Boolean {
        synchronized(lifecycleLock) {
            if (currentToken?.get() == true) return true
        }
        // PcmSink.create allocates the AudioTrack (and optional LoudnessEnhancer) after its last
        // suspension point. If the caller's job is cancelled (RelayService cancels startJob on
        // teardown) while that runs, withContext would throw on resume and drop the returned sink
        // without releasing it. Run the creation non-cancellable and release the sink ourselves
        // when the caller was cancelled meanwhile.
        val pcm = withContext(NonCancellable + Dispatchers.IO) { PcmSink.create(appContext, tag) } ?: return false
        if (!currentCoroutineContext().isActive) {
            pcm.release()
            return false
        }
        synchronized(lifecycleLock) {
            if (currentToken?.get() == true) {
                pcm.release()
                return true
            }
            val myStates = ConcurrentHashMap<Int, StreamState>()
            states = myStates
            desiredIds = emptySet()
            sink = pcm
            pcm.wantsSpeaker = true
            pcm.feedInjection = false
            pcm.running = true
            // Gate + play state BEFORE the first write: a stopped AudioTrack would let blocking
            // writes pile up in the buffer and stall the mixer thread.
            refreshInjectionGate(pcm)
            pcm.applyPlayState()
            jitter.reset()
            lateCount.set(0); plcCount.set(0); underrunCount.set(0); droppedCount.set(0)
            rxPackets.set(0); decodeErrors.set(0)
            val token = AtomicBoolean(true)
            currentToken = token
            val t = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                mixLoop(token, pcm, myStates)
            }, "relay-mixer")
            thread = t
            t.start()
        }
        return true
    }

    /**
     * Stops the current mixer thread: clears its run token and halts the sink (pausing the
     * AudioTrack unblocks a blocking write). The thread releases its own decoders and PcmSink.
     */
    fun stop() {
        val t: Thread?
        val pcm: PcmSink?
        synchronized(lifecycleLock) {
            val token = currentToken ?: return
            token.set(false)
            desiredIds = emptySet()
            pcm = sink
            t = thread
        }
        pcm?.let {
            it.feedInjection = false
            it.halt()
        }
        synchronized(wakeLock) { wakeLock.notifyAll() }
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(1000) }
        }
    }

    // ------------------------------------------------------------------ mixer thread

    private fun computeDesired(myStates: Map<Int, StreamState>): List<Int> {
        val list = streams
        if (list.isEmpty()) return emptyList()
        val pairs = ArrayList<Pair<Int, String>>(list.size)
        for (s in list) pairs.add(s.streamId to s.sourceKind)
        return RelayMixSelection.select(mode, selectedStreamId, pairs, subscribed, muted)
    }

    private fun mixLoop(token: AtomicBoolean, pcm: PcmSink, myStates: ConcurrentHashMap<Int, StreamState>) {
        // All scratch buffers are local to this start: a stale thread from a previous start can
        // never share them with a newer mixer thread.
        val acc = IntArray(RelayMix.TICK_SHORTS)
        val out = ShortArray(RelayMix.TICK_SHORTS)
        val decBuf = ShortArray(RelayMix.MAX_DECODE_SAMPLES * 2)
        val frameNs = RelayMix.FRAME_MS * 1_000_000L
        var nextDueNs = System.nanoTime()
        var lastGateNs = 0L
        try {
            while (token.get()) {
                // Pace at real time (10 ms cadence); AudioTrack blocking write throttles too.
                while (token.get()) {
                    val remain = nextDueNs - System.nanoTime()
                    if (remain <= 0) break
                    if (remain > 1_500_000L) Thread.sleep((remain / 1_000_000L) - 1) else Thread.yield()
                }
                if (!token.get()) break
                val now = System.nanoTime()
                if (nextDueNs < now - frameNs * 5) nextDueNs = now
                if (now - lastGateNs >= 1_000_000_000L) {
                    lastGateNs = now
                    refreshInjectionGate(pcm)
                }

                acc.fill(0)
                val desired = computeDesired(myStates)
                val want = if (desired.isEmpty()) emptySet() else desired.toHashSet()
                retireUndesired(myStates, want)
                desiredIds = want

                var active = 0
                var buffered = 0
                val lateBefore = lateCount.get()
                val plcBefore = plcCount.get()
                val underrunBefore = underrunCount.get()
                for (id in desired) {
                    val st = myStates.computeIfAbsent(id) { StreamState(it) }
                    if (st.meta == null) st.meta = streams.firstOrNull { it.streamId == id }
                    if (renderStream(st, acc, decBuf, now)) active++
                    buffered += st.size() * ((st.meta?.frameMs ?: 10).coerceAtLeast(10))
                }
                RelayMix.mixToOutput(acc, out)
                val nowPlaying = active > 0
                if (nowPlaying != playing) {
                    playing = nowPlaying
                    // While the downlink is audible SpeakerMute yields (restores the speaker the
                    // device-audio uplink muted) and re-applies the mute once it stops.
                    runCatching { PlaybackCapture.SpeakerMute.setDownlinkActive(appContext, nowPlaying, tag) }
                }
                activeStreams = active
                bufferedMs = buffered
                val issue = lateCount.get() != lateBefore || plcCount.get() != plcBefore ||
                    underrunCount.get() != underrunBefore
                if (!issue && active > 0) jitter.onStableTick()

                // Announce the 16-bit/2ch/48k source format only if injection is really being fed
                // (and attached) this tick; a 1 ms race with a format switch cannot survive to the feed.
                if (pcm.feedInjection) syncInjectionFormat()
                pcm.write(out, RelayMix.TICK_SHORTS)
                nextDueNs += frameNs
            }
        } catch (t: Throwable) {
            Log.w(tag, "mixer stopped: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            // Only the thread that still owns the current run may touch the shared fields; a stale
            // thread (join timed out in stop(), a newer start() is already live) leaves them alone.
            val owner = synchronized(lifecycleLock) {
                val current = currentToken === token
                if (current) {
                    if (sink === pcm) sink = null
                    currentToken = null
                    if (thread === Thread.currentThread()) thread = null
                }
                current
            }
            if (owner) {
                if (playing) {
                    playing = false
                    runCatching { PlaybackCapture.SpeakerMute.setDownlinkActive(appContext, false, tag) }
                }
                activeStreams = 0
                bufferedMs = 0
                desiredIds = emptySet()
            }
            for (st in myStates.values) {
                resetStream(st, closeDecoder = true)
            }
            myStates.clear()
            runCatching { pcm.release() }
        }
    }

    private fun retireUndesired(myStates: ConcurrentHashMap<Int, StreamState>, wanted: Set<Int>) {
        if (myStates.isEmpty()) return
        val it = myStates.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key !in wanted) {
                resetStream(e.value, closeDecoder = true)
                it.remove()
            }
        }
    }

    private fun resetStream(st: StreamState, closeDecoder: Boolean) {
        if (closeDecoder) {
            runCatching { st.decoder?.close() }
            st.decoder = null
            st.decoderChannels = 0
        }
        st.started = false
        st.pending = null
        st.pendingSamples = 0
        st.missSlots = 0
        st.plcGain = 1.0f
        st.primeStartNs = 0L
        st.clearQueue()
    }

    private fun ensureDecoder(st: StreamState, channels: Int): OpusCodec.Decoder? {
        if (st.decoder != null && st.decoderChannels == channels) return st.decoder
        runCatching { st.decoder?.close() }
        st.decoder = null
        st.decoderChannels = 0
        if (!OpusCodec.isAvailable(appContext)) return null
        val dec = runCatching { OpusCodec.Decoder(RelayMix.SAMPLE_RATE, channels) }.getOrNull()
        if (dec == null) {
            Log.w(tag, "stream ${st.streamId}: Opus decoder create failed")
            return null
        }
        st.decoder = dec
        st.decoderChannels = channels
        return dec
    }

    /** Adds [frames] frames of decoded PCM starting at frame [startFrame] into the stereo accumulator. */
    private fun addDecoded(acc: IntArray, buf: ShortArray, channels: Int, startFrame: Int, frames: Int) {
        if (channels == 1) {
            for (i in 0 until frames) {
                val s = buf[startFrame + i].toInt()
                val o = i shl 1
                acc[o] += s
                acc[o + 1] += s
            }
        } else {
            var si = startFrame * 2
            val n = frames * 2
            var o = 0
            while (o < n && si < buf.size) {
                acc[o] += buf[si].toInt()
                o++
                si++
            }
        }
    }

    private fun renderConceal(st: StreamState, acc: IntArray, decBuf: ShortArray, channels: Int, dec: OpusCodec.Decoder?) {
        // PLC for up to 4 slots (40 ms) with a decay like the LAN sink; beyond that silence.
        if (dec == null || st.missSlots > PLC_MAX_SLOTS) return
        st.plcGain = maxOf(0.25f, st.plcGain * 0.85f)
        val n = runCatching { dec.decodePlc(decBuf, RelayMix.FRAME_SAMPLES) }.getOrDefault(-1)
        if (n <= 0) return
        plcCount.incrementAndGet()
        val frames = minOf(n, RelayMix.FRAME_SAMPLES)
        val g = st.plcGain
        if (channels == 1) {
            for (i in 0 until frames) {
                val v = (decBuf[i] * g).toInt()
                acc[i * 2] += v
                acc[i * 2 + 1] += v
            }
        } else {
            val cnt = frames * 2
            for (i in 0 until cnt) acc[i] += (decBuf[i] * g).toInt()
        }
    }

    /**
     * Renders one 10 ms stereo tick of [st] into [acc]. Runs on the mixer thread only.
     * @return true when real decoded audio was produced for this tick.
     */
    private fun renderStream(st: StreamState, acc: IntArray, decBuf: ShortArray, nowNs: Long): Boolean {
        val meta = st.meta
        val frameMs = (meta?.frameMs ?: 10).coerceIn(10, 20)
        val channels = (meta?.channels ?: 2).coerceIn(1, 2)

        // 1. Second half of a 20 ms frame decoded on the previous tick.
        val pend = st.pending
        if (pend != null) {
            val cnt = minOf(st.pendingSamples, RelayMix.TICK_SHORTS)
            for (i in 0 until cnt) acc[i] += pend[i].toInt()
            st.pending = null
            st.pendingSamples = 0
            st.nextTs += RelayMix.FRAME_SAMPLES
            return true
        }

        if (!st.started) {
            if (st.size() == 0) {
                // Nothing queued yet: the prime grace timer only starts once audio is waiting.
                st.primeStartNs = 0L
                return false
            }
            if (st.primeStartNs == 0L) st.primeStartNs = nowNs
            val queuedMs = st.bufferedMs(frameMs)
            val target = jitter.targetMs
            val waitedNs = nowNs - st.primeStartNs
            if (queuedMs >= target || waitedNs >= (target + PRIME_TIMEOUT_GRACE_MS) * 1_000_000L) {
                val firstTs = st.peekTs() ?: return false
                st.nextTs = firstTs
                st.started = true
                st.missSlots = 0
                st.plcGain = 1.0f
                st.pending = null
                st.pendingSamples = 0
            }
            return false
        }

        // 2. Late frames by timestamp: anything older than the playout timeline is dropped.
        val late = st.pruneLate(st.nextTs)
        if (late > 0) {
            lateCount.addAndGet(late.toLong())
            jitter.onUnderrunOrLate()
        }

        val frontTs = st.peekTs()
        val dec = ensureDecoder(st, channels)
        if (frontTs == null) {
            // Underrun: the timeline advances in real time; late frames are never chased.
            st.missSlots++
            if (st.missSlots == 1) underrunCount.incrementAndGet()
            if (st.missSlots >= REPRIME_AFTER_SLOTS) {
                // Long dry spell: re-enter priming so the adaptive target is applied on restart.
                st.started = false
                st.primeStartNs = nowNs
                st.missSlots = 0
                st.pending = null
                st.pendingSamples = 0
                jitter.onUnderrunOrLate()
            } else {
                renderConceal(st, acc, decBuf, channels, dec)
            }
            st.nextTs += RelayMix.FRAME_SAMPLES
            return false
        }

        val d = FrameCodec.seqDiff(frontTs, st.nextTs)
        return when {
            d == 0 -> {
                val pkt = st.pop() ?: return false
                if (dec == null) {
                    st.nextTs += RelayMix.FRAME_SAMPLES
                    return false
                }
                val n = dec.decode(pkt.data, 0, pkt.len, decBuf, RelayMix.MAX_DECODE_SAMPLES)
                if (n <= 0) {
                    decodeErrors.incrementAndGet()
                    st.missSlots++
                    renderConceal(st, acc, decBuf, channels, dec)
                    st.nextTs += RelayMix.FRAME_SAMPLES
                    return false
                }
                st.missSlots = 0
                st.plcGain = 1.0f
                val samples = minOf(n, RelayMix.MAX_DECODE_SAMPLES)
                val first = minOf(samples, RelayMix.FRAME_SAMPLES)
                addDecoded(acc, decBuf, channels, 0, first)
                if (samples > RelayMix.FRAME_SAMPLES) {
                    // 20 ms frame: carry the remaining 10 ms as interleaved stereo.
                    val rest = samples - RelayMix.FRAME_SAMPLES
                    val carry = st.carry
                    if (channels == 1) {
                        for (i in 0 until rest) {
                            val s = decBuf[RelayMix.FRAME_SAMPLES + i]
                            carry[i * 2] = s
                            carry[i * 2 + 1] = s
                        }
                    } else {
                        System.arraycopy(decBuf, RelayMix.FRAME_SAMPLES * 2, carry, 0, rest * 2)
                    }
                    st.pending = carry
                    st.pendingSamples = rest * 2
                }
                st.nextTs += RelayMix.FRAME_SAMPLES
                true
            }
            d > RESYNC_JUMP_SAMPLES -> {
                // Timestamp far ahead (publisher restart / long outage): resync to it.
                st.nextTs = frontTs
                st.pending = null
                st.missSlots = 0
                false
            }
            else -> {
                // Gap inside the resync window: conceal this slot, the packet plays when due.
                st.missSlots++
                val gapMs = d / 48
                jitter.onArrivalGap(gapMs)
                renderConceal(st, acc, decBuf, channels, dec)
                st.nextTs += RelayMix.FRAME_SAMPLES
                false
            }
        }
    }

    companion object {
        /** Conceal at most 4 slots (40 ms) per gap, then silence (same cap as the LAN sink). */
        private const val PLC_MAX_SLOTS = 4

        /** After 8 dry ticks (80 ms) the stream falls back to priming with the adaptive target. */
        private const val REPRIME_AFTER_SLOTS = 8

        /** Start even with fewer queued packets once we waited target + 300 ms for the first one. */
        private const val PRIME_TIMEOUT_GRACE_MS = 300

        /** A timestamp jump larger than 100 ms is a resync, not a gap to conceal. */
        private const val RESYNC_JUMP_SAMPLES = 4_800
    }
}
