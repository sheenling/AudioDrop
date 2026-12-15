/*
 *    Phone-side preferences that the injection instrumentation must read synchronously, from the
 *    same process but outside the Compose tree. Plain SharedPreferences on purpose: DataStore is
 *    coroutine-only and the instrumentation runs before any UI exists.
 */

package io.github.mkckr0.audio_share_app.model

import android.content.Context

enum class AudioMode {
    LISTEN, // speaker: decode and play only
    INJECT, // inject mic: feed other apps' recordings only
    BOTH,   // both
}

enum class MicPolicy {
    VIRTUAL, // take over all recording apps (default)
    SYSTEM,  // follow the app selection: only checked apps, the rest keep the real mic
}

class InjectionPrefs(context: Context) {

    private val sp = context.getSharedPreferences("injection", Context.MODE_PRIVATE)

    init {
        // Old versions defaulted mode to LISTEN, so the page always looked like "speaker selected".
        // The new semantics are "nothing chosen = null"; clear that implicit default once on upgrade.
        if (!sp.getBoolean(KEY_MODE_RESET, false)) {
            sp.edit().remove(KEY_MODE).putBoolean(KEY_MODE_RESET, true).apply()
        }
    }

    /**
     * How receiving plays out — null = the user has not chosen. "Not chosen" and "speaker chosen"
     * are distinct states: the former highlights no chip and shows no speaker volume bar. It used to
     * default to LISTEN, so the page always looked like speaker was selected.
     */
    var mode: AudioMode?
        get() = runCatching { AudioMode.valueOf(sp.getString(KEY_MODE, null) ?: "") }.getOrNull()
        set(value) = sp.edit().putString(KEY_MODE, value?.name).apply()

    var micPolicy: MicPolicy
        get() = runCatching { MicPolicy.valueOf(sp.getString(KEY_POLICY, null) ?: "VIRTUAL") }
            .getOrDefault(MicPolicy.VIRTUAL)
        set(value) = sp.edit().putString(KEY_POLICY, value.name).apply()

    /** Target apps by UID. Used only when [micPolicy] is SYSTEM. */
    var targetUids: Set<Int>
        get() = sp.getStringSet(KEY_TARGETS, emptySet())
            .orEmpty()
            .mapNotNull { it.toIntOrNull() }
            .toSet()
        set(value) = sp.edit().putStringSet(KEY_TARGETS, value.map { it.toString() }.toSet()).apply()

    /**
     * Which microphone sends ("AUTO" / "BUILTIN" / "HEADSET").
     *
     * With a mic headset plugged in, the system routes recording to it by default and the user has
     * no other way to use the builtin mic. This affects only our own AudioRecord — apps like WeChat
     * cannot be influenced (platform limit).
     */
    var micInput: String
        get() = sp.getString(KEY_MIC_INPUT, null) ?: "AUTO"
        set(value) = sp.edit().putString(KEY_MIC_INPUT, value).apply()

    /** Send channel count ("AUTO" / "MONO" / "STEREO"). AUTO = try mono first, fall back to stereo. */
    var micChannels: String
        get() = sp.getString(KEY_MIC_CHANNELS, null) ?: "AUTO"
        set(value) = sp.edit().putString(KEY_MIC_CHANNELS, value).apply()

    var gainPercent: Int
        get() = sp.getInt(KEY_GAIN, 100)
        set(value) = sp.edit().putInt(KEY_GAIN, value.coerceIn(0, 200)).apply()

    /** Speaker volume, kept separately so switching through mic mode does not lose it. */
    var speakerVolume: Float
        get() = sp.getFloat(KEY_SPEAKER_VOLUME, 1f).coerceIn(0f, 1f)
        set(value) = sp.edit().putFloat(KEY_SPEAKER_VOLUME, value.coerceIn(0f, 1f)).apply()

    /**
     * The send master switch remembers which lane was last used ("MIC" / "PLAYBACK") and reuses it
     * on the next enable. Kept as a plain string so this class stays free of service-layer types.
     */
    var lastUplinkSource: String
        get() = sp.getString(KEY_UPLINK_SOURCE, null) ?: "MIC"
        set(value) = sp.edit().putString(KEY_UPLINK_SOURCE, value).apply()

    /**
     * True once a pairing handshake has succeeded on this install. It is only a hint: adbd may have
     * forgotten our key (wireless debugging toggled), in which case the automatic attempt simply fails and the
     * UI falls back to asking for the code again.
     */
    var everPaired: Boolean
        get() = sp.getBoolean(KEY_EVER_PAIRED, false)
        set(value) = sp.edit().putBoolean(KEY_EVER_PAIRED, value).apply()

    /** Which route provides the shell identity: "wireless", "shizuku" or "root". */
    var channel: String
        get() = sp.getString(KEY_CHANNEL, null) ?: "wireless"
        set(value) = sp.edit().putString(KEY_CHANNEL, value).apply()

    fun targetPackage(context: Context, uid: Int): String? =
        runCatching {
            context.packageManager.getPackagesForUid(uid)?.firstOrNull()
        }.getOrNull()

    companion object {
        private const val KEY_MODE = "mode"
        private const val KEY_MODE_RESET = "mode_reset_v2"
        private const val KEY_POLICY = "mic_policy"
        private const val KEY_TARGETS = "target_uids"
        private const val KEY_GAIN = "gain_percent"
        private const val KEY_EVER_PAIRED = "ever_paired"
        private const val KEY_CHANNEL = "channel"
        private const val KEY_SPEAKER_VOLUME = "speaker_volume"
        private const val KEY_UPLINK_SOURCE = "uplink_source"
        private const val KEY_MIC_INPUT = "mic_input"
        private const val KEY_MIC_CHANNELS = "mic_channels"
    }
}
