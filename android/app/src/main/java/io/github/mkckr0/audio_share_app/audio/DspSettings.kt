/*
 *    Reads the Audio page switches out of DataStore into the two [Dsp] instances. DataStore is
 *    coroutine-only while both hot paths (`InjectRuntime.feed`, `AudioPlayer`'s write) run on plain
 *    threads, so switches are copied into the singletons instead of read per packet; [refresh] is
 *    called when playback starts and whenever a switch is flipped.
 */

package io.github.mkckr0.audio_share_app.audio

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import io.github.mkckr0.audio_share_app.model.AppSettingsKeys
import io.github.mkckr0.audio_share_app.model.appSettingsDataStore
import kotlinx.coroutines.flow.first

object DspSettings {

    /** Copies the switches into [Dsp.mic] and [Dsp.speaker]. Safe to call often. */
    suspend fun refresh(context: Context) {
        val s = runCatching { context.appSettingsDataStore.data.first() }.getOrNull() ?: return
        fun on(key: String) = s[booleanPreferencesKey(key)] ?: false

        Dsp.mic.denoise = on(AppSettingsKeys.MIC_DENOISE)
        Dsp.mic.mono = on(AppSettingsKeys.MIC_MONO)
        Dsp.mic.agc = on(AppSettingsKeys.MIC_AGC)
        Dsp.mic.reverb = on(AppSettingsKeys.MIC_REVERB)

        Dsp.speaker.denoise = on(AppSettingsKeys.SPEAKER_DENOISE)
        Dsp.speaker.mono = on(AppSettingsKeys.SPEAKER_MONO)
        Dsp.speaker.agc = on(AppSettingsKeys.SPEAKER_AGC)
        Dsp.speaker.reverb = on(AppSettingsKeys.SPEAKER_REVERB)
    }
}
