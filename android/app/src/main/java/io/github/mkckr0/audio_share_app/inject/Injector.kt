/*
 *    The audio-policy half of the M1 injection path.
 *
 *    Everything here is reflection: AudioMixingRule / AudioMix / AudioPolicy are @SystemApi and are
 *    not in the public android.jar. The call sequence is the platform API itself — the same one
 *    MIT-licensed VirtuMic uses in StandardLoopbackPolicySession.kt.
 *
 *    This object deliberately does no threading and no UI: it builds the policy, hands back the
 *    AudioTrack the framework created for the mix, and reports what failed as text.
 */

package io.github.mkckr0.audio_share_app.inject

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.util.Log

class InjectionError(message: String) : Exception(message)

/** One registered mix: keep it alive for as long as the target app should hear us. */
class InjectionSession(
    val policy: Any,
    val mix: Any,
    val track: AudioTrack?,
    val targetUids: Set<Int>,
    val format: AudioFormat,
) {
    fun unregister(context: Context) {
        try {
            track?.let {
                it.stop()
                it.release()
            }
        } catch (_: Throwable) {
        }
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            AudioManager::class.java
                .getMethod("unregisterAudioPolicy", policy.javaClass)
                .invoke(am, policy)
        } catch (t: Throwable) {
            Log.w(TAG, "unregisterAudioPolicy failed: $t")
        }
    }

    companion object {
        private const val TAG = "InjectionSession"
    }
}

object Injector {

    private const val TAG = "Injector"

    const val SAMPLE_RATE = 48_000
    const val CHANNEL_MASK = AudioFormat.CHANNEL_OUT_STEREO
    const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

    /**
     * The capture presets `AudioAttributes.Builder.setCapturePreset()` accepts from a normal app.
     *
     * 0 DEFAULT, 1 MIC, 5 CAMCORDER, 6 VOICE_RECOGNITION, 7 VOICE_COMMUNICATION, 9 UNPROCESSED,
     * 10 VOICE_PERFORMANCE. 2/3/4 (VOICE_UPLINK/DOWNLINK/CALL) and 8 (REMOTE_SUBMIX) are
     * privileged-only and are deliberately not shadowed: cellular call audio must keep using the
     * real microphone.
     *
     * Shared by the policy builder, the retake watchdog and the diagnostics card so the three
     * cannot drift apart; a source outside this set is not capturable at all, no matter how many
     * times the policy is re-registered.
     */
    val CAPTURABLE_PRESETS = intArrayOf(0, 1, 5, 6, 7, 9, 10)

    fun isCapturableSource(source: Int): Boolean = source in CAPTURABLE_PRESETS

    /**
     * Every package that declares RECORD_AUDIO, as uids — **except ourselves**.
     *
     * Excluding ourselves is mandatory: our own app declares RECORD_AUDIO for the uplink, and if
     * our uid entered the match set the uplink recording would be routed into the injection mix —
     * the PC would hear its own just-sent audio (a full echo loop). Package visibility is handled
     * in the manifest (QUERY_ALL_PACKAGES).
     */
    @Suppress("DEPRECATION")
    private fun recorderUids(context: Context): Set<Int> =
        context.packageManager
            .getInstalledPackages(android.content.pm.PackageManager.GET_PERMISSIONS)
            .asSequence()
            .filter { it.requestedPermissions?.contains(android.Manifest.permission.RECORD_AUDIO) == true }
            .mapNotNull { it.applicationInfo?.uid }
            .filter { it != Process.myUid() }
            .toSet()

    private var classes: Classes? = null
    private var hiddenApiExempt = false

    /**
     * Uids matched by the last policy registration. The uplink reads it to tell whether the target
     * is using a capture source, so it can avoid a shared input. An empty set means "all apps" or
     * not yet registered — the caller treats any third-party recording as a potential conflict.
     */
    @Volatile
    private var _targetUids: Set<Int> = emptySet()

    /** Read by [io.github.mkckr0.audio_share_app.audio.MicCapture]. */
    fun currentTargetUids(): Set<Int> = _targetUids

    private class Classes(
        val mixingRule: Class<*>,
        val mixingRuleBuilder: Class<*>,
        val mix: Class<*>,
        val mixBuilder: Class<*>,
        val policy: Class<*>,
        val policyBuilder: Class<*>,
    )

    private fun loadClasses(): Classes {
        classes?.let { return it }
        val c = try {
            Classes(
                Class.forName("android.media.audiopolicy.AudioMixingRule"),
                Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder"),
                Class.forName("android.media.audiopolicy.AudioMix"),
                Class.forName("android.media.audiopolicy.AudioMix\$Builder"),
                Class.forName("android.media.audiopolicy.AudioPolicy"),
                Class.forName("android.media.audiopolicy.AudioPolicy\$Builder"),
            )
        } catch (t: Throwable) {
            throw InjectionError("hidden audio-policy classes are not reachable: ${t.javaClass.simpleName}: ${t.message}")
        }
        classes = c
        return c
    }

    /**
     * Lifts the hidden-API restriction for this process.
     *
     * The same call is made before touching VMRuntime/AudioMix internals (a common Android trick).
     * It is a no-op on builds where the exemption is not available;
     * the caller decides whether that matters.
     */
    fun tryExemptHiddenApi(): Boolean {
        if (hiddenApiExempt) {
            return true
        }
        hiddenApiExempt = try {
            val vm = Class.forName("dalvik.system.VMRuntime")
            val runtime = vm.getMethod("getRuntime").invoke(null)
            vm.getMethod("setHiddenApiExemptions", Array<String>::class.java)
                .invoke(runtime, arrayOf("L"))
            Log.i(TAG, "hidden-API exemptions lifted (\"L\")")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "hidden-API exemption failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
        return hiddenApiExempt
    }

    /**
     * Expands the selected uids to the actual uids of all packages under them. QQ/WeChat record in
     * `:audio`/`:record` subprocesses sharing the main uid, so uid matching already covers them;
     * this is defensive — some ROMs give the same app's processes different uids (work profile,
     * vendor isolation) and matching only the main uid misses the recording one. Lookup goes by
     * package-name prefix (`com.tencent.mm` matches `com.tencent.mm:audio`, Android's `pkg:process`
     * naming), not by uid, because `getPackagesForUid` only returns packages sharing that exact
     * uid. Costs one `getInstalledPackages`, once per policy registration, never on the hot path.
     */
    private fun expandSharedUids(context: Context, uids: Set<Int>): Set<Int> {
        if (uids.isEmpty()) {
            return uids
        }
        val pm = context.packageManager
        // First collect the package names of the selected uids.
        val selectedPackages: Set<String> = uids.flatMap { uid ->
            val names: List<String> = runCatching {
                pm.getPackagesForUid(uid)?.toList() ?: emptyList()
            }.getOrDefault(emptyList())
            names
        }.toSet()
        if (selectedPackages.isEmpty()) {
            return uids
        }
        val result = HashSet<Int>(uids.size * 2)
        result.addAll(uids)
        @Suppress("DEPRECATION")
        val installed: List<android.content.pm.PackageInfo> = runCatching {
            pm.getInstalledPackages(android.content.pm.PackageManager.GET_PERMISSIONS)
        }.getOrDefault(emptyList())
        for (pkg in installed) {
            val name = pkg.packageName
            // Same name or same app's subprocess only: `com.foo` matches `com.foo:audio` but not
            // `com.foobar` (the split must be exactly at the separator).
            val related = selectedPackages.any { sel ->
                name == sel || name.startsWith("$sel:")
            }
            if (related) {
                pkg.applicationInfo?.uid?.let { result.add(it) }
            }
        }
        if (result.size != uids.size) {
            Log.i(TAG, "expanded ${uids.size} selected uid(s) to ${result.size} (shared/sub-process packages)")
        }
        return result
    }

    private fun intField(cls: Class<*>, name: String): Int =
        cls.getField(name).getInt(null)

    /**
     * Registers a MIX_ROLE_INJECTOR policy that routes whatever we write into the recorders of
     * [targetUids] — or, with [allApps], into every recorder that uses one of the standard capture
     * presets — and asks the framework for the track that feeds it.
     *
     * Every step is checked because the failure modes are different on every ROM: no
     * MODIFY_AUDIO_ROUTING (returns -1), policy rejected (non-zero), or the mix registered but
     * createAudioTrackSource() returning null.
     */
    fun register(context: Context, targetUids: Set<Int>, allApps: Boolean): InjectionSession {
        require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "audio-policy injection needs Android 10+"
        }
        require(allApps || targetUids.isNotEmpty()) { "no target app selected" }
        tryExemptHiddenApi()
        val c = loadClasses()

        val ruleBuilder = try {
            c.mixingRuleBuilder.getDeclaredConstructor().newInstance()
        } catch (t: Throwable) {
            throw InjectionError("AudioMixingRule.Builder(): ${t.javaClass.simpleName}: ${t.message}")
        }

        var roleMode: String
        try {
            val role = intField(c.mixingRule, "MIX_ROLE_INJECTOR")
            c.mixingRuleBuilder.getMethod("setTargetMixRole", Int::class.javaPrimitiveType)
                .invoke(ruleBuilder, role)
            roleMode = "MIX_ROLE_INJECTOR"
        } catch (t: Throwable) {
            try {
                val type = intField(c.mix, "MIX_TYPE_RECORDERS")
                c.mixingRuleBuilder.getMethod("setTargetMixType", Int::class.javaPrimitiveType)
                    .invoke(ruleBuilder, type)
                roleMode = "MIX_TYPE_RECORDERS (fallback)"
            } catch (t2: Throwable) {
                throw InjectionError("neither setTargetMixRole nor setTargetMixType: ${t2.javaClass.simpleName}: ${t2.message}")
            }
        }

        // Never mix rule dimensions, but AND/OR semantics differ by API level. Android 14+:
        // areMixCriteriaMatched() (AudioPolicyMix.cpp) lets EXCLUDE veto first, then requires all
        // present positive dimensions to hit. Android 12/13: every criterion is OR'ed
        // ((MATCH_PRESET && src==) || (EXCLUDE_PRESET && src!=) || (MATCH_UID && uid==) || ...).
        // Either way, writing both uid and capture-preset dimensions in one rule makes the range
        // explode (14+ matches almost nothing; 12/13 unions both sides), so pick one per mode:
        // all-apps → capture presets only (uid-independent, immune to package visibility and
        // process isolation — the true "all apps"); per-app → uid only.
        val ruleMatchUid = intField(c.mixingRule, "RULE_MATCH_UID")
        val rulePreset = intField(c.mixingRule, "RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET")

        var uidRules = 0
        var uidFailures = 0
        var presetRules = 0
        var expandedUids: Set<Int> = emptySet()

        fun addUidRules(uids: Set<Int>) {
            for (uid in uids) {
                val ok = runCatching {
                    c.mixingRuleBuilder
                        .getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
                        .invoke(ruleBuilder, ruleMatchUid, Integer.valueOf(uid))
                }.isSuccess
                if (ok) {
                    uidRules++
                } else {
                    uidFailures++
                }
            }
        }

        fun addPresetRules(): Int {
            var added = 0
            try {
                val aab = Class.forName("android.media.AudioAttributes\$Builder")
                val setCapturePreset =
                    aab.getMethod("setCapturePreset", Int::class.javaPrimitiveType)
                val aabBuild = aab.getMethod("build")
                // `setCapturePreset`'s switch accepts exactly these 7 (AOSP AudioAttributes.Builder):
                // 0 DEFAULT, 1 MIC, 5 CAMCORDER, 6 VOICE_RECOGNITION, 7 VOICE_COMMUNICATION,
                // 9 UNPROCESSED, 10 VOICE_PERFORMANCE. 2/3/4 (VOICE_UPLINK/DOWNLINK/CALL) and
                // 8 (REMOTE_SUBMIX) are only accepted by setInternalCapturePreset — a normal app
                // must not and need not take those over.
                for (preset in CAPTURABLE_PRESETS) {
                    val ok = runCatching {
                        val attrs = aabBuild.invoke(
                            setCapturePreset.invoke(aab.getConstructor().newInstance(), preset)
                        )
                        c.mixingRuleBuilder
                            .getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
                            .invoke(ruleBuilder, rulePreset, attrs)
                    }.isSuccess
                    if (ok) {
                        added++
                    }
                }
            } catch (t: Throwable) {
                Log.w(
                    TAG,
                    "capture-preset rules unavailable: ${t.javaClass.simpleName}: ${t.message}"
                )
            }
            return added
        }

        if (allApps) {
            presetRules = addPresetRules()
            if (presetRules == 0) {
                // setCapturePreset blocked by hidden-API limits: fall back to the uid dimension.
                // Coverage is then limited by package visibility, but better than no rule at all.
                Log.w(TAG, "no capture-preset rule accepted; falling back to uid matching")
                expandedUids = recorderUids(context)
                if (expandedUids.isEmpty()) {
                    throw InjectionError("no installed app declares RECORD_AUDIO")
                }
                addUidRules(expandedUids)
                if (uidRules == 0) {
                    throw InjectionError("addMixRule failed for every recorder uid ($uidFailures)")
                }
            }
        } else {
            // Per-app mode: match only the selected apps. Expanding selected uids to same-prefix
            // packages covers ROMs where an app's processes have separate uids (a safety net —
            // subprocesses normally share the uid).
            expandedUids = expandSharedUids(context, targetUids)
            addUidRules(expandedUids)
            if (uidRules == 0) {
                // Zero accepted means the selected apps are not on this user — must error out.
                throw InjectionError("addMixRule failed for every selected uid ($uidFailures)")
            }
        }
        if (uidFailures > 0) {
            Log.w(TAG, "$uidFailures uid rule(s) rejected, $uidRules accepted")
        }

        // Exclude ourselves — only possible on Android 14+. There, areMixCriteriaMatched() checks
        // EXCLUDE first (a hit kills the whole rule), so "preset rules + EXCLUDE_UID(self)" is
        // exactly "every recording with these sources except ours". On 12/13 never add it: criteria
        // are OR'ed, `EXCLUDE_UID != self` is true for every other uid, so it would drag in all
        // recording apps (even VOICE_CALL) while still failing to exclude us. Those versions rely on
        // the second line of defense instead: while injecting, MicCapture setPreferredDevice's the
        // uplink recording to a real input (APM's explicitRoutingDevice branch wins over mix
        // matching). MATCH and EXCLUDE are mutually exclusive within a dimension, so per-app mode
        // (uid rules only) never adds it anyway.
        var selfExcluded = false
        if (uidRules == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            selfExcluded = runCatching {
                c.mixingRuleBuilder
                    .getMethod("excludeMixRule", Int::class.javaPrimitiveType, Any::class.java)
                    .invoke(ruleBuilder, ruleMatchUid, Integer.valueOf(Process.myUid()))
            }.isSuccess
            if (!selfExcluded) {
                Log.w(TAG, "excludeMixRule(self) rejected; our own recorder may hear the injection")
            }
        } else if (uidRules == 0) {
            Log.i(
                TAG,
                "sdk ${Build.VERSION.SDK_INT}: mix criteria are OR'ed, EXCLUDE_UID would match " +
                    "every other uid; own uplink is pinned to a real input instead",
            )
        }

        val rule = c.mixingRuleBuilder.getMethod("build").invoke(ruleBuilder)

        // Allow privacy-sensitive sources like VOICE_COMMUNICATION into the injection mix.
        // Source-checked (AOSP 13 and 15 AudioPolicyMix.cpp identical): the field is only read in
        // the playback-capture branch (`if (mix->mMixType == MIX_TYPE_PLAYERS)` in mixMatch());
        // MIX_TYPE_RECORDERS never reads it — QQ voice being injected is due to capture-preset 7
        // matching plus the target retaking the mic after registration, not this flag. Set it
        // anyway: harmless for recorder mixes, and if an OEM moves it into the recorder branch the
        // default false would not block. @SystemApi hidden method, reflection only; failure logs.
        var voiceCommAllowed = false
        runCatching {
            c.mixingRule.getMethod("setVoiceCommunicationCaptureAllowed", Boolean::class.javaPrimitiveType)
                .invoke(rule, true)
            voiceCommAllowed = true
        }.onFailure {
            Log.w(TAG, "setVoiceCommunicationCaptureAllowed unavailable: ${it.javaClass.simpleName}: ${it.message}")
        }

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(CHANNEL_MASK)
            .setEncoding(ENCODING)
            .build()

        val mix = try {
            val builder = c.mixBuilder.getDeclaredConstructor(c.mixingRule).newInstance(rule)
            c.mixBuilder.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
                .invoke(builder, intField(c.mix, "ROUTE_FLAG_LOOP_BACK"))
            c.mixBuilder.getMethod("setFormat", AudioFormat::class.java).invoke(builder, format)
            c.mixBuilder.getMethod("build").invoke(builder)
        } catch (t: Throwable) {
            throw InjectionError("AudioMix build: ${t.javaClass.simpleName}: ${t.message}")
        }

        val policy = try {
            val builder = c.policyBuilder.getDeclaredConstructor(Context::class.java).newInstance(context)
            c.policyBuilder.getMethod("addMix", c.mix).invoke(builder, mix)
            c.policyBuilder.getMethod("build").invoke(builder)
        } catch (t: Throwable) {
            throw InjectionError("AudioPolicy build: ${t.javaClass.simpleName}: ${t.message}")
        }

        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val rc = try {
            AudioManager::class.java
                .getMethod("registerAudioPolicy", c.policy)
                .invoke(am, policy) as Int
        } catch (t: Throwable) {
            throw InjectionError("registerAudioPolicy call: ${t.javaClass.simpleName}: ${t.message}")
        }
        if (rc != 0) {
            throw InjectionError("registerAudioPolicy returned $rc ($roleMode, uid=$targetUids)")
        }

        val track = try {
            c.policy.getMethod("createAudioTrackSource", c.mix).invoke(policy, mix) as? AudioTrack
        } catch (t: Throwable) {
            Log.w(TAG, "createAudioTrackSource threw: ${t.javaClass.simpleName}: ${t.message}")
            null
        }

        track?.let {
            runCatching {
                Log.i(
                    TAG,
                    "inject track buffer: rate=${it.sampleRate} ch=${it.channelCount} " +
                        "size=${it.bufferSizeInFrames}f capacity=${it.bufferCapacityInFrames}f"
                )
            }
        }

        Log.i(
            TAG,
            "policy registered: $roleMode allApps=$allApps uidRules=$uidRules " +
                "presetRules=$presetRules rejected=$uidFailures targets=$targetUids " +
                "track=${track != null} sdk=${Build.VERSION.SDK_INT} uidSelf=${Process.myUid()} " +
                "selfExclude=$selfExcluded voiceCommCapture=$voiceCommAllowed"
        )
        // The uplink side uses this set to avoid sharing a recording input with the target. In
        // all-apps mode it is stored empty, making the caller treat any third-party recording as a
        // potential conflict — the more conservative and more correct judgment.
        _targetUids = if (allApps) emptySet() else expandedUids
        return InjectionSession(policy, mix, track, targetUids, format)
    }
}
