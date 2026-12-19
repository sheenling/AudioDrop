/*
 *    Pairing, the way VirtuMic does it: from the notification shade. The system's "Pair device with
 *    pairing code" dialog lives in Settings, and the pairing server only listens on
 *    `_adb-tls-pairing._tcp` while that dialog is open — switching back to this app dismisses the
 *    dialog and the listener, so typing the code in an in-app dialog can never work; the shade
 *    floats *over* the dialog and the code is entered there instead. Order (same as VirtuMic's
 *    notification "Port 36897 found. Enter Wi-Fi pairing code:"):
 *        1. foreground service starts mDNS discovery for the pairing service
 *        2. as soon as a port shows up, the notification changes to "port N, enter the pairing code"
 *        3. the six digits are typed straight into the shade (RemoteInput)
 *        4. the service pairs, then runs the same `am instrument` every other route uses
 *    The foreground service is required, not a nicety: discovery takes seconds and the notification
 *    must stay alive while the user is inside the system dialog.
 */

package io.github.mkckr0.audio_share_app.inject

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
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.model.InjectionPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** What the screen polls to show progress without owning the service. */
object PairingSession {

    enum class Stage { IDLE, SEARCHING, AWAITING_CODE, PAIRING, ENABLING, DONE, FAILED }

    @Volatile
    var stage: Stage = Stage.IDLE
        private set

    @Volatile
    var port: Int = 0
        private set

    /**
     * The LAN address adbd advertised. Keeping it matters: VirtuMic dials this address, and the
     * pairing server does not answer on 127.0.0.1 on every ROM, so dropping it here would bring
     * back the ECONNREFUSED this whole flow exists to avoid.
     */
    @Volatile
    var host: String? = null
        private set

    @Volatile
    var detail: String = ""
        private set

    fun beginSearching() {
        stage = Stage.SEARCHING
        port = 0
        host = null
        detail = ""
    }

    fun endpointFound(endpoint: WirelessAdb.Endpoint) {
        port = endpoint.port
        host = endpoint.host
        stage = Stage.AWAITING_CODE
    }

    fun portFound(port: Int) {
        this.port = port
        stage = Stage.AWAITING_CODE
    }

    fun updating(text: String) {
        stage = Stage.PAIRING
        detail = text
    }

    fun finish(stage: Stage, detail: String) {
        this.stage = stage
        this.detail = detail
    }
}

class PairingService : Service() {

    companion object {
        const val ACTION_START = "io.github.mkckr0.audio_share_app.PAIR_START"
        const val ACTION_CODE = "io.github.mkckr0.audio_share_app.PAIR_CODE"
        const val ACTION_CANCEL = "io.github.mkckr0.audio_share_app.PAIR_CANCEL"
        private const val KEY_CODE = "pairing_code"
        private const val CHANNEL_ID = "pairing"
        private const val NOTIFICATION_ID = 0xADB1

        fun start(context: Context) {
            val intent = Intent(context, PairingService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancel(context: Context) {
            // A background startService() throws IllegalStateException on Android 8+; the caller
            // only wants to end the flow, so never let that escape into the caller.
            runCatching {
                context.startService(
                    Intent(context, PairingService::class.java).setAction(ACTION_CANCEL)
                )
            }.onFailure {
                runCatching { context.stopService(Intent(context, PairingService::class.java)) }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var discoveryJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CODE -> {
                // The action may arrive after the process was reaped; make sure we are foreground
                // before doing anything else, or Android 12+ kills the service mid-pairing. When
                // the system refuses the foreground promotion, fail visibly instead of running
                // on as a background-start service that is likely to be killed silently.
                if (!startForegroundCompat(buildNotification(NotificationCompat.PRIORITY_LOW))) {
                    return START_NOT_STICKY
                }
                val code = readCode(intent).orEmpty().trim()
                if (code.length == 6) handleCode(code) else repostCodePrompt()
            }
            ACTION_CANCEL -> {
                stopForegroundCompat()
                stopSelf()
            }
            else -> discover()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        discoveryJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * A reply that is not six digits cannot be sent to adbd. If the prompt is still up (the usual
     * case: the user typed too few digits), re-post the same code request instead of restarting
     * the up-to-five-minute port search; only search again when the port is already lost (e.g.
     * the reply arrived after process death, so the in-memory port is gone).
     */
    private fun repostCodePrompt() {
        if (PairingSession.port > 0) {
            PairingSession.portFound(PairingSession.port)
            notify(buildCodeRequest(PairingSession.port))
        } else {
            discover()
        }
    }

    // --- step 1+2: find the port, then ask for the code in the shade ---------------------------

    private fun discover() {
        if (!startForegroundCompat(buildNotification(NotificationCompat.PRIORITY_LOW))) {
            return
        }
        PairingSession.beginSearching()
        discoveryJob?.cancel()
        discoveryJob = scope.launch {
            // adbd only listens on `_adb-tls-pairing` while the system dialog is open, and the user
            // needs time to walk there from this app. So poll for a few minutes instead of giving
            // up after one 25 s window: the notification stays up and turns into the code prompt
            // the moment the dialog appears.
            var endpoint: WirelessAdb.Endpoint? = null
            val deadline = System.currentTimeMillis() + 5 * 60_000
            while (endpoint == null && System.currentTimeMillis() < deadline && isActive) {
                endpoint = WirelessAdb.findPairingEndpoint(this@PairingService, 10_000)
            }
            if (endpoint == null) {
                PairingSession.finish(PairingSession.Stage.FAILED, getString(R.string.pair_no_port))
                stopForegroundCompat()
                notify(buildFailed(getString(R.string.pair_no_port)))
                stopSelf()
                return@launch
            }
            PairingSession.endpointFound(endpoint)
            notify(buildCodeRequest(endpoint.port))
        }
    }

    // --- step 3+4: pair, then enable injection --------------------------------------------------

    private fun handleCode(code: String) {
        PairingSession.updating(getString(R.string.self_busy))
        notify(buildNotification(NotificationCompat.PRIORITY_LOW))
        scope.launch {
            val endpoint = WirelessAdb.Endpoint(PairingSession.port, PairingSession.host)
                .takeIf { it.port > 0 }
            val result = if (endpoint != null) {
                WirelessAdb.pair(this@PairingService, endpoint, code)
            } else {
                // The user replied after a restart; re-discover and pair on the fresh port.
                val fresh = WirelessAdb.findPairingEndpoint(this@PairingService, 8000)
                if (fresh != null) {
                    PairingSession.endpointFound(fresh)
                    WirelessAdb.pair(this@PairingService, fresh, code)
                } else {
                    Result.failure(IllegalStateException(getString(R.string.pair_no_port)))
                }
            }
            if (result.isFailure) {
                val message = WirelessAdb.lastError ?: result.exceptionOrNull()?.message.orEmpty()
                PairingSession.finish(PairingSession.Stage.FAILED, message)
                stopForegroundCompat()
                notify(buildFailed(message))
                stopSelf()
                return@launch
            }

            InjectionPrefs(this@PairingService).everPaired = true
            PairingSession.finish(PairingSession.Stage.ENABLING, getString(R.string.notif_pair_progress_enable))
            notify(buildNotification(NotificationCompat.PRIORITY_LOW))

            val enabled = InjectionChannel.start(this@PairingService, Channel.WIRELESS)
            if (enabled.isSuccess) {
                PairingSession.finish(PairingSession.Stage.DONE, "")
                // Drop the foreground state first, then post the result: a removed foreground
                // notification would take the "success" notification with it.
                stopForegroundCompat()
                notify(buildDone())
                stopSelf()
            } else {
                PairingSession.finish(PairingSession.Stage.FAILED, enabled.exceptionOrNull()?.message.orEmpty())
                stopForegroundCompat()
                notify(buildFailed(enabled.exceptionOrNull()?.message.orEmpty()))
                stopSelf()
            }
        }
    }

    // --- notification --------------------------------------------------------------------------

    private fun buildNotification(priority: Int): Notification {
        val title = when (PairingSession.stage) {
            PairingSession.Stage.SEARCHING -> getString(R.string.notif_pair_title)
            PairingSession.Stage.ENABLING -> getString(R.string.notif_pair_title_progress)
            else -> getString(R.string.notif_pair_title)
        }
        val text = when (PairingSession.stage) {
            PairingSession.Stage.SEARCHING -> getString(R.string.notif_pair_progress)
            PairingSession.Stage.ENABLING -> getString(R.string.notif_pair_progress_enable)
            PairingSession.Stage.AWAITING_CODE ->
                getString(R.string.notif_pair_text, PairingSession.port)
            else -> getString(R.string.notif_pair_progress)
        }
        val builder = base(priority)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        // While searching, offer the Settings shortcut right in the shade: the pairing dialog has to
        // be opened by hand, and this saves the user from hunting for Developer options.
        if (PairingSession.stage == PairingSession.Stage.SEARCHING) {
            val open = PendingIntent.getActivity(
                this,
                3,
                wirelessDebuggingIntent(),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                R.drawable.ic_stat_pair,
                getString(R.string.label_open_wireless_debugging),
                open,
            )
        }
        return builder.build()
    }

    /** Best-effort deep link; wireless debugging has no public action, so fall back to the developer list. */
    private fun wirelessDebuggingIntent(): Intent {
        val direct = Intent().setComponent(
            android.content.ComponentName(
                "com.android.settings",
                "com.android.settings.Settings\$WirelessDebuggingActivity",
            )
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { packageManager.resolveActivity(direct, 0) }.getOrNull() != null) {
            return direct
        }
        return Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun buildCodeRequest(port: Int): Notification {
        val remote = RemoteInput.Builder(KEY_CODE)
            .setLabel(getString(R.string.notif_pair_action_reply))
            .setAllowFreeFormInput(true)
            .build()
        val reply = PendingIntent.getService(
            this,
            1,
            Intent(this, PairingService::class.java).setAction(ACTION_CODE),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val action = NotificationCompat.Action.Builder(
            R.drawable.ic_stat_pair,
            getString(R.string.notif_pair_action_reply),
            reply,
        ).addRemoteInput(remote).build()

        val text = getString(R.string.notif_pair_text, port)
        return base(NotificationCompat.PRIORITY_HIGH)
            .setContentTitle(getString(R.string.notif_pair_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .addAction(action)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .build()
    }

    private fun buildDone(): Notification {
        val text = getString(R.string.notif_pair_done)
        return base(NotificationCompat.PRIORITY_DEFAULT)
            .setContentTitle(getString(R.string.notif_pair_title_ok))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .build()
    }

    private fun buildFailed(message: String): Notification {
        val reply = PendingIntent.getService(
            this,
            2,
            Intent(this, PairingService::class.java).setAction(ACTION_START),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val action = NotificationCompat.Action.Builder(
            R.drawable.ic_stat_pair,
            getString(R.string.notif_pair_action_retry),
            reply,
        ).build()
        return base(NotificationCompat.PRIORITY_HIGH)
            .setContentTitle(getString(R.string.notif_pair_title_fail))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .addAction(action)
            .build()
    }

    private fun base(priority: Int): NotificationCompat.Builder =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pair)
            .setOnlyAlertOnce(true)
            .setPriority(priority)
            .setAutoCancel(false)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

    private fun notify(notification: Notification) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, notification)
    }

    /**
     * Enters the foreground with the connectedDevice type.
     *
     * Android 14+ can reject the type (e.g. a reply PendingIntent delivered in the background after
     * process death). That used to be logged and ignored, leaving a background-start service that
     * the system can kill mid-pairing while the UI (a process-static session) never sees a terminal
     * state. Now a refusal is reported: the session becomes FAILED, a failure notification is
     * posted, and the service stops. Returns true when the service really is foreground.
     */
    private fun startForegroundCompat(notification: Notification): Boolean {
        val result = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
        result.onFailure {
            android.util.Log.w("PairingService", "startForeground failed: ${it.message}")
            val message = getString(R.string.notif_pair_fg_failed)
            PairingSession.finish(PairingSession.Stage.FAILED, message)
            runCatching { notify(buildFailed(message)) }
            stopSelf()
        }
        return result.isSuccess
    }

    private fun stopForegroundCompat() {
        // minSdk is 24, so STOP_FOREGROUND_REMOVE exists unconditionally; the old version gate was
        // unreachable and lint flagged it.
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun readCode(intent: Intent): String? {
        val results = RemoteInput.getResultsFromIntent(intent) ?: return null
        return results.getCharSequence(KEY_CODE)?.toString()
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_pair_channel_title),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)
    }
}
