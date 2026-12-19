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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.ui.MainActivity

/**
 * Foreground service that exists only for the uplink. Why not reuse [PlaybackService]: MediaSessionService
 * stops itself from `onTaskRemoved` whenever nothing is playing — a phone with only sending on would
 * be killed on swipe-away — and claiming a `microphone` type on the media service would tie the mic
 * to playback being on. Keeping the two apart means turning playback off cannot silently drop the mic.
 *
 * `microphone` is a while-in-use type: the system throws `SecurityException` when this is started
 * from the background. That is why [UplinkController] is only reachable from a visible Activity,
 * and why start failures are swallowed into a log line rather than crashing.
 */
class UplinkService : Service() {

    private val tag = "UplinkService"

    companion object {
        private const val CHANNEL_ID = "uplink"
        private const val NOTIFICATION_ID = 0x1002

        /** Starts the service if it is not running. Safe to call when already started. */
        fun ensureRunning(context: Context) {
            runCatching {
                val intent = Intent(context, UplinkService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure {
                Log.w("UplinkService", "start failed: ${it.javaClass.simpleName}: ${it.message}")
            }
        }

        /**
         * Declares the types actually being captured right now. Both may be declared together but
         * never more than that: `mediaProjection` requires actually holding the projection token, and
         * Android 14 throws SecurityException if mic-only declares it — the caller computes this from
         * which lanes are running.
         */
        fun setTypes(useMic: Boolean, useProjection: Boolean) {
            val next = (if (useMic) TYPE_MIC else 0) or (if (useProjection) TYPE_PROJECTION else 0)
            val changed = foregroundTypes != next
            foregroundTypes = next
            // A type change must be re-declared: a foreground service carrying only microphone gets
            // the second uplink lane rejected. Reset ready=false so waiters wait out this re-declare.
            if (changed) {
                foregroundReady = false
                instance?.let { runCatching { it.startForegroundCompat() } }
            }
        }

        /**
         * Whether the service has *really* entered the foreground. `startForegroundService()` only
         * posts the start request to the main thread; the MediaProjection grant callback runs on that
         * same thread, so calling `getMediaProjection()` straight from it fails the platform's
         * `hasRunningForegroundService(uid, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)` check with
         * SecurityException — "tapped allow but nothing started, works on the second try".
         */
        @Volatile
        var foregroundReady: Boolean = false
            private set

        internal fun markForegroundReady() {
            foregroundReady = true
        }

        /**
         * Waits until the service is really in the foreground, at most [timeoutMs]. False = timed out
         * (service not up, or the ROM rejected this foreground type); the caller may continue but
         * `getMediaProjection()` will likely fail — say why, do not stay silent.
         */
        suspend fun awaitForeground(timeoutMs: Long = 2_000): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (foregroundReady) {
                    return true
                }
                kotlinx.coroutines.delay(20)
            }
            return foregroundReady
        }

        private const val TYPE_MIC = 1
        private const val TYPE_PROJECTION = 2

        @Volatile
        private var foregroundTypes = TYPE_MIC

        @Volatile
        private var instance: UplinkService? = null

        fun stop(context: Context) {
            // Once stopped, the previous "in foreground" no longer holds. Reset before stopService:
            // if the next start computes the same types, setTypes will not reset ready to false and
            // waiters would pass immediately, letting getMediaProjection() run on the main thread
            // before the service is foreground again.
            foregroundReady = false
            runCatching { context.stopService(Intent(context, UplinkService::class.java)) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.d(tag, "onCreate")
        instance = this
        createChannel()
        // Cold start via a tile/overlay can skip MainActivity; repair a media volume left at 0
        // by a process killed during 本机外放 here as well (idempotent).
        io.github.mkckr0.audio_share_app.audio.PlaybackCapture.SpeakerMute.recover(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must be foreground within a few seconds of startForegroundService().
        startForegroundCompat()
        // NOT sticky. A `microphone` foreground service may only be started while the app is in the
        // foreground (RECORD_AUDIO is a while-in-use permission, documented in the FGS service-types
        // guide). A sticky restart happens in the background, so startForeground() throws
        // SecurityException, and even if it survived, the AudioRecord and the sender threads are
        // gone with the old process: the notification would keep saying "sending" while nothing
        // captures. Returning NOT_STICKY lets the lane end cleanly and the UI shows "not started" again.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.d(tag, "onDestroy")
        instance = null
        // Reset only "ready", never zero foregroundTypes: on stop-then-immediate-start the new
        // setTypes may already have written its types, and clearing here would erase that intent —
        // the new service would enter foreground with type 0 and getMediaProjection() would fail
        // again. Leaving the types is harmless: an identical next setTypes is a no-op, and the
        // ready=false set here makes waiters wait for onStartCommand again.
        foregroundReady = false
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        val needsMic = foregroundTypes and TYPE_MIC != 0
        val needsProjection = foregroundTypes and TYPE_PROJECTION != 0
        // A sticky restart can land in a process where the permission was revoked in the meantime,
        // and startForeground() then throws. Falling back to an untyped notification keeps the
        // service (and the uplink) alive instead of crashing the app.
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                var type = 0
                if (needsMic) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                if (needsProjection) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                startForeground(NOTIFICATION_ID, notification, type)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && needsProjection) {
                // `microphone` as a foreground type only exists from API 30; on 29 the projection type
                // is the only one this service can legitimately claim.
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
        if (ok.isFailure) {
            Log.w(tag, "typed startForeground failed (${ok.exceptionOrNull()?.javaClass?.simpleName}), retrying untyped")
            runCatching { startForeground(NOTIFICATION_ID, notification) }
        }
        // Only the typed call succeeding means the type was really granted.
        //
        // Falling back to an untyped foreground keeps the service alive, but without the
        // `mediaProjection` type declared, getMediaProjection() still throws SecurityException — do
        // not mark ready, let waiters time out and let the caller tell the user this ROM rejected
        // the foreground type instead of throwing an exception nobody catches.
        if (ok.isSuccess) {
            markForegroundReady()
        } else {
            Log.w(tag, "service is foreground but untyped; MediaProjection will be refused")
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pair)
            .setContentTitle(getString(R.string.uplink_notification_title))
            .setContentText(getString(R.string.uplink_notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) {
            return
        }
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.uplink_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }
}
