/*
 *    "Which apps are using the microphone right now", for the Injection screen.
 *
 *    `AudioManager.getActiveRecordingConfigurations()` is public, but the client UID and package
 *    name are redacted unless the caller holds MODIFY_AUDIO_ROUTING — which the app only has while
 *    the injection instrumentation is alive (it adopted the shell identity). Outside that window
 *    the list still shows the source and whether the client is silenced, and `getClientUid()` returns
 *    -1; the UI says so instead of pretending.
 *
 *    The accessors are @SystemApi, so they are not in the public android.jar and are reached by
 *    reflection, the same way Injector reaches AudioPolicy.
 */

package io.github.mkckr0.audio_share_app.inject

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import io.github.mkckr0.audio_share_app.R

object RecordingDiag {

    private const val TAG = "RecDiag"

    data class Recorder(
        val uid: Int,
        val packageName: String?,
        val source: Int,
        val silenced: Boolean,
        /**
         * Device this recording actually landed on — the only direct evidence of whether injection
         * took effect: `TYPE_REMOTE_SUBMIX`(25) = our injection mix, `TYPE_BUILTIN_MIC`(15) etc. =
         * still the real microphone (what "not injected at all" looks like). 0 = not reported.
         */
        val deviceType: Int,
    )

    /** Snapshot of the device's active recordings; empty when nothing records or the ROM hides it. */
    fun snapshot(context: Context): List<Recorder> = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return emptyList()
        val configs = am.activeRecordingConfigurations ?: return emptyList()
        val cls = AudioRecordingConfiguration::class.java
        val getUid = runCatching { cls.getMethod("getClientUid") }.getOrNull()
        val getPkg = runCatching { cls.getMethod("getClientPackageName") }.getOrNull()
        val pm = context.packageManager
        configs.mapNotNull { config ->
            runCatching {
                val uid = (getUid?.invoke(config) as? Int) ?: -1
                val pkg = (getPkg?.invoke(config) as? String)?.takeIf { it.isNotBlank() }
                    ?: runCatching { pm.getPackagesForUid(uid)?.firstOrNull() }.getOrNull()
                Recorder(
                    uid = uid,
                    packageName = pkg,
                    source = config.clientAudioSource,
                    silenced = config.isClientSilenced,
                    // audioDevice is public API (24+), but the device type is what directly reveals
                    // whether injection works: 25 = REMOTE_SUBMIX (injection), 15 = builtin mic (not).
                    deviceType = runCatching { config.audioDevice?.type }.getOrNull() ?: 0,
                )
            }.getOrNull()
        }
    }.onFailure {
        Log.w(TAG, "activeRecordingConfigurations failed: ${it.javaClass.simpleName}: ${it.message}")
    }.getOrDefault(emptyList())

    /** One line per recorder, for the status card. Never throws. */
    fun describe(context: Context): String {
        val list = snapshot(context)
        if (list.isEmpty()) {
            return ""
        }
        val pm = context.packageManager
        val body = list.joinToString("\n") { rec ->
            val label = when {
                rec.uid == Process.myUid() -> context.getString(R.string.diag_self)
                rec.packageName != null -> runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(rec.packageName!!, 0)).toString()
                }.getOrDefault(rec.packageName!!)
                else -> context.getString(R.string.diag_unknown)
            }
            // getClientUid() is redacted (-1) unless this process holds MODIFY_AUDIO_ROUTING, i.e.
            // outside an active injection. Say "hidden" instead of printing "-1".
            val identity = rec.packageName
                ?: if (rec.uid > 0) "uid ${rec.uid}" else context.getString(R.string.diag_uid_hidden)
            buildString {
                append(label)
                append("  ·  ")
                append(identity)
                append("  ·  ")
                append(context.getString(R.string.diag_source, sourceName(rec.source)))
                // Device: 25 = injection channel, 15 = builtin mic. This answers "did injection
                // actually take effect" — far more useful than "policy registered", since a
                // registered policy with the target still reporting 15 means no takeover.
                if (rec.deviceType != 0) {
                    append("  ·  ")
                    append(deviceName(context, rec.deviceType))
                }
                if (rec.silenced) {
                    append("  ·  ")
                    append(context.getString(R.string.diag_silenced))
                }
            }
        }
        return verdict(context, list)?.let { "$it\n$body" } ?: body
    }

    /**
     * One-line answer to "did injection take effect". Judged only by which device the recording
     * clients actually landed on (`TYPE_REMOTE_SUBMIX` = our mix), shown on the Injection page so
     * failures are visible without digging logs. Scope must match the injection scope: exclude only
     * ourselves (the system recorder, uid 1000/OEM system uid, counts — the user may be testing
     * exactly that); count only capturable sources ([Injector.CAPTURABLE_PRESETS], else
     * VOICE_CALL etc. would raise false alarms); recordings with no device type (0) are excluded —
     * that means the ROM did not report, not that injection failed.
     */
    @android.annotation.SuppressLint("InlinedApi")
    private fun verdict(context: Context, list: List<Recorder>): String? {
        val relevant = list.filter {
            it.uid != Process.myUid() &&
                it.deviceType != 0 &&
                Injector.isCapturableSource(it.source)
        }
        if (relevant.isEmpty()) {
            return null
        }
        val captured = relevant.count { it.deviceType == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
        val real = relevant.size - captured
        return when {
            captured > 0 && real == 0 -> context.getString(R.string.diag_verdict_captured, captured)
            captured > 0 -> context.getString(R.string.diag_verdict_mixed, captured, real)
            else -> context.getString(R.string.diag_verdict_not_captured, real)
        }
    }

    @android.annotation.SuppressLint("InlinedApi")
    private fun deviceName(context: Context, type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> context.getString(R.string.diag_device_inject)
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> context.getString(R.string.diag_device_mic)
        else -> context.getString(R.string.diag_device, type)
    }

    private fun sourceName(source: Int): String = when (source) {
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
        MediaRecorder.AudioSource.VOICE_PERFORMANCE -> "VOICE_PERFORMANCE"
        else -> source.toString()
    }
}
