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

package io.github.mkckr0.audio_share_app.model

object NetworkConfigKeys {
    const val HOST = "host"
    const val PORT = "port"
}

object AudioConfigKeys {
    const val VOLUME = "volume"
    const val BUFFER_SCALE = "buffer_scale"
    const val LOUDNESS_ENHANCER = "loudness_enhancer"
    /** Milliseconds of audio to accumulate before the first write. 0 = off (current behaviour). */
    const val PREBUFFER_MS = "prebuffer_ms"
    /** v2 adaptive jitter buffer target in ms (default 15, range 5-80). */
    const val JITTER_MS = "jitter_ms"
}

object AppSettingsKeys {
    const val AUTO_RECONNECT = "auto_reconnect"
    const val WIFI_HIGH_PERF = "wifi_high_perf"

    // Low latency: the track is built with PERFORMANCE_MODE_LOW_LATENCY. Default on; falls back automatically when the device refuses.
    const val LOW_LATENCY = "low_latency"

    /**
     * Inject resampling: converts to the injection mix's required 48 kHz on the phone when the PC's
     * rate differs. Default on; off reproduces the old rejection of non-48 kHz streams ("needs
     * 48000") — an A/B switch for suspecting the resampler itself.
     */
    const val INJECT_RESAMPLE = "inject_resample"

    // Audio page: perceptual processing for the mic (inject) and speaker lanes. All default off: the core path does no processing.
    const val MIC_DENOISE = "mic_denoise"
    const val MIC_MONO = "mic_mono"
    const val MIC_AGC = "mic_agc"
    const val MIC_REVERB = "mic_reverb"
    const val SPEAKER_DENOISE = "speaker_denoise"
    const val SPEAKER_MONO = "speaker_mono"
    const val SPEAKER_AGC = "speaker_agc"
    const val SPEAKER_REVERB = "speaker_reverb"
}

/**
 * Uplink (phone mic → PC), independent of every switch above: its own toggle, threads and port,
 * usable whether receiving is on, off, or injecting. Only [ENABLED] persists; the rest is runtime state.
 */
object UplinkKeys {
    const val ENABLED = "uplink_enabled"
    /** Whether the device supports UNPROCESSED, used to caption the capture source in the UI. */
    const val UNPROCESSED = "uplink_unprocessed"
}

/**
 * Cloud relay (AudioDrop Relay 0.3.0). [CLOUD_RELAY_ENABLED] lives in appSettingsDataStore and
 * defaults to false; the imported invite/credential and the room UI choices live in the
 * app-private relayConfigDataStore. None of these values is ever written to logs.
 */
object RelayKeys {
    /** Master switch: false = the app behaves exactly like 0.2.1 (no callback, no service, no UI). */
    const val CLOUD_RELAY_ENABLED = "cloud_relay_enabled"

    // Imported invite / credential (relay_config).
    const val HOST = "relay_host"
    const val PORT = "relay_port"
    const val CA_DER = "relay_ca_der" // standard base64 of the CA certificate DER
    const val CA_SHA256 = "relay_ca_sha256"
    const val TOKEN = "relay_token"
    const val ROOM = "relay_room"
    const val IDENTITY = "relay_identity"
    const val TOKEN_ISSUED_AT = "relay_token_issued_at"
    const val TOKEN_EXPIRES_AT = "relay_token_expires_at"
    const val CAN_PUBLISH = "relay_token_can_publish"
    const val CAN_SUBSCRIBE = "relay_token_can_subscribe"

    // Room UI choices (relay_config).
    const val LISTEN_MODE = "relay_listen_mode"
    const val SELECTED_STREAM = "relay_selected_stream"
    const val SUBSCRIBED_STREAMS = "relay_subscribed_streams"
    const val PUBLISH_SOURCE = "relay_publish_source"
    const val INJECT_ENABLED = "relay_inject_enabled"
}

/**
 * Direct LAN (ADP/1, 0.3.0): host/join fields and UI choices in the app-private
 * direct_config DataStore. The pairing code is never logged.
 */
object DirectKeys {
    const val HOST = "direct_host"
    const val PORT = "direct_port"
    /** Guest join port; separate from [PORT] (host listen port) since 0.3.0. */
    const val PEER_PORT = "direct_peer_port"
    const val CODE = "direct_code"
    const val PUBLISH_SOURCE = "direct_publish_source"
    const val INJECT_ENABLED = "direct_inject_enabled"
}
