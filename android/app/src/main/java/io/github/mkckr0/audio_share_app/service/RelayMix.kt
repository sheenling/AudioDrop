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

/** What the user wants to hear from the room. */
enum class RelayListenMode {
    /** Only the explicitly selected stream. */
    SINGLE,
    /** Every subscribed stream, summed. */
    MIX_ALL,
    /** Only subscribed server-side sources (tone / wav48 / exec); mic and device publishers excluded. */
    SERVER_ONLY,
}

/** Pure mixer output math: sum to Int, then a soft knee limiter into 16-bit range. */
object RelayMix {
    const val SAMPLE_RATE = 48_000
    const val FRAME_MS = 10
    /** Frames per 10 ms mixer tick, per channel. */
    const val FRAME_SAMPLES = 480
    const val OUT_CHANNELS = 2
    /** Interleaved stereo Short count per tick (480 × 2). */
    const val TICK_SHORTS = FRAME_SAMPLES * OUT_CHANNELS
    /** One Opus frame is at most 20 ms (960 samples per channel). */
    const val MAX_DECODE_SAMPLES = 960

    /** Limiter knee at -2.5 dBFS: below it the sum passes untouched. */
    const val KNEE = 24576
    const val CEIL = 32767
    private const val RANGE = CEIL - KNEE

    /**
     * Soft limiter: linear up to [KNEE], then a hyperbolic curve that approaches [CEIL] from below.
     * Monotonic, deterministic (integer arithmetic) and never wraps, even for 16 summed streams.
     */
    fun softLimit(sum: Int): Int {
        val magnitude = if (sum < 0) -sum.toLong() else sum.toLong()
        if (magnitude <= KNEE) return sum
        val excess = magnitude - KNEE
        val compressed = KNEE + (RANGE.toLong() * excess / (excess + RANGE)).toInt()
        val clamped = compressed.coerceAtMost(CEIL)
        return if (sum < 0) -clamped else clamped
    }

    /** Sums [count] stereo ticks (each [TICK_SHORTS] shorts, added as Int) and soft-limits. */
    fun mixToOutput(acc: IntArray, out: ShortArray) {
        val n = minOf(acc.size, out.size)
        for (i in 0 until n) {
            out[i] = softLimit(acc[i]).toShort()
        }
    }
}

/** Stream selection rules for the three listen modes (pure, unit tested). */
object RelayMixSelection {
    private val SERVER_SOURCE_KINDS = setOf("tone", "wav48", "exec")

    /** True for the server-side agent sources (`tone`, `wav48`, `exec`), false for `mic`/`device`. */
    fun isServerSource(sourceKind: String): Boolean = sourceKind.trim().lowercase() in SERVER_SOURCE_KINDS

    /**
     * Stream ids the mixer should render right now, sorted ascending.
     *
     * Only streams that are both present in [streams] and subscribed are eligible. Muted streams
     * never render. [streams] holds `(streamId, sourceKind)` pairs.
     */
    fun select(
        mode: RelayListenMode,
        selectedStreamId: Int,
        streams: List<Pair<Int, String>>,
        subscribed: Set<Int>,
        muted: Set<Int>,
    ): List<Int> {
        val present = streams.filter { (id, _) -> id in subscribed && id !in muted }
        val chosen = when (mode) {
            RelayListenMode.SINGLE -> present.filter { it.first == selectedStreamId }
            RelayListenMode.MIX_ALL -> present
            RelayListenMode.SERVER_ONLY -> present.filter { isServerSource(it.second) }
        }
        return chosen.map { it.first }.sorted()
    }
}

/**
 * Adaptive jitter target for relay streams: starts at [minMs] (60 ms), grows by [STEP_UP_MS] on
 * every underrun / late event up to [maxMs] (250 ms, never above [capMs] = 400 ms) and decays by
 * [STEP_DOWN_MS] per [STABLE_TICKS_DOWN] consecutive clean ticks (5 s at 10 ms ticks) back to
 * [minMs]. Pure state machine so the envelope is unit tested without threads.
 */
class AdaptiveJitter(
    val minMs: Int = 60,
    val maxMs: Int = 250,
    val capMs: Int = 400,
) {
    private val upper = maxMs.coerceIn(minMs, capMs)
    @Volatile
    var targetMs: Int = minMs.coerceIn(minMs, upper)
        private set
    private var stableTicks = 0

    fun onUnderrunOrLate() {
        targetMs = (targetMs + STEP_UP_MS).coerceAtMost(upper)
        stableTicks = 0
    }

    /** A late burst of [gapMs] enlarges the target once it exceeds half of the current target. */
    fun onArrivalGap(gapMs: Int) {
        if (gapMs > targetMs / 2) onUnderrunOrLate()
    }

    fun onStableTick() {
        if (targetMs <= minMs) return
        stableTicks++
        if (stableTicks >= STABLE_TICKS_DOWN) {
            stableTicks = 0
            targetMs = (targetMs - STEP_DOWN_MS).coerceAtLeast(minMs)
        }
    }

    fun reset() {
        targetMs = minMs.coerceAtMost(upper)
        stableTicks = 0
    }

    companion object {
        const val STEP_UP_MS = 20
        const val STEP_DOWN_MS = 1
        const val STABLE_TICKS_DOWN = 500 // 5 s at 10 ms per tick
    }
}
