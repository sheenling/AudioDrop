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
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.model.AppSettingsKeys
import io.github.mkckr0.audio_share_app.model.appSettingsDataStore
import io.github.mkckr0.audio_share_app.model.getBoolean
import kotlinx.coroutines.flow.first

/**
 * Shared pieces of the two ARP/1-family clients: the cloud relay ([RelayClient], ARP/1 over TLS)
 * and Direct LAN ([DirectClient], ADP/1 over plain TCP). Both send the same frames, keep the same
 * publish metadata and a bounded priority write queue, so these live in one place instead of
 * being copied per client.
 */

/** What a client wants to publish. `sourceKind` is "mic" or "device". */
data class PublishConfig(
    val channels: Int,
    val bitrateBps: Int,
    val label: String,
    val sourceKind: String,
    val frameMs: Int = 10,
)

/** Snapshot of a client's link counters (both clients expose the same fields). */
data class PeerLinkStats(
    val rttMs: Int = -1,
    val txFrames: Long = 0,
    val txMedia: Long = 0,
    val rxFrames: Long = 0,
    val rxMedia: Long = 0,
    val mediaDropped: Long = 0,
    val txBytes: Long = 0,
    val rxBytes: Long = 0,
    val queuedMs: Int = 0,
)

internal fun describeNetError(where: String, t: Throwable): String {
    val detail = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    return "$where failed: $detail"
}

/**
 * Bounded priority write queue of one client session: control frames first, then a bounded media
 * queue (20 frames ≈ 200 ms; overflow drops the oldest media frame and counts it). Both the
 * cloud writer and the Direct writer drain it and are single-writer by construction.
 *
 * [controlCap] bounds the control queue too: a peer that floods PINGs while never reading (or a
 * writer stuck on a blocking socket write) must not grow memory without limit; on overflow
 * [onOverflow] closes the session. Closing the session must call [wake] so [takeNext] returns.
 */
internal class SessionWriteQueue(
    private val isClosed: () -> Boolean,
    private val onOverflow: (String) -> Unit,
    private val mediaCap: Int = MEDIA_QUEUE_CAP,
    private val controlCap: Int = CONTROL_QUEUE_CAP,
) {
    private val lock = Object()
    private val controlQueue = ArrayDeque<Any>()
    private val mediaQueue = ArrayDeque<ByteArray>()

    fun enqueueControl(frame: ByteArray) {
        var overflow = false
        synchronized(lock) {
            if (isClosed()) return
            if (controlQueue.size >= controlCap) {
                overflow = true
            } else {
                controlQueue.addLast(frame)
                lock.notifyAll()
            }
        }
        if (overflow) onOverflow("too many queued control frames")
    }

    /** Queues a terminal ERROR frame followed by a close sentinel (flushed before closing). */
    fun enqueueErrorAndClose(frame: ByteArray) {
        synchronized(lock) {
            if (isClosed()) return
            // Terminal ERROR must go out promptly even when the control queue is full.
            controlQueue.addLast(frame)
            controlQueue.addLast(CLOSE_SENTINEL)
            lock.notifyAll()
        }
    }

    /** @return QUEUED normally, DROPPED when the oldest queued frame had to go, CLOSED when shut. */
    fun enqueueMedia(frame: ByteArray): RelaySendResult {
        synchronized(lock) {
            if (isClosed()) return RelaySendResult.CLOSED
            var dropped = false
            while (mediaQueue.size >= mediaCap) {
                mediaQueue.removeFirst()
                dropped = true
            }
            mediaQueue.addLast(frame)
            lock.notifyAll()
            return if (dropped) RelaySendResult.DROPPED else RelaySendResult.QUEUED
        }
    }

    /** Next control frame (or close sentinel), else next media frame; null once closed. */
    fun takeNext(): Any? {
        synchronized(lock) {
            while (!isClosed() && controlQueue.isEmpty() && mediaQueue.isEmpty()) {
                try {
                    lock.wait(200)
                } catch (_: InterruptedException) {
                    break
                }
            }
            if (isClosed()) return null
            return controlQueue.removeFirstOrNull() ?: mediaQueue.removeFirstOrNull()
        }
    }

    fun queuedMs(): Int = synchronized(lock) { mediaQueue.size * 10 }

    fun clearMedia() {
        synchronized(lock) { mediaQueue.clear() }
    }

    fun clearAll() {
        synchronized(lock) {
            controlQueue.clear()
            mediaQueue.clear()
            lock.notifyAll()
        }
    }

    fun wake() {
        synchronized(lock) { lock.notifyAll() }
    }

    companion object {
        const val MEDIA_QUEUE_CAP = 20 // ≈ 200 ms at 10 ms frames
        const val CONTROL_QUEUE_CAP = 256
        val CLOSE_SENTINEL = Any()
    }
}

/**
 * Wi-Fi high-performance locks following the existing `wifi_high_perf` setting, shared by
 * [RelayService] and [DirectService]. Callers collect before installing under their session lock
 * so a teardown that wins the race can release them again (no leak).
 */
internal object WifiLockHelper {
    @Suppress("DEPRECATION")
    suspend fun collect(app: Context, role: String): List<WifiManager.WifiLock> {
        val settings = runCatching { app.appSettingsDataStore.data.first() }.getOrNull() ?: return emptyList()
        val enabled = settings[booleanPreferencesKey(AppSettingsKeys.WIFI_HIGH_PERF)]
            ?: app.getBoolean(R.bool.default_wifi_high_perf)
        if (!enabled) return emptyList()
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return emptyList()
        val locks = mutableListOf<WifiManager.WifiLock>()
        fun acquire(mode: Int, name: String) {
            runCatching {
                wifi.createWifiLock(mode, "AudioDrop:$role-$name")
                    .apply { setReferenceCounted(false) }
                    .also {
                        it.acquire()
                        locks += it
                    }
            }.onFailure { Log.w("WifiLockHelper", "wifi lock $name failed: ${it.message}") }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            acquire(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "low-latency")
        }
        acquire(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "screen-off")
        return locks
    }

    fun release(locks: List<WifiManager.WifiLock>) {
        for (lock in locks) runCatching { lock.release() }
    }
}
