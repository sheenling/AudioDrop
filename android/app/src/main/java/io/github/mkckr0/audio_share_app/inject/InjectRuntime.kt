/*
 *    The bridge between the decoder and the injected AudioTrack.
 *
 *    The instrumentation lives in the same process as the app (that is why it is started with
 *    --no-restart), so plain statics are the channel: AudioPlayer taps the decoded packets and calls
 *    InjectRuntime.feed(), the instrumental side publishes the track with attach().
 *
 *    When the PC stops sending, the writer keeps the track alive with a -80 dBFS dither instead of
 *    silence: WeChat treats an all-zero capture as "microphone broken" and aborts the recording.
 */

package io.github.mkckr0.audio_share_app.inject

import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.audio.Dsp
import io.github.mkckr0.audio_share_app.audio.MicCapture
import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

object InjectRuntime {

    private const val TAG = "InjectRuntime"
    /**
     * How much audio the writer may fall behind before the oldest chunk is thrown away. One chunk is
     * one UDP datagram (~1464 bytes = ~7.6 ms at 48 kHz stereo 16-bit), so the previous 32 chunks
     * allowed ~240 ms of audio to park inside the phone and stay there, which is exactly the
     * latency this mode exists to avoid. 8 chunks is ~60 ms: enough to ride out a GC pause, not
     * enough to turn into a queue.
     */
    private const val QUEUE_CHUNKS = 8
    /** Length of each silence chunk written to the AudioTrack. */
    private const val CHUNK_MS = 10
    /**
     * How long an empty queue waits before declaring a real stall. 10 ms was almost always a false
     * trigger: one datagram is only ~7.6 ms on the sound-card clock and Wi-Fi delivers packets in
     * pairs (two 1464 B = one 10 ms PC capture block) with millisecond gaps, so each miss injected a
     * 10 ms silence chunk that pushed later audio back — periodic stutter the playback path never
     * had. 40 ms covers normal Wi-Fi jitter without perceptible added delay.
     */
    private const val STARVE_TIMEOUT_MS = 40L

    enum class State { IDLE, WAITING, READY, ERROR }

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var detail: String = ""
        private set

    @Volatile
    var gain: Float = 1.0f

    @Volatile
    var encoding: Int = AudioFormat.ENCODING_PCM_FLOAT
        private set

    @Volatile
    var channels: Int = 2
        private set

    @Volatile
    var sampleRate: Int = 48_000
        private set

    @Volatile
    var bytesFed: Long = 0
        private set

    @Volatile
    var underruns: Long = 0
        private set

    /**
     * Set by the UI / instrumentation to tear the session down.
     *
     * The monitor thread used to poll this flag every 200 ms for the whole session. Writing it now
     * wakes that thread directly, so an idle injection runs with zero wake-ups — the screen-off
     * case (a call or a recording that lasts for hours) is exactly where that matters.
     */
    @Volatile
    private var _stopRequested = false

    var stopRequested: Boolean
        get() = _stopRequested
        set(value) {
            _stopRequested = value
            if (value) {
                synchronized(monitorLock) { monitorLock.notifyAll() }
            }
        }

    private val monitorLock = java.lang.Object()

    /**
     * Settings → inject resampling, default on. Off = only 48 kHz streams inject, everything else
     * is rejected by [attach] (the old behavior; an A/B switch for suspecting resampling itself).
     * Set by the instrumentation before attach (same path as [gain]: the settings page and injection
     * are not in the same process).
     */
    @Volatile
    var resampleEnabled: Boolean = true

    /**
     * The instrumentation has to stay alive to keep the adopted shell identity: `unregisterAudioPolicy`
     * needs MODIFY_AUDIO_ROUTING again, and UiAutomation drops it the moment the instrumentation
     * finishes. So it blocks on this signal, and the monitor thread below releases it after the
     * teardown has run.
     */
    private val doneLock = java.lang.Object()

    @Volatile
    private var done = false

    fun awaitDone() {
        synchronized(doneLock) {
            while (!done) {
                doneLock.wait(500)
            }
        }
    }

    fun signalDone() {
        synchronized(doneLock) {
            done = true
            doneLock.notifyAll()
        }
    }

    @Volatile
    private var track: AudioTrack? = null

    /**
     * Teardown action (policy unregistration). Replaced along with the track by [swapTrack], hence
     * a field rather than a closure.
     */
    @Volatile
    private var stopAction: (() -> Unit)? = null
    private val queue = ArrayBlockingQueue<ByteArray>(QUEUE_CHUNKS)
    /**
     * Reusable buffer pool. `feed()` used to allocate a fresh ByteArray per datagram (~260 chunks/s
     * × ~1.4 KB at 48 kHz stereo — hundreds of KB/s of short-lived garbage; a GC burst stalls the
     * writer as sporadic stutter, hard to attribute). Written chunks are recycled; steady state
     * allocates almost nothing. Handed off lock-free via ConcurrentLinkedQueue between the network
     * thread (feed) and the writer thread.
     */
    private val pool = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
    private val poolMax = QUEUE_CHUNKS + 2
    private var writer: Thread? = null
    private var monitor: Thread? = null
    @Volatile
    private var running = false
    private val random = Random()

    val isAttached: Boolean get() = track != null

    /** Resampler; one instance per injection, phase kept across packets. */
    private val resampler = Pcm.Resampler()

    /** Scratch buffers for resampling, resized on format changes, no allocation in steady state. */
    private var rsInL = IntArray(0)
    private var rsInR = IntArray(0)
    private var rsOut = ShortArray(0)

    /** Called by AudioPlayer when the PC announces its format. */
    fun setSourceFormat(encoding: Int, channels: Int, sampleRate: Int) {
        val rateChanged = this.sampleRate != sampleRate
        this.encoding = encoding
        this.channels = channels
        this.sampleRate = sampleRate
        if (rateChanged) {
            // A rate change must reset the resampler's phase and left endpoint; keeping the old state
            // interpolates wrong samples — an audible click at the format switch.
            resampler.reset(sampleRate)
        }
        Log.i(TAG, "source format: enc=$encoding ch=$channels sr=$sampleRate")
    }

    fun fail(message: String) {
        detail = message
        state = State.ERROR
        Log.w(TAG, "fail: $message")
    }

    fun markWaiting(message: String) {
        detail = message
        state = State.WAITING
    }

    /** Called from the instrumentation with the track the framework created for the mix. */
    fun attach(track: AudioTrack, stop: () -> Unit): Boolean {
        // Sample-rate check: resampling on (default) rejects only invalid rates, feed() converts the
        // rest to 48 kHz; off = old behavior, 48 kHz only, everything else errors out.
        if (!resampleEnabled && sampleRate != 48_000) {
            fail(InjectText.get(R.string.inject_err_resample_off_rate, sampleRate))
            return false
        }
        if (!Pcm.Resampler().canHandle(sampleRate)) {
            fail(InjectText.get(R.string.inject_err_rate_unsupported, sampleRate))
            return false
        }
        this.track = track
        this.stopAction = stop
        running = true
        done = false
        // The previous "stop injection" set it true; without resetting, the monitor exits on its
        // first loop pass and tears the fresh session down immediately (stop-then-start from the float ball).
        stopRequested = false
        queue.clear()
        state = State.READY
        detail = InjectText.get(R.string.inject_detail_policy_registered)
        try {
            track.play()
        } catch (t: Throwable) {
            // Roll back to an unowned runtime: the caller's `false` path unregisters the policy and
            // releases the track. Leaving track / running / READY set made the instrumentation's
            // top-level catch report the stale detail ("Policy registered") as the failure reason
            // and skip that unregister path.
            this.track = null
            this.stopAction = null
            running = false
            state = State.IDLE
            detail = ""
            fail(t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
            return false
        }
        // Android 12/13 mix rules are OR'ed so EXCLUDE_UID cannot exclude us (see Injector); on 14+
        // re-pinning is a harmless no-op. Move the running uplink recording back to a real input, or
        // the PC hears its own just-sent audio.
        MicCapture.pinActiveIfInjected()
        writer = Thread({
            // Must be set inside the new thread: `Process.setThreadPriority` affects the calling
            // thread, so calling it in the apply block would only boost the requester. Target is
            // `THREAD_PRIORITY_AUDIO` (-16) — Java `Thread.MAX_PRIORITY` (10) does not map to the
            // audio nice level and its meaning varies by ROM; this is the platform's value (used by
            // ExoPlayer and WebRTC output threads), and AOSP's "avoid priority inversion" guidance
            // requires fast-AudioTrack callback threads to hold it or they get preempted (inject
            // underruns). A few ROMs refuse negative nice via RLIMIT_NICE: on failure the Java
            // MAX_PRIORITY below is kept.
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            }.onFailure {
                Log.w(TAG, "audio priority refused (${it.javaClass.simpleName}); using Java MAX_PRIORITY")
            }
            writeLoop()
        }, "inject-writer").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        // The instrumentation holds the shell identity until this monitor releases it, so teardown
        // lives here: watch for the UI's stop request, unregister, then let the instrumentation end.
        monitor = Thread({
            // Wait on the flag instead of polling it: nothing changes `stopRequested` without
            // going through its setter, and `detach()` notifies too, so the monitor stays asleep
            // for the entire session and still stops immediately when either path runs.
            synchronized(monitorLock) {
                while (running && !stopRequested) {
                    try {
                        monitorLock.wait()
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            // Unconditional: if the loop left because `running` was cleared by a concurrent detach
            // (the UI's stop), the instrumentation was never told to finish — it then held the
            // adopted shell identity forever and the next start failed with "injection already
            // starting". Teardown is idempotent, so always run it.
            Log.i(TAG, "stopping, fed=$bytesFed underruns=$underruns")
            detach()
            runCatching { stopAction?.invoke() }
            signalDone()
        }, "inject-monitor").apply { start() }
        Log.i(TAG, "attached: enc=$encoding ch=$channels sr=$sampleRate gain=$gain")
        return true
    }

    /**
     * Swaps in a new injection track without rebuilding the writer. Needed because vivo / some ROMs
     * re-evaluate already-recording clients' routing only on policy register/unregister — a target
     * that opened its mic before registration never moves to the injection channel; the fix is to
     * re-register and immediately attach the new track without a gap (a gap reads as mic failure to
     * WeChat/QQ). The writer re-reads [track] each round, so swapping the field + play() is enough
     * and queued audio flows into the new track seamlessly. The old track is NOT released here: the
     * writer may be blocked in write(), and concurrent release() is explicitly forbidden by
     * AudioTrack (worst case a native use-after-free crashing the process) — it goes to [retired]
     * for the writer to release between packets.
     *
     * @return false when no longer injecting (the caller should give up this swap).
     */
    fun swapTrack(newTrack: AudioTrack, newStop: () -> Unit): Boolean = synchronized(lifecycleLock) {
        if (!running || stopRequested) {
            // The caller still owns the fresh session and must unregister it (which also releases
            // newTrack, never attached): do not release it here or it would be released twice.
            return false
        }
        val old = track
        track = newTrack
        stopAction = newStop
        runCatching { newTrack.play() }
        if (old != null) {
            retired.add(old)
        }
        Log.i(TAG, "track swapped (retake); old queued for release by the writer")
        true
    }

    /**
     * Serialises [swapTrack] against [attach]/[detach]'s track release, so a retake cannot enqueue
     * an old track for release after detach already drained [retired]. The writer itself never
     * takes this lock; detach joins it before acquiring it, so there is no lock inversion.
     */
    private val lifecycleLock = Any()

    /**
     * Retired tracks waiting for the writer to release them; see [swapTrack] — only the writer can
     * release safely, since only it knows it is not writing the object at that moment.
     */
    private val retired = java.util.concurrent.ConcurrentLinkedQueue<AudioTrack>()

    /** Called between packets on the writer thread: no write in flight, so release is safe. */
    private fun releaseRetiredTracks() {
        while (true) {
            val t = retired.poll() ?: return
            runCatching { t.stop() }
            runCatching { t.release() }
            Log.i(TAG, "retired track released")
        }
    }

    fun detach() {
        running = false
        synchronized(monitorLock) { monitorLock.notifyAll() }
        val w = writer
        writer = null
        w?.interrupt()
        // WRITE_BLOCKING is a native call; interrupt() cannot pull it out of write(). Immediately
        // stop/release on the same track races the write — explicitly forbidden by AudioTrack, worst
        // case a native use-after-free ("crash on stop / sound never returns"). Wait for the writer
        // to exit first (it releases the track it was writing); only then release here as a fallback.
        val stopped = w == null || runCatching {
            w.join(800)
            !w.isAlive
        }.getOrDefault(false)
        if (stopped) {
            synchronized(lifecycleLock) {
                track?.let {
                    runCatching { it.stop() }
                    runCatching { it.release() }
                }
                track = null
                // The writer has exited; nobody else will release retired tracks — reclaim here or
                // leak AudioTracks (the per-process track count is limited; a few leaks kill future
                // injections).
                releaseRetiredTracks()
            }
        } else {
            // Worst case: write() stuck in the driver. Better to let the writer release on exit than
            // race it with a concurrent release that crashes the process.
            Log.w(TAG, "writer still blocked in write(); releasing the track from its exit path")
        }
        // The stop action is invoked by the monitor after detach(); do not clear it here or the policy is never unregistered.
        queue.clear()
        // Keep ERROR state: the UI must show the write-failure reason, not have a normal teardown wipe it to IDLE.
        if (state != State.ERROR) {
            state = State.IDLE
            detail = ""
        }
    }

    /**
     * The writer found the track unwritable: surface a visible error and wake the monitor to tear
     * down. It used to just return, leaving running=true and READY/WAITING — the UI showed
     * "injecting" while the writer was gone and the audio silently dead.
     */
    private fun failWriter(reason: String) {
        detail = reason
        state = State.ERROR
        running = false
        synchronized(monitorLock) { monitorLock.notifyAll() }
    }

    /** Hot path: one call per received datagram while injection is attached. */
    fun feed(data: ByteBuffer) {
        if (track == null || !running) {
            return
        }
        // Zero-processing path: when the PC already sends 16-bit stereo and the gain is 1, the
        // per-sample conversion in Pcm would only copy bytes through a loop, so the datagram is
        // copied whole instead. The mix is fixed at 16-bit stereo, so picking that format on the PC
        // removes the conversion from the phone entirely.
        val out: ByteArray
        if (encoding == AudioFormat.ENCODING_PCM_16BIT && channels == 2 && gain == 1f) {
            val size = data.remaining() / 4 * 4
            if (size <= 0) {
                return
            }
            // Reuse a recycled buffer of exactly the right size, if there is one.
            out = obtain(size)
            data.duplicate().get(out, 0, size)
        } else {
            val need = Pcm.outputBytes(data.remaining(), encoding, channels)
            if (need <= 0) {
                return
            }
            val buf = obtain(need)
            val n = Pcm.toStereo16(data, encoding, channels, gain, buf)
            if (n <= 0) {
                recycle(buf)
                return
            }
            if (n == buf.size) {
                out = buf
            } else {
                // Trailing partial frame: copy into an exactly-sized buffer and return the original
                // to the pool (the old copyOf(n) leaked one buffer per non-divisible packet).
                out = ByteArray(n)
                System.arraycopy(buf, 0, out, 0, n)
                recycle(buf)
            }
        }
        finishFeed(out)
    }

    /**
     * v2 fast entry: the sink thread already has a 16-bit stereo PCM frame in a ByteArray.
     * When the injection mix is 16-bit stereo at gain 1 this is a single arraycopy; otherwise it
     * wraps the slice and reuses the general conversion path.
     */
    fun feed(data: ByteArray, offset: Int, length: Int) {
        if (track == null || !running || length <= 0) {
            return
        }
        if (encoding == AudioFormat.ENCODING_PCM_16BIT && channels == 2 && gain == 1f) {
            val size = length / 4 * 4
            if (size <= 0) {
                return
            }
            val out = obtain(size)
            System.arraycopy(data, offset, out, 0, size)
            finishFeed(out)
        } else {
            feed(ByteBuffer.wrap(data, offset, length))
        }
    }

    /** DSP mic / resample / stats / bounded queue: shared tail of both feed entry points. */
    private fun finishFeed(out: ByteArray) {
        // Audio page → mic: denoise / mono / AGC / reverb. No-op when every switch is off.
        if (Dsp.mic.active) {
            Dsp.mic.process(out, out.size / 4)
        }
        // Resample to the injection mix's fixed 48 kHz. A non-48000 PC rate (44.1 kHz card on
        // "follow device", 96 kHz hi-res) used to fail the whole injection demanding a PC settings
        // change some cards cannot make; interpolation now handles it, with zero-cost pass-through
        // at 48 kHz (see Pcm.Resampler).
        val resampled = resampleIfNeeded(out)
        val finalOut: ByteArray
        if (resampled === out) {
            // Pass-through: this buffer goes straight to the queue; the writer recycles it after writing.
            finalOut = out
        } else {
            // Resampled: it came from the pool and will be queued; out (original format) is no
            // longer needed and must return to the pool, else one buffer leaks per packet (~130/s).
            finalOut = resampled
            recycle(out)
        }
        bytesFed += finalOut.size.toLong()
        // Drop the oldest chunk instead of blocking the network thread.
        val victim = if (!queue.offer(finalOut)) queue.poll() else null
        if (victim != null) {
            queue.offer(finalOut)
            recycle(victim)
        }
    }

    /**
     * Resamples 16-bit stereo PCM to 48 kHz when needed; returns [buf] as-is when already 48 kHz.
     * The returned array is always queue-safe: pass-through returns the input itself, resampling
     * returns a fresh independent buffer — the caller always hands the result to the queue.
     */
    private fun resampleIfNeeded(buf: ByteArray): ByteArray {
        // Resampling disabled: no conversion. attach() already guarantees only 48 kHz streams get
        // this far, so returning as-is matches the old behavior exactly.
        if (!resampleEnabled) {
            return buf
        }
        if (sampleRate == 48_000 || !resampler.canHandle(sampleRate)) {
            return buf
        }
        if (resampler.fromRate != sampleRate) {
            resampler.reset(sampleRate)
            Log.i(TAG, "resampler configured: $sampleRate -> 48000")
        }
        val frames = buf.size / 4
        if (frames <= 0) {
            return buf
        }
        if (rsInL.size < frames) {
            rsInL = IntArray(frames)
            rsInR = IntArray(frames)
        }
        var p = 0
        for (f in 0 until frames) {
            val l = ((buf[p].toInt() and 0xFF) or (buf[p + 1].toInt() shl 8))
            val r = ((buf[p + 2].toInt() and 0xFF) or (buf[p + 3].toInt() shl 8))
            rsInL[f] = l
            rsInR[f] = r
            p += 4
        }
        val needSamples = resampler.maxOutputSamples(frames)
        if (rsOut.size < needSamples) {
            rsOut = ShortArray(needSamples)
        }
        val produced = resampler.process(rsInL, rsInR, frames, rsOut)
        if (produced <= 0) {
            return buf
        }
        val bytes = produced * 2
        // The output is owned by the queue, so it needs an independent buffer (the next packet
        // overwrites rsOut). Take it via obtain() from the same pool rather than copyOf: resampled
        // chunk sizes are stable, so the writer's recycle makes the same block reusable next packet.
        val result = obtain(bytes)
        if (result.size != bytes) {
            // Pool has no right-sized block (happens once per rate change): fall back to a fresh allocation.
            return buildResampledBytes(bytes)
        }
        var q = 0
        for (i in 0 until produced) {
            val v = rsOut[i].toInt()
            result[q++] = (v and 0xFF).toByte()
            result[q++] = ((v shr 8) and 0xFF).toByte()
        }
        return result
    }

    /** Builds an exactly-[bytes]-long array from rsOut (used when the pool has no fitting block). */
    private fun buildResampledBytes(bytes: Int): ByteArray {
        val out = ByteArray(bytes)
        val samples = bytes / 2
        var q = 0
        for (i in 0 until samples) {
            val v = rsOut[i].toInt()
            out[q++] = (v and 0xFF).toByte()
            out[q++] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Takes a buffer of exactly [size]: reuse first, allocate only on a miss. */
    private fun obtain(size: Int): ByteArray {
        while (true) {
            val buf = pool.poll() ?: return ByteArray(size)
            if (buf.size == size) {
                return buf
            }
            // Size changed (the PC switched format): drop the stale buffer and keep looking.
        }
    }

    /** Returns a written chunk to the pool; dropped when full — the pool never grows unbounded. */
    private fun recycle(buf: ByteArray) {
        if (pool.size < poolMax) {
            pool.offer(buf)
        }
    }

    private fun writeLoop() {
        // Silence chunks must be sized by the injection mix's 48 kHz, not the PC's rate. Everything
        // written after resampling is 48 kHz, but the old `sampleRate / 1000 * CHUNK_MS` produced
        // 4410 frames ≈ 100 ms (intended 10 ms) on a 44.1 kHz PC — a 10× too-long silence chunk that
        // pushed the returning audio back 90 ms, one obvious stutter.
        val chunkFrames = 48_000 / 1000 * CHUNK_MS
        val silence = ByteArray(chunkFrames * 4).also { buf ->
            var i = 0
            while (i < buf.size) {
                val v = random.nextInt(7) - 3
                buf[i] = v.toByte()
                buf[i + 1] = (v shr 8).toByte()
                i += 2
            }
        }
        // The writer remembers which track it is writing; on exit it releases that one, not the
        // field. If a stuck write outlives detach's wait, the caller may have re-attached and
        // overwritten the field — releasing by field would break the brand-new channel.
        var owned: AudioTrack? = null
        // True from the first timed-out poll until real audio arrives again. One underrun is
        // counted per idle transition (every timed-out poll used to count, ~20/s while idle).
        var starving = false
        while (running) {
            // Between packets is the only moment a retired track can be released safely: no write in flight.
            releaseRetiredTracks()
            // Re-read the track every round: swapTrack replaces it, and restarting the thread here
            // would drop queued audio (WeChat/QQ would read that as a dead mic).
            val track = this.track ?: break
            owned = track
            // Wait up to STARVE_TIMEOUT_MS for a chunk before declaring a stall; the old poll(10)
            // treated every network jitter gap as silence (see STARVE_TIMEOUT_MS). While already
            // starving, check without waiting so the dither below is written back-to-back, paced
            // only by the blocking write: one 10 ms chunk per 40 ms poll left 30 ms holes, which
            // WeChat/QQ can read as a broken microphone.
            val item = try {
                if (starving) {
                    queue.poll()
                } else {
                    queue.poll(STARVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            } catch (_: InterruptedException) {
                break
            }
            if (item == null) {
                if (!starving) {
                    starving = true
                    underruns++
                    state = if (bytesFed > 0) State.READY else State.WAITING
                }
                // Keep the track continuously fed with dither while the queue is empty (see the
                // class comment: an all-zero capture is "microphone broken" to WeChat). Each
                // chunk is 10 ms and the blocking write paces the loop to the audio clock; the
                // next round picks up real audio as soon as it is queued.
                var offset = 0
                while (offset < silence.size && running) {
                    val n = runCatching {
                        track.write(silence, offset, silence.size - offset, AudioTrack.WRITE_BLOCKING)
                    }.getOrDefault(-1)
                    if (n <= 0) {
                        // The old track being released mid-swap returns an error — not a failure; the next round reads the new track.
                        if (this.track !== track) break
                        Log.w(TAG, "AudioTrack.write(silence) returned $n")
                        failWriter(InjectText.get(R.string.inject_err_write_silence, n))
                        break
                    }
                    offset += n
                }
                continue
            }
            starving = false
            var offset = 0
            while (offset < item.size && running) {
                val n = runCatching {
                    track.write(item, offset, item.size - offset, AudioTrack.WRITE_BLOCKING)
                }.getOrDefault(-1)
                if (n <= 0) {
                    if (this.track !== track) break
                    Log.w(TAG, "AudioTrack.write returned $n")
                    failWriter(InjectText.get(R.string.inject_err_write_audio, n))
                    break
                }
                offset += n
            }
            // Recycle right after writing so feed() can reuse it; steady state allocates nothing.
            recycle(item)
        }
        // Writer exit due to stop/write failure (running=false): release the track it last wrote —
        // no write can be in flight now, the only safe moment. A retake swap leaves running true and
        // never reaches here.
        if (!running) {
            val t = owned
            if (t != null) {
                // A concurrent retake swap may have queued this same track in [retired] before we
                // saw running=false; releasing it twice is a native double free.
                retired.remove(t)
                runCatching { t.stop() }
                runCatching { t.release() }
                Log.i(TAG, "track released by writer")
            }
            // Clear the field only if it still points at this track; never clobber a newer attach's track.
            if (this.track === t) {
                this.track = null
            }
            releaseRetiredTracks()
        }
        Log.i(TAG, "writer stopped, fed=$bytesFed underruns=$underruns")
    }
}
