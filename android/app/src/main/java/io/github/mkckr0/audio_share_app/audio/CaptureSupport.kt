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

package io.github.mkckr0.audio_share_app.audio

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build

/**
 * Scans for apps whose audio cannot be captured by playback-capture → PC. Per platform rules, apps
 * with targetSdk < 29 are NOT capturable unless they explicitly set
 * `android:allowAudioPlaybackCapture="true"`; targetSdk >= 29 defaults to allowed. Only the first
 * class is reported: the explicit opt-out bit lives in the `@hide` `privateFlags`
 * (PRIVATE_FLAG_ALLOW_AUDIO_PLAYBACK_CAPTURE) with no public constant or getter, and
 * `isAudioPlaybackCaptureAllowed()` returns false on systems without the feature flag, misjudging
 * every app — so list only the documented-sure case and label it as inferred from targetSdk. A miss
 * costs an incomplete hint, nothing breaks (uncaptured audio is just silence).
 */
object CaptureSupport {

    /** Whether an app's playback can be captured. */
    enum class Verdict {
        /** Allowed (or explicitly allowed) by the platform. */
        CAPTURABLE,

        /** Not allowed (or explicitly forbidden) by the platform. */
        BLOCKED,

        /** Undeterminable — usually a system app or unreadable declaration. */
        UNKNOWN,
    }

    data class Entry(
        val packageName: String,
        val label: String,
        val targetSdk: Int,
        val verdict: Verdict,
        /**
         * Whether the verdict is certain. Always false for now: inferred from the documented
         * targetSdk < 29 rule only; the explicit declaration bit is unreadable.
         */
        val certain: Boolean,
    )

    /**
     * Scans installed apps and returns those that do NOT support playback capture. Meaningful only
     * on Android 10+: earlier systems have no `AudioPlaybackCapture` at all.
     */
    fun unsupportedApps(context: Context): List<Entry> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return emptyList()
        }

        val pm = context.packageManager
        val apps = runCatching {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList())

        val self = context.packageName
        return apps.asSequence()
            // Ourselves are excluded from capture anyway; listing us would only confuse.
            .filter { it.packageName != self }
            // System components with no UI (provider/service shells) are not "apps".
            .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            .mapNotNull { info -> classify(pm, info) }
            .filter { it.verdict == Verdict.BLOCKED }
            .sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
            .toList()
    }

    private fun classify(pm: PackageManager, info: ApplicationInfo): Entry? {
        val label = runCatching { pm.getApplicationLabel(info).toString() }
            .getOrDefault(info.packageName)

        // Infer from targetSdk only, and label it as a guess. Reflecting
        // `isAudioPlaybackCaptureAllowed()` looks precise but lies: it reads a privateFlags bit
        // gated by FLAG_AUDIO_PLAYBACK_CAPTURE_ALLOWANCE and returns false on systems without the
        // flag, misjudging every app as unsupported. Only report the documented targetSdk < 29 rule.
        val verdict = if (info.targetSdkVersion < Build.VERSION_CODES.Q) {
            Verdict.BLOCKED
        } else {
            Verdict.CAPTURABLE
        }

        return if (verdict == Verdict.BLOCKED) {
            Entry(
                packageName = info.packageName,
                label = label,
                targetSdk = info.targetSdkVersion,
                verdict = verdict,
                // Always a default-value inference, never a certain answer.
                certain = false,
            )
        } else {
            null
        }
    }
}
