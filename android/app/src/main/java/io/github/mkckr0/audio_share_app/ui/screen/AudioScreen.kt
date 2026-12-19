/*
 *    Phone screen 3 — Audio. Split by path, because the two paths are independent:
 *
 *      Mic     — what apps record through the injection mix; the switches that matter for calls and
 *                voice messages.
 *      Speaker — what the phone's speaker plays.
 *
 *    Each switch says what it is for in plain words, not what it is called in DSP literature. Two
 *    things were removed on purpose: volume (a duplicate of Home's speaker volume that could drift —
 *    Home owns volume now), and the stereo-width control (a subtle taste tweak nobody asked for;
 *    its useful half already comes with mono).
 */

package io.github.mkckr0.audio_share_app.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.NoiseAware
import androidx.compose.material.icons.filled.SpatialAudioOff
import androidx.compose.material.icons.filled.SurroundSound
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.audio.DspSettings
import io.github.mkckr0.audio_share_app.model.AppSettingsKeys
import io.github.mkckr0.audio_share_app.model.AudioConfigKeys
import io.github.mkckr0.audio_share_app.model.getFloat
import io.github.mkckr0.audio_share_app.service.AudioPlayer
import io.github.mkckr0.audio_share_app.ui.base.SliderConfig
import io.github.mkckr0.audio_share_app.ui.base.SwitchPreference
import kotlinx.coroutines.launch

@Composable
fun AudioScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Every switch flips a DataStore value and then refreshes the Dsp singletons, so the change is
    // audible on the very next packet instead of only after a restart.
    val refresh = { scope.launch { DspSettings.refresh(context) } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = context.getString(R.string.page_audio),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = context.getString(R.string.page_audio_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Current-audio info goes first: it is what users most want to confirm (actual sample rate,
        // whether low latency really engaged); every switch below is optional processing.
        CardBox {
            CardTitle(context.getString(R.string.section_track_info))
            Hint(context.getString(R.string.section_track_info_hint))
            val info = AudioPlayer.trackInfo
            if (info == null) {
                Hint(context.getString(R.string.track_none))
            } else {
                KeyValue(context.getString(R.string.track_sample_rate), "${info.sampleRate} Hz")
                KeyValue(
                    context.getString(R.string.track_channels),
                    if (info.channels == 1) context.getString(R.string.track_mono)
                    else context.getString(R.string.track_stereo),
                )
                KeyValue(context.getString(R.string.track_encoding),
                    info.wireEncoding.ifEmpty { info.encodingName })
                KeyValue(
                    context.getString(R.string.track_codec),
                    if (info.codec == "opus") context.getString(R.string.track_codec_opus)
                    else context.getString(R.string.track_codec_pcm),
                )
                KeyValue(context.getString(R.string.track_frame), "%.1f ms".format(info.frameMs))
                KeyValue(context.getString(R.string.track_jitter), "${info.jitterMs} ms")
                KeyValue(context.getString(R.string.track_late), "${info.late}")
                KeyValue(context.getString(R.string.track_plc), "${info.plc}")
                KeyValue(context.getString(R.string.track_buffer), "${info.bufferMs} ms")
                KeyValue(
                    context.getString(R.string.track_low_latency),
                    when {
                        info.lowLatencyActive -> context.getString(R.string.track_low_latency_active)
                        info.lowLatencyRequested -> context.getString(R.string.track_low_latency_fallback)
                        else -> context.getString(R.string.track_low_latency_off)
                    },
                )
            }
        }

        CardBox {
            CardTitle(context.getString(R.string.section_audio_mic))
            Hint(context.getString(R.string.section_audio_mic_hint))
            SwitchPreference(
                icon = Icons.Default.NoiseAware,
                key = AppSettingsKeys.MIC_DENOISE,
                title = context.getString(R.string.switch_denoise),
                summaryOn = "",
                summaryOff = context.getString(R.string.when_denoise),
                onChange = { refresh() },
            )
            SwitchPreference(
                icon = Icons.Default.SpatialAudioOff,
                key = AppSettingsKeys.MIC_MONO,
                title = context.getString(R.string.switch_mono),
                summaryOn = "",
                summaryOff = context.getString(R.string.when_mono),
                onChange = { refresh() },
            )
            SwitchPreference(
                icon = Icons.Default.VolumeUp,
                key = AppSettingsKeys.MIC_AGC,
                title = context.getString(R.string.switch_agc),
                summaryOn = "",
                summaryOff = context.getString(R.string.when_agc),
                onChange = { refresh() },
            )
            SwitchPreference(
                icon = Icons.Default.SurroundSound,
                key = AppSettingsKeys.MIC_REVERB,
                title = context.getString(R.string.switch_reverb),
                summaryOn = "",
                summaryOff = context.getString(R.string.when_reverb),
                onChange = { refresh() },
            )
        }

        CardBox {
            CardTitle(context.getString(R.string.section_audio_speaker))
            Hint(context.getString(R.string.section_audio_speaker_hint))
            SwitchPreference(
                icon = Icons.Default.NoiseAware,
                key = AppSettingsKeys.SPEAKER_DENOISE,
                title = context.getString(R.string.switch_denoise),
                summaryOn = "",
                summaryOff = context.getString(R.string.when_denoise),
                onChange = { refresh() },
            )
            SwitchPreference(
                icon = Icons.Default.SpatialAudioOff,
                key = AppSettingsKeys.SPEAKER_MONO,
                title = context.getString(R.string.switch_mono),
                summaryOn = "",
                summaryOff = context.getString(R.string.when_mono),
                onChange = { refresh() },
            )
            SwitchPreference(
                icon = Icons.Default.VolumeUp,
                key = AppSettingsKeys.SPEAKER_AGC,
                title = context.getString(R.string.switch_agc),
                summaryOn = "",
                summaryOff = context.getString(R.string.when_agc),
                onChange = { refresh() },
            )
            SwitchPreference(
                icon = Icons.Default.SurroundSound,
                key = AppSettingsKeys.SPEAKER_REVERB,
                title = context.getString(R.string.switch_reverb),
                summaryOn = "",
                summaryOff = context.getString(R.string.when_reverb),
                onChange = { refresh() },
            )
        }

        CardBox {
            CardTitle(context.getString(R.string.section_audio_latency))
            Hint(context.getString(R.string.section_audio_latency_hint))
            SliderConfig(
                key = AudioConfigKeys.BUFFER_SCALE,
                title = context.getString(R.string.label_buffer_scale),
                valueFormatter = { "%1.0fx".format(it) },
                defaultValue = remember { context.getFloat(R.string.default_buffer_scale) },
                valueRange = 1f..10f,
                step = 1f,
            )
            Hint(context.getString(R.string.buffer_scale_when))
            SliderConfig(
                key = AudioConfigKeys.JITTER_MS,
                title = context.getString(R.string.label_jitter_buffer),
                valueFormatter = { "%1.0f ms".format(it) },
                defaultValue = remember { context.getFloat(R.string.default_jitter_ms) },
                valueRange = 5f..80f,
                step = 5f,
            )
            Hint(context.getString(R.string.jitter_when))
            // Legacy v1 pre-buffer; v2 uses the jitter buffer target above.
            SliderConfig(
                key = AudioConfigKeys.PREBUFFER_MS,
                title = context.getString(R.string.label_prebuffer),
                valueFormatter = { "%1.0f ms".format(it) },
                defaultValue = remember { context.getFloat(R.string.default_prebuffer_ms) },
                valueRange = 0f..150f,
                step = 10f,
            )
            Hint(context.getString(R.string.prebuffer_when))
        }

        CardBox {
            CardTitle(context.getString(R.string.section_audio_loudness))
            Hint(context.getString(R.string.section_audio_loudness_hint))
            SliderConfig(
                key = AudioConfigKeys.LOUDNESS_ENHANCER,
                title = context.getString(R.string.label_loudness_enhancer),
                valueFormatter = { "%1.0fmB".format(it) },
                defaultValue = remember { context.getFloat(R.string.default_loudness_enhancer) },
                valueRange = 0f..3000f,
                step = 100f,
            )
            Hint(context.getString(R.string.loudness_when))
        }

        CardBox {
            CardTitle(context.getString(R.string.section_audio_volume_hint_title))
            Hint(context.getString(R.string.section_audio_volume_hint))
        }
    }
}
