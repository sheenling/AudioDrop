/*
 *    The floating ball — what the "floating ball" switch in Settings actually draws. The
 *    SYSTEM_ALERT_WINDOW grant itself displays nothing ("may draw over others"), so this service
 *    draws the dot and expands a panel on tap:
 *        tap       expand / collapse the panel (connection, injection, sound mode, speaker volume,
 *                  injection gain, start/stop)
 *        drag      move; snaps to the nearest edge on release, position remembered
 *        long-press  hide the ball (re-enable from Settings)
 *    It is a specialUse foreground service: without that type Android 12+ tears overlays down. The
 *    notification is only the service's credential. The panel does not take input focus
 *    (FLAG_NOT_FOCUSABLE) so it never blocks the keyboard of the app behind it; the cost is
 *    buttons and sliders only, no text input.
 */

package io.github.mkckr0.audio_share_app.service

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Insets
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.audio.MicCapture
import io.github.mkckr0.audio_share_app.inject.Channel
import io.github.mkckr0.audio_share_app.inject.InjectRuntime
import io.github.mkckr0.audio_share_app.inject.InjectionChannel
import io.github.mkckr0.audio_share_app.model.AudioMode
import io.github.mkckr0.audio_share_app.model.InjectionPrefs
import io.github.mkckr0.audio_share_app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.max
class FloatingService : Service() {

    companion object {
        private const val TAG = "FloatingBall"
        private const val CHANNEL_ID = "floating"
        private const val NOTIFICATION_ID = 0xF10A
        private const val ACTION_HIDE = "io.github.mkckr0.audio_share_app.FLOAT_HIDE"

        const val PREFS = "floating_ball"
        const val KEY_X = "x"
        const val KEY_Y = "y"

        /**
         * Which edge: -1 left, +1 right, 0 unknown (records from before m52). An absolute x alone is
         * not enough — written in landscape it reads back off-screen in portrait and the ball
         * vanishes; side and vertical fraction are screen-size independent, [KEY_X]/[KEY_Y] remain
         * only as a legacy fallback.
         */
        const val KEY_SIDE = "side"
        const val KEY_YF = "y_frac"

        /** The three send panel choices, matching the Home send card one to one. */
        private const val SEND_MIC = 0
        private const val SEND_OUT = 1
        private const val SEND_BOTH = 2

        // Same light/cool palette as the app: teal for "live", sky for "playing", slate for idle.
        // The ball is drawn on top of other apps, so it has to stay legible on any wallpaper — the
        // white stroke and the gradient blend keep it visible without going back to a dark blob.
        private const val COLOR_IDLE = 0xFF8B8D98.toInt()      // slate9
        private const val COLOR_INJECT = 0xFF0D9B8A.toInt()    // teal10
        private const val COLOR_ERROR = 0xFFCE2C31.toInt()     // red11
        private const val COLOR_PLAYING = 0xFF00749E.toInt()   // sky11
        private const val COLOR_SEND = 0xFF7C3AED.toInt()      // violet — phone sending to the PC
        private const val ACCENT = 0xFF00756A.toInt()          // teal11 — white text reads on it

        // Panel surface: white card, slate text, sky tint for the inactive chips.
        private const val PANEL_BG = 0xF7FFFFFF.toInt()
        private const val PANEL_TEXT = 0xFF1C2024.toInt()      // slate12
        private const val PANEL_MUTED = 0xFF60646C.toInt()     // slate11
        private const val CHIP_IDLE = 0xFFF1FAFD.toInt()       // sky2
        private const val CHIP_SELECTED = 0xFFE0F8F3.toInt()   // teal3
        private const val PANEL_BORDER = 0x1A1C2024.toInt()
        private const val LIVE_TEXT = 0xFF00756A.toInt()       // teal11
        private const val ERROR_TEXT = 0xFFCE2C31.toInt()

        /** Window size = touch area. 48 dp is Material's minimum touch target (~9 mm). */
        private const val TOUCH_DP = 48

        /** The visible circle, smaller than the touch area so it looks like a system dot, not a card. */
        private const val VISUAL_DP = 40

        /** How long a still finger must stay before it counts as "hide" instead of a tap. */
        private const val LONG_PRESS_MS = 700L

        /** Idle time after a drag before the ball tucks itself half off the edge. */
        private const val TUCK_AFTER_MS = 2500L

        /** How faint the parked sliver is: visible enough to find, quiet enough not to distract. */
        private const val TUCK_ALPHA = 0.45f

        /** True when the user granted the overlay permission AND did not hide the ball last time. */
        fun canShow(context: Context): Boolean =
            Settings.canDrawOverlays(context) &&
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false)

        fun show(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("enabled", true).apply()
            val intent = Intent(context, FloatingService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { Log.w(TAG, "start failed: ${it.message}") }
        }

        fun hide(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("enabled", false).apply()
            runCatching { context.stopService(Intent(context, FloatingService::class.java)) }
        }
    }

    private var windowManager: WindowManager? = null

    private var ball: View? = null
    private var ballParams: WindowManager.LayoutParams? = null

    private var panel: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var expanded = false

    private var connectText: TextView? = null
    private var injectText: TextView? = null
    private var injectButton: TextView? = null
    private var modeButtons: Map<AudioMode, TextView> = emptyMap()
    private var volumeBar: SeekBar? = null
    private var gainBar: SeekBar? = null
    private var volumeLabel: TextView? = null
    private var gainLabel: TextView? = null
    private var startButton: TextView? = null
    private var sendText: TextView? = null
    private var sendButtonsRef: Map<Int, TextView> = emptyMap()
    private var receiveText: TextView? = null

    private var controller: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null

    /** Invalidates in-flight controller builds; releaseController increments it. */
    private var controllerGeneration = 0

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { InjectionPrefs(this) }

    /** For starting injection from the ball: `InjectionChannel.start()` suspends and must not hold the main thread. */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var running = true

    private var lastColor = 0

    /** Tick counter for the permission patrol (one hop per 700 ms). */
    private var ticks = 0

    /** Display density at addBall time: a display-size (density) change requires rebuilding the ball in new dp. */
    private var ballDensity = 0f

    /** Guards the seek bars while their progress is written from code instead of the user. */
    private var binding = false

    /** A tap made while the panel just expanded and the controller was not ready yet, replayed once built; null = none pending. */
    private var pendingReceiving: Boolean? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        if (!Settings.canDrawOverlays(this)) {
            // Started with startForegroundService(), so the system still expects a startForeground()
            // call even when we are about to give up — skipping it throws
            // ForegroundServiceDidNotStartInTimeException and kills the process.
            startForegroundCompat()
            Log.w(TAG, "overlay permission missing; stopping")
            stopSelf()
            return
        }
        // Overlay first, foreground second. Android 15 narrowed the SYSTEM_ALERT_WINDOW exemption:
        // an app holding that permission may only start a foreground service from the background if
        // it already has a visible overlay. This service restarts with START_STICKY, which is a
        // background start, so the old order (startForeground, then addBall) could throw
        // ForegroundServiceStartNotAllowedException on Android 15.
        addBall()
        if (!startForegroundCompat()) {
            // The startForegroundService() contract went unfulfilled: in ~10 s the system kills the
            // process with ForegroundServiceDidNotStartInTimeException. Better to remove the window
            // and stop ourselves — the user sees the ball vanish, not a crash.
            ball?.let { v -> runCatching { windowManager?.removeView(v) } }
            ball = null
            stopSelf()
            return
        }
        startTicker()
        registerDisplayListener()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HIDE) {
            // Hiding from the notification must also clear the "user wants it shown" preference, or
            // the Settings switch stays on and the ball returns next app open (MainActivity relaunches
            // it per canShow).
            hide(this)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        unregisterDisplayListener()
        ioScope.cancel()
        handler.removeCallbacksAndMessages(null)
        xAnimator?.cancel()
        collapse()
        ball?.let { v -> runCatching { windowManager?.removeView(v) } }
        ball = null
        super.onDestroy()
    }

    // --- the ball ------------------------------------------------------------------------------

    private fun addBall() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val stored = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val w = screenWidth()
        val h = screenHeight()
        ballDensity = resources.displayMetrics.density

        // Side first; for old records without one, judge the nearer edge from the stored absolute x — both paths land on an edge.
        val side = when (stored.getInt(KEY_SIDE, 0)) {
            -1, 1 -> stored.getInt(KEY_SIDE, 0)
            else -> {
                val oldX = stored.getInt(KEY_X, dp(8))
                if (oldX + dp(TOUCH_DP) / 2 < w / 2) -1 else 1
            }
        }
        // Vertical position stored as a fraction: a ball parked in portrait reappears at the same
        // relative height in landscape instead of falling off-screen by stale pixels.
        val yFraction = stored.getFloat(KEY_YF, -1f)
        val yRaw = if (yFraction >= 0f) {
            (yFraction * h).toInt()
        } else {
            stored.getInt(KEY_Y, dp(240))
        }

        // TOUCH_DP is the window (and therefore the tap area): Material's minimum touch target is
        // 48 dp / ~9 mm, so the ball may look smaller than it reacts. VISUAL_DP is the white circle.
        val lp = WindowManager.LayoutParams(
            dp(TOUCH_DP),
            dp(TOUCH_DP),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = absoluteTopLeft()
            x = edgeX(side, w, dp(TOUCH_DP))
            y = clampY(yRaw, dp(TOUCH_DP), h)
        }
        ballParams = lp
        dockSide = side

        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_float_ball)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = ballBackground(COLOR_IDLE)
        }
        val container = FrameLayout(this).apply {
            addView(
                icon,
                FrameLayout.LayoutParams(dp(VISUAL_DP), dp(VISUAL_DP), Gravity.CENTER)
            )
        }

        container.setOnTouchListener(DragListener(container, lp))

        runCatching { wm.addView(container, lp) }
            .onFailure {
                Log.w(TAG, "addView failed: ${it.message}")
                // onCreate() has not called startForeground() yet at this point (the ball is added
                // first). Stopping without it would trip the "did not start in time" kill, so enter
                // the foreground purely so the stop is legal.
                runCatching { startForegroundCompat() }
                stopSelf()
                return
            }
        ball = container

        dockedX = lp.x
        scheduleEdgeHide()
    }

    /**
     * One gesture handler for all three actions, because the two stock listeners fight each other:
     * with `setOnLongClickListener` registered, holding still for half a second mid-drag fired the
     * long press and hid the ball, which is exactly the "nudge it and it disappears" the user hit.
     * Here a drag cancels the long-press timer explicitly.
     */
    private inner class DragListener(
        private val view: View,
        private val lp: WindowManager.LayoutParams,
    ) : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private var longFired = false
        private var wasTucked = false

        /** Whether the panel was open at press time: decides if this tap means "close" or "open". */
        private var expandedAtDown = false

        /** Owned by the listener so it can clear [longFired] on the same instance the UP sees. */
        private val longPress = Runnable {
            longFired = true
            Toast.makeText(this@FloatingService, R.string.float_hidden_toast, Toast.LENGTH_SHORT).show()
            hide(this@FloatingService)
        }

        /**
         * Commits `updateViewLayout` at most once per vsync while dragging. Calling it on every
         * ACTION_MOVE is a Binder transaction to system_server — 120 window relayouts per second on a
         * 120 Hz panel, wasted work on the main thread and in WMS. Only the latest coordinates are
         * recorded and committed on the next frame; [finishDrag] still commits the final position
         * synchronously on release.
         */
        private var moveScheduled = false

        private fun scheduleMove(v: View) {
            if (moveScheduled) return
            moveScheduled = true
            v.postOnAnimation {
                moveScheduled = false
                if (running) runCatching { windowManager?.updateViewLayout(v, lp) }
            }
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    handler.removeCallbacks(edgeHideRunnable)
                    downX = e.rawX
                    downY = e.rawY
                    expandedAtDown = expanded
                    // Pressing a tucked ball slides it back to the edge first; this drag must start
                    // from the post-slide position, or the finger and ball stay half a ball apart
                    // (it used to jump once and then stay offset for the whole drag).
                    wasTucked = tucked
                    startX = if (wasTucked) dockedX else lp.x
                    startY = lp.y
                    moved = false
                    longFired = false
                    // Touching a tucked ball pulls it back out first, like the system assistive dot.
                    untuck()
                    handler.postDelayed(longPress, LONG_PRESS_MS)
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && hypot(dx, dy) > dp(8)) {
                        moved = true
                        if (wasTucked) {
                            // The slide-out animation and the finger were fighting over lp.x: now that
                            // this is definitely a drag, land on the edge immediately so the rest tracks 1:1.
                            xAnimator?.cancel()
                            lp.x = dockedX
                        }
                        if (expanded) collapse()
                        // Moving means this is a drag, not a long press.
                        handler.removeCallbacks(longPress)
                    }
                    if (moved) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        scheduleMove(v)
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPress)
                    if (moved) {
                        finishDrag(v)
                    } else if (!longFired) {
                        togglePanel(expandedAtDown)
                    }
                    return true
                }

                // A second finger down / first finger up means ACTION_UP never arrives; the ball would
                // stall mid-drag and never dock. Treat lifting the tracked finger as release.
                MotionEvent.ACTION_POINTER_UP -> {
                    if (e.getPointerId(e.actionIndex) == e.getPointerId(0)) {
                        handler.removeCallbacks(longPress)
                        if (moved) {
                            finishDrag(v)
                        } else if (!longFired) {
                            togglePanel(expandedAtDown)
                        }
                    }
                    return true
                }

                // A system-interrupted touch (incoming call, another window steals focus) must also
                // dock, else the ball stays mid-drag, possibly half off-screen.
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    if (moved) finishDrag(v)
                    return true
                }
            }
            return false
        }

        private fun finishDrag(v: View) {
            dock(lp.x + lp.width / 2 < screenWidth() / 2)
            lp.y = clampY(lp.y)
            runCatching { windowManager?.updateViewLayout(v, lp) }
            persist()
            scheduleEdgeHide()
        }
    }

    // --- docking / edge tuck --------------------------------------------------------------------

    /** Snapped, fully visible x. [tuck] slides it half off this same edge. */
    private var dockedX = 0
    private var tucked = false

    /**
     * Which edge the ball belongs to: -1 left, +1 right. Kept separately from [dockedX] because
     * that value is meaningless after the screen changes size — the side is the only thing that
     * survives a rotation.
     */
    private var dockSide: Int? = null

    private var xAnimator: ValueAnimator? = null

    private val edgeHideRunnable = Runnable {
        if (running && !expanded) tuck()
    }

    /** Snap to the nearer side, fully visible. */
    private fun dock(leftSide: Boolean) {
        val lp = ballParams ?: return
        val side = if (leftSide) -1 else 1
        dockSide = side
        dockedX = edgeX(side, screenWidth(), lp.width)
        tucked = false
        fadeBall(1f)
        animateX(dockedX)
    }

    /**
     * Half of the circle goes into the unusable band of that edge, the way iOS AssistiveTouch and
     * MIUI's own ball behave: less obstruction, still one tap away. The remaining sliver is inside
     * the window, so it stays touchable — no extra view needed. The sliver is faded to
     * [TUCK_ALPHA], otherwise the cut half looks like a rendering bug rather than a parked ball.
     *
     * The hidden half is anchored to the *safe* edge, not the physical one. Past a display cutout
     * or a side-mounted navigation bar the pixels are missing or covered by SystemUI, so without
     * the inset the visible sliver would park inside that band and become invisible and
     * untouchable — the ball would look like it vanished 2.5 s after a drag on a notched phone in
     * landscape. On a normal portrait phone both side insets are 0 and nothing changes.
     */
    private fun tuck() {
        val lp = ballParams ?: return
        val w = screenWidth()
        val side = dockSide ?: if (dockedX + lp.width / 2 < w / 2) -1 else 1
        dockSide = side
        tucked = true
        fadeBall(TUCK_ALPHA)
        animateX(tuckedX(side, w, lp.width))
    }

    private fun untuck() {
        if (!tucked) return
        tucked = false
        fadeBall(1f)
        animateX(dockedX)
    }

    private fun fadeBall(target: Float) {
        val view = ball ?: return
        view.animate().alpha(target).setDuration(160).start()
    }

    private fun scheduleEdgeHide() {
        handler.removeCallbacks(edgeHideRunnable)
        handler.postDelayed(edgeHideRunnable, TUCK_AFTER_MS)
    }

    private fun animateX(targetX: Int) {
        val lp = ballParams ?: return
        val view = ball ?: return
        // Two animators writing lp.x would overwrite each other (a tuck animation may be running) — the new one cancels the old.
        xAnimator?.cancel()
        xAnimator = null
        val from = lp.x
        if (from == targetX) return
        xAnimator = ValueAnimator.ofInt(from, targetX).apply {
            duration = 160
            addUpdateListener {
                lp.x = it.animatedValue as Int
                runCatching { windowManager?.updateViewLayout(view, lp) }
            }
            start()
        }
    }

    // --- size changes ---------------------------------------------------------------------------

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}

        // Rotation, resolution/display-size changes and fold/unfold all land here. Configuration
        // callbacks are unreliable on some custom ROMs for processes without an Activity; display
        // callbacks are per-display, so using both together is what holds.
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                handler.post { applyMetricsSoon() }
            }
        }
    }

    /**
     * Recomputes once immediately after a size change, then confirms 200 ms later. When the
     * configuration/display callbacks arrive, `currentWindowMetrics` occasionally still reports the
     * old size (some ROMs switch a frame late) — the first pass would fingerprint the stale size with
     * no callback left to correct it, stranding the ball. The second pass sees a different fingerprint
     * and fixes it; an unchanged size returns immediately at no cost.
     */
    private fun applyMetricsSoon() {
        applyMetrics()
        handler.postDelayed({ applyMetrics() }, 200)
    }

    private fun registerDisplayListener() {
        runCatching {
            (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
                ?.registerDisplayListener(displayListener, handler)
        }.onFailure { Log.w(TAG, "display listener failed: ${it.message}") }
    }

    private fun unregisterDisplayListener() {
        runCatching {
            (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
                ?.unregisterDisplayListener(displayListener)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyMetricsSoon()
    }

    private var lastMetrics = 0L
    private var panelFitRetries = 0

    /**
     * Screen size changed: return the ball to its original side's edge, scale its vertical position
     * into the new height, and reposition the open panel. Without this, a landscape-right x (2344)
     * is off-screen in portrait (1080 wide) — invisible and untouchable — while a portrait-right x in
     * a wider landscape lands mid-screen, looking adrift.
     */
    private fun applyMetrics() {
        if (!running) return
        val lp = ballParams ?: return
        val view = ball ?: return
        // A display-size (density) change leaves the window's pixel size untouched, so the fingerprint
        // misses it — but paddings are dp-based and the ball must be rebuilt at the new density or the
        // touch area no longer matches the dot.
        if (resources.displayMetrics.density != ballDensity) {
            rebuildBall()
            return
        }
        val w = screenWidth()
        val h = screenHeight()
        val insets = safeInsets()
        // DisplayListener also fires on refresh-rate changes; do nothing when nothing changed. The
        // cutout swaps sides between 90°/270° (same w×h, left/right insets swapped), so insets are
        // part of the same fingerprint.
        val signature = (w.toLong() shl 48) or (h.toLong() shl 32) or
            (insets.left.toLong() shl 24) or (insets.top.toLong() shl 16) or
            (insets.right.toLong() shl 8) or insets.bottom.toLong()
        if (signature == lastMetrics) return
        lastMetrics = signature

        val side = dockSide ?: if (lp.x + lp.width / 2 < w / 2) -1 else 1
        dockSide = side
        xAnimator?.cancel()
        xAnimator = null
        dockedX = edgeX(side, w, lp.width)
        val newX = if (tucked) tuckedX(side, w, lp.width) else dockedX
        val newY = clampY(lp.y, lp.height, h)
        if (newX != lp.x || newY != lp.y) {
            lp.x = newX
            lp.y = newY
            runCatching { windowManager?.updateViewLayout(view, lp) }
        }
        if (expanded) {
            positionPanel()
            layoutPanel()
        }
        persist()
    }

    /** Stores the docked position, not the mid-drag one: the ball always comes back against an edge. */
    private fun persist() {
        val lp = ballParams ?: return
        val h = screenHeight()
        val yFraction = if (h > 0) lp.y.toFloat() / h else 0f
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_X, dockedX)
            .putInt(KEY_Y, lp.y)
            .putInt(KEY_SIDE, dockSide ?: 0)
            .putFloat(KEY_YF, yFraction)
            .apply()
    }

    /** Display size (density) changed: rebuild the ball in new dp. addBall re-reads prefs, so persist the current position first. */
    private fun rebuildBall() {
        val old = ball ?: return
        persist()
        xAnimator?.cancel()
        xAnimator = null
        tucked = false
        runCatching { windowManager?.removeView(old) }
        ball = null
        addBall()
        if (expanded) {
            positionPanel()
            layoutPanel()
        }
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        runCatching { startActivity(intent) }
            .onFailure { Log.w(TAG, "openApp failed: ${it.message}") }
    }

    // --- the panel -----------------------------------------------------------------------------

    /**
     * On tap, if the panel was already open at press time, this tap means "close". The panel itself
     * receives ACTION_OUTSIDE and collapses first, so the state at release cannot be used — the old
     * 250 ms timestamp re-opened the just-collapsed panel on any release slower than 250 ms (but
     * faster than the 700 ms long-press).
     */
    private fun togglePanel(wasExpanded: Boolean) {
        if (wasExpanded) {
            if (expanded) collapse()
        } else {
            expand()
        }
    }

    private fun expand() {
        val wm = windowManager ?: return
        // An open panel needs the ball fully on screen, or the panel would be positioned off the edge.
        handler.removeCallbacks(edgeHideRunnable)
        if (tucked) {
            tucked = false
            fadeBall(1f)
            xAnimator?.cancel()
            xAnimator = null
            ballParams?.let { it.x = dockedX }
            ball?.let { b -> ballParams?.let { p -> runCatching { wm.updateViewLayout(b, p) } } }
        }
        val lp = panelParams ?: createPanelParams()
        val view = panel ?: buildPanel().also { panel = it }

        ensureController()
        positionPanel()
        runCatching { wm.addView(view, lp) }.onFailure {
            Log.w(TAG, "panel addView failed: ${it.message}")
            return
        }
        expanded = true
        refresh()
        layoutPanel()
    }

    private fun collapse() {
        if (!expanded) {
            releaseController()
            return
        }
        panel?.let { v -> runCatching { windowManager?.removeView(v) } }
        expanded = false
        releaseController()
        // Re-arm the auto-tuck after using the panel, else the ball stays fully exposed, inconsistent with "tuck after 2.5 s idle".
        if (running) scheduleEdgeHide()
    }

    private fun createPanelParams(): WindowManager.LayoutParams {
        val width = dp(288)
        val lp = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = absoluteTopLeft()
        }
        panelParams = lp
        return lp
    }

    /** Panel opens beside the ball, never on top of it, and stays inside the screen. */
    private fun positionPanel() {
        val ballLp = ballParams ?: return
        val lp = panelParams ?: return
        val width = screenWidth()
        val gap = dp(6)

        // Prefer the right side; flip to the left when the ball is in the right half.
        val right = ballLp.x + ballLp.width + gap
        lp.x = if (right + lp.width <= width - rightMargin()) {
            right
        } else {
            ballLp.x - lp.width - gap
        }
        lp.x = lp.x.coerceIn(leftMargin(), (width - lp.width - rightMargin()).coerceAtLeast(leftMargin()))
        lp.y = ballLp.y.coerceIn(topMargin(), (screenHeight() - dp(220)).coerceAtLeast(topMargin()))
    }

    /**
     * In landscape the panel is taller than the screen (title, injection, receive, volume, send,
     * actions ≈ 460 dp). The window height is WRAP_CONTENT and the system clips overflow outright,
     * leaving the bottom buttons unreachable — hence the ScrollView and a window height tightened to
     * min(content height, available height): fits → no oversized transparent area blocking clicks
     * behind it; overflows → scrollable but never taller than the screen.
     */
    private fun layoutPanel() {
        val view = panel ?: return
        view.post {
            val lp = panelParams ?: return@post
            if (!expanded) return@post
            val maxHeight = (screenHeight() - topMargin() - bottomMargin()).coerceAtLeast(dp(160))
            val natural = (view as? ScrollView)?.getChildAt(0)?.height ?: view.height
            if (natural <= 0) {
                // Not measured yet (the frame right after addView). Retry next frame so landscape does
                // not wait for the 700 ms refresh tick; capped so a detached view cannot spin forever.
                if (panelFitRetries++ < 3) view.postDelayed({ layoutPanel() }, 32)
                return@post
            }
            panelFitRetries = 0
            val target = natural.coerceAtMost(maxHeight)
            if (lp.height != target) {
                lp.height = target
                runCatching { windowManager?.updateViewLayout(view, lp) }
            }
            val height = if (lp.height > 0) lp.height else natural
            if (height <= 0) return@post
            val top = topMargin()
            val maxY = (screenHeight() - height - bottomMargin()).coerceAtLeast(top)
            val y = lp.y.coerceIn(top, maxY)
            if (y != lp.y) {
                lp.y = y
                runCatching { windowManager?.updateViewLayout(view, lp) }
            }
        }
    }

    private fun buildPanel(): View {
        // Content in a ScrollView: in landscape the panel is taller than the screen and the bottom
        // buttons would be clipped outright without scrolling. The rounded corners and border are
        // drawn on the ScrollView (not the content) so the corners stay round while scrolling.
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }
        // The volume/gain bars show/hide on demand, changing the content height; re-tighten the
        // window on any height change instead of waiting for the 700 ms refresh tick.
        card.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) card.post { layoutPanel() }
        }

        // Title row: name + collapse.
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            label("AudioDrop", 14f, PANEL_TEXT).apply { typeface = Typeface.DEFAULT_BOLD },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        titleRow.addView(
            label("✕", 14f, PANEL_MUTED).apply {
                setPadding(dp(10), dp(2), dp(2), dp(2))
                contentDescription = getString(R.string.float_collapse)
                setOnClickListener { collapse() }
            }
        )
        card.addView(titleRow)

        connectText = label("", 11f, PANEL_MUTED).apply {
            setPadding(0, dp(6), 0, 0)
        }
        card.addView(connectText)

        // Injection row: status text left, a "start / stop" button right. Injection first needs the
        // shell identity via wireless debugging / Shizuku / root, which only happens in-app, so
        // without a channel "start" here guides the user there instead.
        val injectRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        injectText = label("", 11f, PANEL_MUTED)
        injectRow.addView(
            injectText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        injectButton = label(getString(R.string.inject_start), 11f, PANEL_TEXT).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = pill(CHIP_IDLE)
            setOnClickListener { toggleInject() }
        }
        injectRow.addView(injectButton)
        card.addView(injectRow)

        card.addView(divider())

        // Receive (PC → phone): layout identical to the send row below — one status line, then a chip row.
        // A chip means "receive this way", tapping it again stops. No separate switch, symmetric with send.
        receiveText = label("", 11f, PANEL_MUTED).apply { setPadding(0, dp(8), 0, 0) }
        card.addView(receiveText)

        // Sound mode: speaker / mic / speaker + inject. Same three values as Home.
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(2))
        }
        val buttons = mutableMapOf<AudioMode, TextView>()
        listOf(
            AudioMode.LISTEN to R.string.mode_listen,
            AudioMode.INJECT to R.string.mode_inject,
            AudioMode.BOTH to R.string.mode_both,
        ).forEach { (mode, res) ->
            val chip = label(getString(res), 12f, PANEL_MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(9), 0, dp(9))
                background = pill(CHIP_IDLE)
                setOnClickListener { setMode(mode) }
            }
            // Natural text width plus an equal share of the leftover, not 3 equal columns: an equal
            // split was too narrow for "Phone microphone" at 12sp and wrapped it onto two lines,
            // leaving that chip taller than its neighbours.
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
            params.marginStart = dp(2)
            params.marginEnd = dp(2)
            modeRow.addView(chip, params)
            buttons[mode] = chip
        }
        modeButtons = buttons
        card.addView(modeRow)

        // Speaker volume.
        volumeLabel = label("", 11f, PANEL_MUTED).apply { setPadding(0, dp(10), 0, 0) }
        card.addView(volumeLabel)
        volumeBar = SeekBar(this).apply {
            max = 100
            // SeekBar draws its thumbs outside the track ends: with zero padding the parent clips
            // them and a maxed slider shows half a circle. Leave one thumb-radius on each side.
            setPadding(dp(10), 0, dp(10), 0)
            progress = (prefs.speakerVolume * 100).toInt()
            setOnSeekBarChangeListener(object : SimpleSeekListener() {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (!fromUser || binding) return
                    volumeLabel?.text = "${getString(R.string.label_speaker_volume)}  $value %"
                    prefs.speakerVolume = value / 100f
                    controller?.volume = value / 100f
                }
            })
        }
        card.addView(volumeBar)

        // Injection gain.
        gainLabel = label("", 11f, PANEL_MUTED).apply { setPadding(0, dp(6), 0, 0) }
        card.addView(gainLabel)
        gainBar = SeekBar(this).apply {
            max = 200
            setPadding(dp(10), 0, dp(10), 0)
            progress = prefs.gainPercent
            setOnSeekBarChangeListener(object : SimpleSeekListener() {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (!fromUser || binding) return
                    gainLabel?.text = "${getString(R.string.label_gain)}  $value %"
                    prefs.gainPercent = value
                    InjectRuntime.gain = value / 100f
                }
            })
        }
        card.addView(gainBar)

        // Send (phone → PC): same layout as the receive row above — status text + a chip row, no separate switch.
        card.addView(divider())
        sendText = label("", 11f, PANEL_MUTED).apply { setPadding(0, dp(8), 0, 0) }
        card.addView(sendText)

        val sendRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(2))
        }
        val sendButtons = mutableMapOf<Int, TextView>()
        listOf(
            SEND_MIC to R.string.sending_lane_mic,
            SEND_OUT to R.string.sending_lane_playback,
            SEND_BOTH to R.string.sending_both,
        ).forEach { (which, res) ->
            val chip = label(getString(res), 12f, PANEL_MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(9), 0, dp(9))
                background = pill(CHIP_IDLE)
                setOnClickListener { toggleSend(which) }
            }
            // Same wrap-then-share width as the receive row above.
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
            params.marginStart = dp(2)
            params.marginEnd = dp(2)
            sendRow.addView(chip, params)
            sendButtons[which] = chip
        }
        sendButtonsRef = sendButtons
        card.addView(sendRow)

        // Start/stop + open app.
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        startButton = label("", 12f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(10))
            background = pill(ACCENT)
            setOnClickListener { togglePlayback() }
        }
        val open = label(getString(R.string.float_open_app), 12f, PANEL_TEXT).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(10))
            background = pill(CHIP_IDLE)
            setOnClickListener { openApp() }
        }
        actions.addView(startButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(4)
        })
        actions.addView(open, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(4)
        })
        card.addView(actions)

        card.addView(
            label(getString(R.string.float_hide_ball), 11f, PANEL_MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, 0)
                setOnClickListener {
                    Toast.makeText(this@FloatingService, R.string.float_hidden_toast, Toast.LENGTH_SHORT).show()
                    hide(this@FloatingService)
                }
            }
        )

        val scroll = object : ScrollView(this) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.action == MotionEvent.ACTION_OUTSIDE) {
                    collapse()
                    return true
                }
                return super.onTouchEvent(event)
            }
        }
        scroll.background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(PANEL_BG)
            setStroke(dp(1), PANEL_BORDER)
        }
        // While scrolling, content must not paint outside the rounded corners.
        scroll.clipToOutline = true
        scroll.overScrollMode = View.OVER_SCROLL_NEVER
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(
            card,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        return scroll
    }

    /**
     * A receive chip tapped. Same interaction as the send chips: tap to start receiving that way,
     * tap the same one again to stop. This never connects to the PC — that is the "start" button's job.
     */
    private fun setMode(mode: AudioMode) {
        val wasActive = AudioPlayer.receiving && prefs.mode == mode
        if (wasActive) {
            // Tapping the same chip again = stop receiving. prefs.mode ("the last way used") is kept
            // for the next tap — same as the Home card's toggle. Chip highlight follows receiving and
            // turns itself off.
            setReceiving(false)
            refresh()
            return
        }
        prefs.mode = mode
        setReceiving(true)
        controller?.volume = if (mode == AudioMode.INJECT) 0f else prefs.speakerVolume
        refresh()
    }

    /**
     * The panel's "start / stop". Same meaning as the Home address card's button: build or tear down
     * the connection. Whether receiving carries sound is decided by the chips above (cmd_play /
     * cmd_pause) and is untouched here.
     */
    private fun togglePlayback() {
        val c = controller
        if (c == null) {
            ensureController()
            return
        }
        if (c.playWhenReady) c.stop() else c.play()
        handler.postDelayed({ refresh() }, 300)
    }

    /**
     * The ball's "start / stop injection". Start reuses the last channel (wireless debugging /
     * Shizuku / root) without jumping back to the app — the user already tapped start here; sending
     * them into the app to tap again is pure friction. A Toast explains failures only.
     *  - Already injecting → set the stop flag; the injection thread tears itself down and exits.
     *  - Not injecting → launch the instrumentation in the background via the last channel.
     */
    private fun toggleInject() {
        val state = InjectRuntime.state
        if (state == InjectRuntime.State.READY || state == InjectRuntime.State.WAITING) {
            InjectRuntime.stopRequested = true
            Toast.makeText(this, R.string.inject_stopping, Toast.LENGTH_SHORT).show()
            handler.postDelayed({ refresh() }, 400)
            return
        }
        val channel = Channel.from(prefs.channel)
        Toast.makeText(this, R.string.inject_starting, Toast.LENGTH_SHORT).show()
        ioScope.launch {
            val result = InjectionChannel.start(this@FloatingService, channel)
            handler.post {
                result.onFailure { t ->
                    Toast.makeText(
                        this@FloatingService,
                        t.message ?: getString(R.string.float_inject_open_app),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                refresh()
            }
        }
    }

    /**
     * Toggles receiving (cmd_play / cmd_pause); the connection is UNTOUCHED.
     *
     * The user explicitly requires connection and receiving to be separate: play() is never called
     * here. With no connection, the command lands in AudioPlayer as an intent (NetClient's
     * `_wantedReceiving`), and after the user presses "start" the handshake completes and the queued
     * cmd_play is re-sent — that is when sound actually begins.
     */
    private fun setReceiving(on: Boolean) {
        val c = controller
        if (c == null) {
            // Controller not built yet: remember this tap and replay it once built (else tapping does nothing).
            pendingReceiving = on
            ensureController()
            return
        }
        sendReceivingCommand(c, on)
        handler.postDelayed({ refresh() }, 200)
    }

    private fun sendReceivingCommand(c: MediaController, on: Boolean) {
        c.sendCustomCommand(
            SessionCommand(
                if (on) PlaybackService.ACTION_RECEIVE_ON else PlaybackService.ACTION_RECEIVE_OFF,
                Bundle.EMPTY,
            ),
            Bundle.EMPTY,
        )
    }

    /**
     * A send chip tapped. The mic can start directly; the speaker lane needs a MediaProjection grant,
     * which only a visible Activity can request — an overlay has none, so that path becomes "open the
     * app to enable it", with the reason spelled out.
     */
    private fun toggleSend(which: Int) {
        val mic = UplinkController.lane(UplinkController.Source.MIC)
        val out = UplinkController.lane(UplinkController.Source.PLAYBACK)
        when (which) {
            SEND_MIC -> {
                if (mic.isRunning && !out.isRunning) {
                    UplinkController.stop(this, UplinkController.Source.MIC)
                } else {
                    // Same as the Home card's startOnly(MIC): the phone-output lane stops first, and
                    // the microphone is remembered as the last source so both the Home master switch
                    // and the next panel tap reuse it.
                    if (out.isRunning) {
                        UplinkController.stop(this, UplinkController.Source.PLAYBACK)
                    }
                    prefs.lastUplinkSource = UplinkController.Source.MIC.name
                    // If the mic was already running alongside the phone output, stopping the output
                    // above was the whole action; do not ask to open the app for an already-live mic.
                    if (!mic.isRunning) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            // Android 14+ while-in-use rules: a microphone-type foreground service cannot be
                            // created without a visible Activity, and overlays are not exempt. Forcing it only
                            // downgrades the service to untyped, the capture never gets the mic, and the
                            // process is killed after the timeout. Hand off to the app.
                            Toast.makeText(this, R.string.float_send_open_app_mic, Toast.LENGTH_SHORT).show()
                            openApp()
                        } else if (MicCapture.hasPermission(this)) {
                            UplinkController.start(this, UplinkController.Source.MIC)
                        } else {
                            // RECORD_AUDIO must also be requested from a visible Activity; guide there when missing.
                            Toast.makeText(this, R.string.float_send_open_app, Toast.LENGTH_SHORT).show()
                            openApp()
                        }
                    }
                }
            }

            SEND_OUT -> {
                // Running → stop the playback lane (other lane untouched). This chip is speaker only.
                if (out.isRunning) {
                    UplinkController.stop(this, UplinkController.Source.PLAYBACK)
                } else {
                    // Enabling needs a MediaProjection grant an overlay cannot obtain; open the app.
                    Toast.makeText(this, R.string.float_send_open_app, Toast.LENGTH_SHORT).show()
                    openApp()
                }
            }

            SEND_BOTH -> {
                if (mic.isRunning && out.isRunning) {
                    // Both running → stop both.
                    UplinkController.stop(this, UplinkController.Source.MIC)
                    UplinkController.stop(this, UplinkController.Source.PLAYBACK)
                } else if (mic.isRunning) {
                    // Only mic running: adding the speaker needs the grant → open the app.
                    Toast.makeText(this, R.string.float_send_open_app, Toast.LENGTH_SHORT).show()
                    openApp()
                } else if (out.isRunning) {
                    // Only speaker running: add the mic, which needs no grant — but Android 14+ still requires the app.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        Toast.makeText(this, R.string.float_send_open_app_mic, Toast.LENGTH_SHORT).show()
                        openApp()
                    } else if (MicCapture.hasPermission(this)) {
                        UplinkController.start(this, UplinkController.Source.MIC)
                    } else {
                        Toast.makeText(this, R.string.float_send_open_app, Toast.LENGTH_SHORT).show()
                        openApp()
                    }
                } else {
                    // Neither running: starting both needs the speaker grant → open the app.
                    Toast.makeText(this, R.string.float_send_open_app, Toast.LENGTH_SHORT).show()
                    openApp()
                }
            }
        }
        handler.postDelayed({ refresh() }, 300)
    }

    private fun refresh() {
        val message = AudioPlayer.message.ifEmpty { getString(R.string.label_idle) }
        connectText?.text = "${getString(R.string.float_panel_connect)} · $message"

        val state = InjectRuntime.state
        val injectLive = state == InjectRuntime.State.READY || state == InjectRuntime.State.WAITING
        injectText?.apply {
            text = "${getString(R.string.float_panel_inject)} · " + when (state) {
                InjectRuntime.State.READY, InjectRuntime.State.WAITING -> getString(R.string.float_inject_on)
                InjectRuntime.State.ERROR -> getString(R.string.float_inject_error)
                else -> getString(R.string.float_inject_off)
            }
            setTextColor(
                when (state) {
                    InjectRuntime.State.READY, InjectRuntime.State.WAITING -> LIVE_TEXT
                    InjectRuntime.State.ERROR -> ERROR_TEXT
                    else -> PANEL_MUTED
                }
            )
        }
        // The injection row's right-hand button: "stop" while injecting, "start" otherwise.
        injectButton?.apply {
            text = getString(if (injectLive) R.string.inject_stop else R.string.inject_start)
            setTextColor(if (injectLive) ERROR_TEXT else PANEL_TEXT)
        }

        val mode = prefs.mode
        val receiving = AudioPlayer.receiving
        modeButtons.forEach { (m, chip) ->
            // Highlight = currently receiving this way; when receiving is off, none light up (as on Home).
            val selected = receiving && m == mode
            chip.background = pill(if (selected) CHIP_SELECTED else CHIP_IDLE)
            chip.setTextColor(if (selected) LIVE_TEXT else PANEL_MUTED)
        }
        // The receive row's status text, mirroring "send · off" below.
        receiveText?.apply {
            text = "${getString(R.string.float_panel_receive)} · " +
                getString(if (receiving) R.string.float_receive_on else R.string.float_receive_off)
            setTextColor(if (receiving) LIVE_TEXT else PANEL_MUTED)
        }

        // Bars appear only for the lane actually selected: no speaker mode → no speaker volume, no
        // inject mode → no injection gain. Same conditions as the Home receive card.
        val wantsSpeaker = receiving && (mode == AudioMode.LISTEN || mode == AudioMode.BOTH)
        val wantsInject = receiving && (mode == AudioMode.INJECT || mode == AudioMode.BOTH)
        volumeLabel?.visibility = if (wantsSpeaker) View.VISIBLE else View.GONE
        volumeBar?.visibility = if (wantsSpeaker) View.VISIBLE else View.GONE
        gainLabel?.visibility = if (wantsInject) View.VISIBLE else View.GONE
        gainBar?.visibility = if (wantsInject) View.VISIBLE else View.GONE

        binding = true
        volumeBar?.progress = (prefs.speakerVolume * 100).toInt()
        gainBar?.progress = prefs.gainPercent
        binding = false
        volumeLabel?.text = "${getString(R.string.label_speaker_volume)}  ${(prefs.speakerVolume * 100).toInt()} %"
        gainLabel?.text = "${getString(R.string.label_gain)}  ${prefs.gainPercent} %"

        // Inject-only mode must mute the phone speaker. The controller builds asynchronously, so at
        // the moment of a mode switch it may still be null and that write is lost (the phone kept
        // playing during injection). Re-assert per the current mode here, only when the value differs.
        val targetVolume = if (receiving && mode == AudioMode.INJECT) 0f else prefs.speakerVolume
        controller?.let { c -> if (c.volume != targetVolume) c.volume = targetVolume }

        val playing = controller?.playWhenReady == true
        startButton?.text = getString(if (playing) R.string.label_stop else R.string.label_start)

        // ---- send status
        val mic = UplinkController.lane(UplinkController.Source.MIC)
        val out = UplinkController.lane(UplinkController.Source.PLAYBACK)
        sendButtonsRef.forEach { (which, chip) ->
            val selected = when (which) {
                SEND_MIC -> mic.isRunning && !out.isRunning
                SEND_OUT -> out.isRunning && !mic.isRunning
                else -> mic.isRunning && out.isRunning
            }
            chip.background = pill(if (selected) CHIP_SELECTED else CHIP_IDLE)
            chip.setTextColor(if (selected) LIVE_TEXT else PANEL_MUTED)
        }
        sendText?.apply {
            text = when {
                mic.isRunning && out.isRunning ->
                    getString(R.string.sending_state_both)
                mic.isRunning || out.isRunning -> getString(R.string.float_send_running)
                else -> getString(R.string.float_send_idle)
            }
            setTextColor(if (mic.isRunning || out.isRunning) LIVE_TEXT else PANEL_MUTED)
        }

        // Showing/hiding the bars changes the panel height: re-tighten the window to the content so
        // landscape leaves no invisible click-eating transparent strip.
        if (expanded) layoutPanel()
    }

    // --- MediaController ------------------------------------------------------------------------

    private fun ensureController() {
        if (controller != null || controllerFuture != null) return
        val generation = ++controllerGeneration
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            if (generation != controllerGeneration) {
                // The panel collapsed meanwhile (releaseController invalidated this build). The
                // releaseFuture listener runs later, so we receive the controller first — it must be
                // released here, else `controller` would reference a released instance and every chip
                // would silently stop working.
                runCatching { future.get() }.onSuccess { c -> runCatching { c.release() } }
                return@addListener
            }
            runCatching { future.get() }.onSuccess { c ->
                if (!running) {
                    runCatching { c.release() }
                    return@onSuccess
                }
                controller = c
                c.addListener(playerListener)
                // Replay the tap made before the controller existed, else that tap did nothing.
                pendingReceiving?.let { pending ->
                    pendingReceiving = null
                    sendReceivingCommand(c, pending)
                }
                refresh()
            }.onFailure {
                Log.w(TAG, "controller failed: ${it.message}")
                // Without clearing the future, one failure (PlaybackService killed at that moment)
                // leaves the panel's start/receive dead until the panel is closed and rebuilt.
                if (controllerFuture === future) controllerFuture = null
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun releaseController() {
        // Invalidate any in-flight build: the completion callback sees a changed generation and releases the controller itself.
        controllerGeneration++
        controller?.let { c ->
            runCatching {
                c.removeListener(playerListener)
                c.release()
            }
        }
        controller = null
        controllerFuture?.let { runCatching { MediaController.releaseFuture(it) } }
        controllerFuture = null
        // Stale intents must be dropped too, else the next expand replays "the intent from before the
        // last collapse", overriding receive state the user changed on Home meanwhile.
        pendingReceiving = null
    }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            refresh()
        }
    }

    // --- status colour / ticker -----------------------------------------------------------------

    private fun startTicker() {
        handler.post(object : Runnable {
            override fun run() {
                if (!running) return
                // Every ~7 s, re-check the overlay permission. When the user revokes it in system
                // settings, the system removes the windows but the service, notification and this
                // 700 ms loop linger, and the Settings switch no longer matches reality. Kept sparse
                // because canDrawOverlays is a cross-process appops query.
                if (++ticks % 10 == 0 && !Settings.canDrawOverlays(this@FloatingService)) {
                    Log.w(TAG, "overlay permission revoked; stopping")
                    hide(this@FloatingService)
                    return
                }
                val color = statusColor()
                if (color != lastColor) {
                    lastColor = color
                    (ball as? FrameLayout)?.getChildAt(0)?.background = ballBackground(color)
                }
                if (expanded) refresh()
                handler.postDelayed(this, 700)
            }
        })
    }

    /**
     * Green = injecting, red = injection error, violet = phone sending to the PC, blue = playback
     * only, grey = idle. Color lives in exactly one place (the ball itself); the panel has text. Send
     * status used to be invisible until the panel was opened.
     */
    private fun statusColor(): Int {
        when (InjectRuntime.state) {
            InjectRuntime.State.READY, InjectRuntime.State.WAITING -> return COLOR_INJECT
            InjectRuntime.State.ERROR -> return COLOR_ERROR
            else -> Unit
        }
        if (UplinkController.isRunning) return COLOR_SEND
        return if (AudioPlayer.playing) COLOR_PLAYING else COLOR_IDLE
    }

    private fun ballBackground(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        colors = intArrayOf(blend(color, Color.WHITE, 0.28f), color)
        setStroke(dp(2), 0x55FFFFFF)
    }

    private fun pill(fill: Int): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(10).toFloat()
        setColor(fill)
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(0x1A1C2024)   // slate12 at 10 %: a hairline on the white panel
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(1)
        ).apply { topMargin = dp(10) }
    }

    // --- notification / foreground ---------------------------------------------------------------

    private fun startForegroundCompat(): Boolean {
        val notification = buildNotification()
        // On Android 14+ a type/permission mismatch makes startForeground throw. Swallowing it and
        // continuing just lets the system kill the process 10 s later, so report the outcome and let
        // the caller shut down on failure.
        var ok = false
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            ok = true
        }.onFailure { Log.w(TAG, "startForeground failed: ${it.message}") }
        return ok
    }

    private fun buildNotification(): Notification {
        val hide = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingService::class.java).setAction(ACTION_HIDE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pair)
            .setContentTitle(getString(R.string.float_notification_title))
            .setContentText(getString(R.string.float_notification_text))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .addAction(0, getString(R.string.float_hide), hide)
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.float_channel_title),
                NotificationManager.IMPORTANCE_MIN,
            ).apply { setShowBadge(false) }
        )
    }

    // --- helpers ---------------------------------------------------------------------------------

    private fun label(text: String, sizeSp: Float, color: Int): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
    }

    private abstract class SimpleSeekListener : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {}

        // The panel is a ScrollView: once a slider is pressed, the parent must not intercept, or a
        // slight vertical wobble scrolls the panel away and the slider stops halfway.
        override fun onStartTrackingTouch(seekBar: SeekBar) {
            seekBar.parent?.requestDisallowInterceptTouchEvent(true)
        }

        override fun onStopTrackingTouch(seekBar: SeekBar) {
            seekBar.parent?.requestDisallowInterceptTouchEvent(false)
        }
    }

    private fun blend(color: Int, with: Int, ratio: Float): Int {
        val r = (Color.red(color) * (1 - ratio) + Color.red(with) * ratio).toInt()
        val g = (Color.green(color) * (1 - ratio) + Color.green(with) * ratio).toInt()
        val b = (Color.blue(color) * (1 - ratio) + Color.blue(with) * ratio).toInt()
        return Color.rgb(r, g, b)
    }

    private fun screenWidth(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager?.currentWindowMetrics?.bounds?.width() ?: resources.displayMetrics.widthPixels
        } else {
            resources.displayMetrics.widthPixels
        }

    private fun screenHeight(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager?.currentWindowMetrics?.bounds?.height() ?: resources.displayMetrics.heightPixels
        } else {
            resources.displayMetrics.heightPixels
        }

    /**
     * Edges eaten by system bars and the cutout: those few dp at the screen edge are untouchable (the
     * status bar draws above overlays; a landscape cutout covers the sides), so docking and vertical
     * clamping must respect them. Uses the ignore-visibility values: hidden bars do not make the ball
     * wander, shown bars do not let it slide underneath. Capped at 64 dp: some ROMs report absurd
     * insets in multi-window/folded states, which must not push the ball off the edge. Wrapped in a
     * plain int class rather than exposing `android.graphics.Insets`, which requires API 29 while
     * every call site runs on minSdk 24.
     */
    private class Edges(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        companion object {
            val NONE = Edges(0, 0, 0, 0)
        }
    }

    private fun safeInsets(): Edges {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return Edges.NONE
        val wi = windowManager?.currentWindowMetrics?.windowInsets ?: return Edges.NONE
        val insets = runCatching {
            wi.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
        }.getOrDefault(Insets.NONE)
        val cap = dp(64)
        return Edges(
            insets.left.coerceIn(0, cap),
            insets.top.coerceIn(0, cap),
            insets.right.coerceIn(0, cap),
            insets.bottom.coerceIn(0, cap),
        )
    }

    private fun leftMargin(): Int = max(dp(8), if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) safeInsets().left else 0)
    private fun rightMargin(): Int = max(dp(8), if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) safeInsets().right else 0)

    // Below Android 11 there is no WindowInsets query API; fall back to the framework's bar-height
    // resources, else the ball can be dragged under the status/navigation bars — that region draws
    // above the overlay and is untouchable.
    private val topBarFallback: Int by lazy { systemDimen("status_bar_height") }
    private val bottomBarFallback: Int by lazy { systemDimen("navigation_bar_height") }

    private fun systemDimen(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) runCatching { resources.getDimensionPixelSize(id) }.getOrDefault(0) else 0
    }

    private fun topMargin(): Int = max(
        dp(8),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) safeInsets().top else topBarFallback,
    )

    private fun bottomMargin(): Int = max(
        dp(8),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) safeInsets().bottom else bottomBarFallback,
    )

    /** Fully visible x for [side] (-1 left, +1 right) on a screen of [w]. */
    private fun edgeX(side: Int, w: Int = screenWidth(), width: Int = ballParams?.width ?: dp(TOUCH_DP)): Int =
        if (side < 0) leftMargin() else w - width - rightMargin()

    /** Half off the safe edge of [side]; the remaining sliver stays touchable. */
    private fun tuckedX(side: Int, w: Int, width: Int): Int {
        val insets = safeInsets()
        return if (side < 0) insets.left - width / 2 else w - width / 2 - insets.right
    }

    private fun clampY(y: Int, height: Int = ballParams?.height ?: dp(TOUCH_DP), screenH: Int = screenHeight()): Int {
        val top = topMargin()
        val bottom = (screenH - height - bottomMargin()).coerceAtLeast(top)
        return y.coerceIn(top, bottom)
    }

    /**
     * Window coordinates are absolute, but `Gravity.START` resolves by layout direction — the
     * manifest sets supportsRtl="true", so under an Arabic locale START becomes the right side and
     * x=8 would draw at the right edge, breaking every left-origin calculation here. Resolve as LTR
     * explicitly so x always counts from the physical left edge.
     */
    private fun absoluteTopLeft(): Int =
        Gravity.getAbsoluteGravity(Gravity.TOP or Gravity.START, View.LAYOUT_DIRECTION_LTR)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
