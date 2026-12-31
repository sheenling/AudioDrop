/*
 *    The elevation + registration side of injection.
 *
 *      adb shell am instrument --no-restart \
 *        io.github.mkckr0.audio_share_app/io.github.mkckr0.audio_share_app.inject.InjectInstrumentation
 *
 *    `--no-restart` is the important flag: the instrumentation has to land in the app process that
 *    is already decoding, because InjectRuntime (and therefore the PCM stream) is a plain static.
 *
 *    It adopts the shell identity, registers the MIX_ROLE_INJECTOR policy for the UIDs chosen in
 *    the app, attaches the framework's AudioTrack to InjectRuntime, and then *stays alive* until
 *    injection is stopped. Holding is not optional: `UiAutomation.adoptShellPermissionIdentity`
 *    is revoked when the instrumentation finishes, and `unregisterAudioPolicy` needs that same
 *    permission, so a returning instrumentation would leave a registered policy it cannot remove.
 *    InjectRuntime's monitor thread releases the latch right after the teardown.
 *
 *    Verified on Android 15 / SDK 35 (MuMu): adoptShellPermissionIdentity grants
 *    MODIFY_AUDIO_ROUTING, MANAGE_AUDIO_POLICY and CAPTURE_AUDIO_OUTPUT in the app process;
 *    registerAudioPolicy returns 0 and createAudioTrackSource returns a live AudioTrack.
 */

package io.github.mkckr0.audio_share_app.inject

import android.app.Activity
import android.app.Instrumentation
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.model.InjectionPrefs
import io.github.mkckr0.audio_share_app.model.MicPolicy
import io.github.mkckr0.audio_share_app.model.appSettingsDataStore
import io.github.mkckr0.audio_share_app.model.getBoolean
import kotlinx.coroutines.flow.first

class InjectInstrumentation : Instrumentation() {

    private val tag = "ADInject"
    private var args: Bundle? = null

    /**
     * The currently live registration. A retake replaces it; [watchForUncapturedRecorders] needs the
     * old one to unregister.
     */
    @Volatile
    private var currentSession: InjectionSession? = null

    private val adopt = arrayOf(
        "android.permission.MODIFY_AUDIO_ROUTING",
        "android.permission.MODIFY_AUDIO_SETTINGS",
        "android.permission.MANAGE_AUDIO_POLICY",
        "android.permission.CAPTURE_AUDIO_OUTPUT",
        "android.permission.RECORD_AUDIO",
    )

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        args = arguments
        start()
    }

    override fun onStart() {
        Thread({
            try {
                runInjection()
                // WAITING counts as live: attach() publishes READY, then the writer thread flips it to
                // WAITING within one 10 ms poll because the PC has not sent a packet yet. Checking
                // only for READY here made the instrumentation finish immediately after a successful
                // attach, which revoked the adopted shell identity and left the policy registered but
                // unfed. An explicit failure flag is the only reason not to hold.
                if (InjectRuntime.isAttached) {
                    log("policy live; holding the shell identity until injection stops")
                    InjectRuntime.awaitDone()
                    log("released")
                }
            } catch (t: Throwable) {
                log("uncaught in instrumentation: $t")
                // Report the exception itself. Reusing a non-blank `detail` surfaced the stale
                // "Policy registered" as the reason after attach() had started, hiding the real cause.
                InjectRuntime.fail(t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
            } finally {
                finish(Activity.RESULT_OK, Bundle.EMPTY)
            }
        }, "inject-instrumentation").start()
    }

    private fun log(text: String) = Log.i(tag, text)

    private fun runInjection() {
        InjectText.init(targetContext)
        val prefs = InjectionPrefs(targetContext)
        // `-e uid 10123[,10124]` overrides whatever the UI stored; the PC script passes it so the
        // phone does not have to be unlocked while the command runs.
        val override = args?.getString("uid")
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.filter { it > 0 }
            .orEmpty()

        // Mic policy decides the scope, and it is the only switch the user sees:
        //   VIRTUAL  take over all recording apps — every package that declares RECORD_AUDIO is matched
        //   SYSTEM   follow the app selection — only the checked UIDs are matched, the rest keep the real mic
        val policy = prefs.micPolicy
        val uids = if (override.isNotEmpty()) override.toSet() else prefs.targetUids
        val allApps = if (override.isNotEmpty()) false else policy == MicPolicy.VIRTUAL
        log("sdk=${Build.VERSION.SDK_INT} self=${Process.myUid()} policy=$policy allApps=$allApps targets=$uids")

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            InjectRuntime.fail(InjectText.get(R.string.inject_unsupported))
            return
        }
        if (!allApps && uids.isEmpty()) {
            InjectRuntime.fail(InjectText.get(R.string.inject_err_no_targets))
            return
        }

        val automation = try {
            uiAutomation
        } catch (t: Throwable) {
            log("uiAutomation: $t")
            null
        }
        if (automation == null) {
            InjectRuntime.fail(InjectText.get(R.string.inject_err_no_uiautomation))
            return
        }
        try {
            automation.adoptShellPermissionIdentity(*adopt)
        } catch (t: Throwable) {
            InjectRuntime.fail(InjectText.get(R.string.inject_err_adopt_failed, t.javaClass.simpleName))
            return
        }
        if (targetContext.checkSelfPermission(adopt[0]) != PackageManager.PERMISSION_GRANTED) {
            InjectRuntime.fail(InjectText.get(R.string.inject_err_no_route_permission))
            return
        }

        InjectRuntime.markWaiting(InjectText.get(R.string.inject_detail_registering))
        InjectRuntime.gain = prefs.gainPercent / 100f
        // Settings → inject resampling. Must be set before attach(): attach uses this switch to
        // decide whether non-48 kHz streams are accepted. It lives in the app_settings DataStore
        // (alongside the other settings-page switches), not SharedPreferences; the instrumentation
        // is a synchronous one-shot thread, so one blocking read here is safe — a dual-store mirror
        // would only risk divergence.
        InjectRuntime.resampleEnabled = runCatching {
            kotlinx.coroutines.runBlocking {
                val s = targetContext.appSettingsDataStore.data.first()
                s[androidx.datastore.preferences.core.booleanPreferencesKey(
                    io.github.mkckr0.audio_share_app.model.AppSettingsKeys.INJECT_RESAMPLE
                )] ?: targetContext.getBoolean(
                    io.github.mkckr0.audio_share_app.R.bool.default_inject_resample
                )
            }
        }.getOrElse {
            log("resample setting unreadable (${it.javaClass.simpleName}); defaulting to on")
            true
        }
        val session = try {
            Injector.register(targetContext, uids, allApps)
        } catch (t: Throwable) {
            InjectRuntime.fail(t.message ?: t.javaClass.simpleName)
            return
        }
        val track = session.track
        if (track == null) {
            InjectRuntime.fail(InjectText.get(R.string.inject_err_no_track))
            session.unregister(targetContext)
            return
        }
        InjectRuntime.stopRequested = false
        if (!InjectRuntime.attach(track) { session.unregisterPolicy(targetContext) }) {
            // attach() bails out when the stream format cannot be fed to the mix (48 kHz only).
            session.unregister(targetContext)
            return
        }
        currentSession = session
        // Do NOT touch prefs.mode here. It used to force LISTEN → INJECT, which silently muted the
        // speaker the moment injection started, so speaker+inject behaved like mic-only. The mode is
        // the user's Home-screen choice and injection must not rewrite it.
        log("policy live for $uids; teardown owned by InjectRuntime")

        // Watch for targets still on the real mic and retake once they open it. Required because
        // vivo / some ROMs re-evaluate already-recording clients' routing only when a policy is
        // registered/unregistered: a target (QQ) that opened its mic before registration stays on
        // the real mic even though rule matching and registration succeeded — re-registering pushes
        // it onto the injection channel (measured on vivo). Separate thread: this loop
        // runs for minutes and would block onStart's awaitDone().
        Thread({ watchForUncapturedRecorders(targetContext, uids, allApps) }, "inject-retake")
            .apply { isDaemon = true }
            .start()
    }

    /**
     * Polls the system's active recording clients and re-registers the policy when a target is still
     * on the real mic. Capped at 3 retakes, ≥1.2 s apart: re-registering interrupts the target's
     * input, and rapid retakes become audible stutter (measured: retaking every 1.5 s left 2 s of a
     * 6 s Douyin clip missing).
     */
    private fun watchForUncapturedRecorders(
        context: android.content.Context,
        uids: Set<Int>,
        allApps: Boolean,
    ) {
        // These constants are marked API 26/31 but are `static final int`, inlined at compile time;
        // comparing them on minSdk 24 triggers no field lookup (same handling as in MicCapture).
        @android.annotation.SuppressLint("InlinedApi")
        val sub = android.media.AudioDeviceInfo.TYPE_REMOTE_SUBMIX
        @android.annotation.SuppressLint("InlinedApi")
        val realMics = setOf(
            android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            26, // TYPE_BLE_HEADSET
        )
        var retakes = 0
        var lastRetakeAt = 0L
        // Sources we can take over: the same constant as Injector's rule set. Recordings outside it
        // (VOICE_CALL / VOICE_UPLINK etc.) are never capturable no matter how often we re-register,
        // so do not waste retakes on them.
        val capturableSources = Injector.CAPTURABLE_PRESETS

        while (InjectRuntime.isAttached && !InjectRuntime.stopRequested) {
            try {
                Thread.sleep(400)
            } catch (_: InterruptedException) {
                return
            }
            if (retakes >= 3) {
                return
            }
            val now = System.currentTimeMillis()
            if (now - lastRetakeAt < 1_200) {
                continue
            }
            val am = context.getSystemService(android.content.Context.AUDIO_SERVICE)
                as? android.media.AudioManager ?: return
            val configs = runCatching { am.activeRecordingConfigurations }.getOrNull() ?: continue
            if (configs.isEmpty()) {
                continue
            }
            val getUid = runCatching {
                android.media.AudioRecordingConfiguration::class.java.getMethod("getClientUid")
            }.getOrNull() ?: return

            // Only recordings we own and could in principle take over. The old uid >= 10000 check
            // permanently excluded the system recorder (uid 1000 / OEM system uid) even though it is
            // inside the all-apps scope — and that is exactly what users test. Now judged by source,
            // independent of uid size; only ourselves are excluded, so our own uplink recording is
            // never mistaken for a target.
            val ours = configs.filter { cfg ->
                val uid = runCatching { getUid.invoke(cfg) as? Int }.getOrNull() ?: return@filter false
                val source = runCatching { cfg.clientAudioSource }.getOrDefault(-1)
                uid != Process.myUid() && source in capturableSources && (allApps || uid in uids)
            }
            if (ours.isEmpty()) {
                continue
            }
            val onRealMic = ours.any { cfg ->
                runCatching { cfg.audioDevice?.type }.getOrNull() in realMics
            }
            val onInject = ours.any { cfg ->
                runCatching { cfg.audioDevice?.type }.getOrNull() == sub
            }
            if (!onRealMic || onInject) {
                // Already on the injection channel (or device unreadable) — nothing to do.
                continue
            }

            retakes++
            lastRetakeAt = now
            log("target still on the real mic (retake $retakes); re-registering the policy")
            val fresh = try {
                Injector.register(context, uids, allApps)
            } catch (t: Throwable) {
                log("retake failed: ${t.message ?: t.javaClass.simpleName}")
                return
            }
            val freshTrack = fresh.track
            if (freshTrack == null) {
                log("retake got no track; keeping the old policy")
                fresh.unregister(context)
                continue
            }
            // Swap to the new track before unregistering the old policy — no gap, the target hears continuous audio.
            // The teardown action must be policy-only: InjectRuntime owns every attached track and
            // releases it on the writer thread (the old track is queued in its `retired` list).
            if (!InjectRuntime.swapTrack(freshTrack) { fresh.unregisterPolicy(context) }) {
                fresh.unregister(context)
                return
            }
            val old = currentSession
            currentSession = fresh
            // Policy only: the old track was just queued in InjectRuntime.retired for the writer to
            // release; releasing it here from `inject-retake` would race the writer's write().
            old?.unregisterPolicy(context)
            log("retake $retakes done; policy now live for $uids")
        }
    }
}
