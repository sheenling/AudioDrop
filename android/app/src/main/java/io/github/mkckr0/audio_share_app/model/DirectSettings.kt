/*
 *    Direct LAN (ADP/1, 0.3.0) preferences: persisted host/join fields and UI choices.
 *
 *    Stored in the app-private direct_config DataStore. The pairing code is a casual access
 *    gate (the transport is plaintext), never logged, and the host generates a fresh code on
 *    every start (only the guest-side code input is remembered here).
 */

package io.github.mkckr0.audio_share_app.model

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.mkckr0.audio_share_app.service.DirectProtocol
import kotlinx.coroutines.flow.first

/** Which side of a Direct LAN session this app plays. */
enum class DirectRole { HOST, GUEST }

/** Complete configuration handed to [io.github.mkckr0.audio_share_app.service.DirectService]. */
data class DirectSessionConfig(
    val role: DirectRole,
    val host: String = "",
    val port: Int = DirectProtocol.DEFAULT_PORT,
    val pairingCode: String = "",
    val publishSource: RelayPublishSource = RelayPublishSource.OFF,
    val injectEnabled: Boolean = false,
)

/** Persisted Direct screen fields, as shown in [io.github.mkckr0.audio_share_app.ui.screen.DirectScreen]. */
data class DirectSettings(
    val host: String = "",
    val port: String = DirectProtocol.DEFAULT_PORT.toString(),
    val peerPort: String = DirectProtocol.DEFAULT_PORT.toString(),
    val code: String = "",
    val publishSource: RelayPublishSource = RelayPublishSource.OFF,
    val injectEnabled: Boolean = false,
)

object DirectSettingsStore {

    /** Loads the persisted fields; missing or unusable values fall back to defaults. */
    suspend fun load(context: Context): DirectSettings {
        val p = context.directConfigDataStore.data.first()
        val port = p[stringPreferencesKey(DirectKeys.PORT)]
            ?.takeIf { it.isNotEmpty() }
            ?: DirectProtocol.DEFAULT_PORT.toString()
        val peerPort = p[stringPreferencesKey(DirectKeys.PEER_PORT)]
            ?.takeIf { it.isNotEmpty() }
            ?: port
        val source = p[stringPreferencesKey(DirectKeys.PUBLISH_SOURCE)]
            ?.let { runCatching { RelayPublishSource.valueOf(it) }.getOrNull() }
            ?: RelayPublishSource.OFF
        return DirectSettings(
            host = p[stringPreferencesKey(DirectKeys.HOST)].orEmpty(),
            port = port,
            peerPort = peerPort,
            code = p[stringPreferencesKey(DirectKeys.CODE)].orEmpty(),
            publishSource = source,
            injectEnabled = p[booleanPreferencesKey(DirectKeys.INJECT_ENABLED)] ?: false,
        )
    }

    suspend fun save(context: Context, settings: DirectSettings) {
        context.directConfigDataStore.edit { p ->
            p[stringPreferencesKey(DirectKeys.HOST)] = settings.host
            p[stringPreferencesKey(DirectKeys.PORT)] = settings.port
            p[stringPreferencesKey(DirectKeys.PEER_PORT)] = settings.peerPort
            p[stringPreferencesKey(DirectKeys.CODE)] = settings.code
            p[stringPreferencesKey(DirectKeys.PUBLISH_SOURCE)] = settings.publishSource.name
            p[booleanPreferencesKey(DirectKeys.INJECT_ENABLED)] = settings.injectEnabled
        }
    }
}
