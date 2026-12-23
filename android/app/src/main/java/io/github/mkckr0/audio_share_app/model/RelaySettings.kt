/*
 *    Cloud relay preferences (0.3.0): persisted invite/credential fields and room UI choices.
 *
 *    The invite and token are credentials: they live only in the app-private relay_config
 *    DataStore and are never logged. The master switch (cloud_relay_enabled) lives in
 *    app_settings, defaults to false and is written through SettingsSwitchPreference, which is
 *    why it is a separate key from the rest.
 */

package io.github.mkckr0.audio_share_app.model

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.github.mkckr0.audio_share_app.service.B64Codec
import io.github.mkckr0.audio_share_app.service.RelayInvite
import io.github.mkckr0.audio_share_app.service.RelayListenMode
import io.github.mkckr0.audio_share_app.service.RelayTokenPayload
import kotlinx.coroutines.flow.first

/** Where cloud audio comes from when publishing into the room. */
enum class RelayPublishSource { OFF, MIC, DEVICE }

/** Persisted room choices as shown in the Cloud / Room screen. */
data class RelayRoomSettings(
    val listenMode: RelayListenMode = RelayListenMode.SINGLE,
    val selectedStreamId: Int = 0,
    val subscribed: Set<Int> = emptySet(),
    val publishSource: RelayPublishSource = RelayPublishSource.OFF,
    val injectEnabled: Boolean = false,
)

/** Complete configuration handed to [io.github.mkckr0.audio_share_app.service.RelayService]. */
data class RelaySessionConfig(
    val invite: RelayInvite,
    val room: RelayRoomSettings = RelayRoomSettings(),
) {
    val muted: Set<Int> get() = emptySet()
}

object RelaySettingsStore {

    // ---- master switch (app_settings)

    suspend fun loadMasterEnabled(context: Context): Boolean =
        context.appSettingsDataStore.data.first()[booleanPreferencesKey(RelayKeys.CLOUD_RELAY_ENABLED)] ?: false

    suspend fun setMasterEnabled(context: Context, enabled: Boolean) {
        context.appSettingsDataStore.edit { prefs ->
            prefs[booleanPreferencesKey(RelayKeys.CLOUD_RELAY_ENABLED)] = enabled
        }
    }

    // ---- invite / credential (relay_config)

    /** Loads the stored invite, or null when none is saved / the stored data is unusable. */
    suspend fun loadInvite(context: Context): RelayInvite? {
        val p = context.relayConfigDataStore.data.first()
        val host = p[stringPreferencesKey(RelayKeys.HOST)] ?: return null
        val port = p[intPreferencesKey(RelayKeys.PORT)] ?: return null
        val caBase64 = p[stringPreferencesKey(RelayKeys.CA_DER)] ?: return null
        val token = p[stringPreferencesKey(RelayKeys.TOKEN)] ?: return null
        val room = p[stringPreferencesKey(RelayKeys.ROOM)] ?: return null
        val identity = p[stringPreferencesKey(RelayKeys.IDENTITY)] ?: return null
        return runCatching {
            val caDer = B64Codec.decodeStd(caBase64)
            RelayInvite(
                version = 1,
                host = host,
                port = port,
                caDer = caDer,
                caBase64 = caBase64,
                token = token,
                tokenPayload = RelayTokenPayload(
                    room = room,
                    identity = identity,
                    canPublish = p[booleanPreferencesKey(RelayKeys.CAN_PUBLISH)] ?: false,
                    canSubscribe = p[booleanPreferencesKey(RelayKeys.CAN_SUBSCRIBE)] ?: true,
                    issuedAt = p[longPreferencesKey(RelayKeys.TOKEN_ISSUED_AT)]?.takeIf { it > 0L },
                    expiresAt = p[longPreferencesKey(RelayKeys.TOKEN_EXPIRES_AT)]?.takeIf { it > 0L },
                ),
                caSha256 = p[stringPreferencesKey(RelayKeys.CA_SHA256)]
                    ?: io.github.mkckr0.audio_share_app.service.RelayFingerprint.sha256Hex(caDer),
            )
        }.getOrNull()
    }

    suspend fun saveInvite(context: Context, invite: RelayInvite) {
        context.relayConfigDataStore.edit { p ->
            p[stringPreferencesKey(RelayKeys.HOST)] = invite.host
            p[intPreferencesKey(RelayKeys.PORT)] = invite.port
            p[stringPreferencesKey(RelayKeys.CA_DER)] = invite.caBase64
            p[stringPreferencesKey(RelayKeys.CA_SHA256)] = invite.caSha256
            p[stringPreferencesKey(RelayKeys.TOKEN)] = invite.token
            p[stringPreferencesKey(RelayKeys.ROOM)] = invite.room
            p[stringPreferencesKey(RelayKeys.IDENTITY)] = invite.identity
            p[booleanPreferencesKey(RelayKeys.CAN_PUBLISH)] = invite.tokenPayload.canPublish
            p[booleanPreferencesKey(RelayKeys.CAN_SUBSCRIBE)] = invite.tokenPayload.canSubscribe
            p[longPreferencesKey(RelayKeys.TOKEN_ISSUED_AT)] = invite.tokenPayload.issuedAt ?: 0L
            p[longPreferencesKey(RelayKeys.TOKEN_EXPIRES_AT)] = invite.tokenPayload.expiresAt ?: 0L
        }
    }

    suspend fun clearInvite(context: Context) {
        context.relayConfigDataStore.edit { p ->
            p.remove(stringPreferencesKey(RelayKeys.HOST))
            p.remove(intPreferencesKey(RelayKeys.PORT))
            p.remove(stringPreferencesKey(RelayKeys.CA_DER))
            p.remove(stringPreferencesKey(RelayKeys.CA_SHA256))
            p.remove(stringPreferencesKey(RelayKeys.TOKEN))
            p.remove(stringPreferencesKey(RelayKeys.ROOM))
            p.remove(stringPreferencesKey(RelayKeys.IDENTITY))
            p.remove(longPreferencesKey(RelayKeys.TOKEN_ISSUED_AT))
            p.remove(longPreferencesKey(RelayKeys.TOKEN_EXPIRES_AT))
            p.remove(booleanPreferencesKey(RelayKeys.CAN_PUBLISH))
            p.remove(booleanPreferencesKey(RelayKeys.CAN_SUBSCRIBE))
            // Stream ids are room-specific; an old subscription set is meaningless for a new invite.
            p.remove(stringSetPreferencesKey(RelayKeys.SUBSCRIBED_STREAMS))
            p.remove(intPreferencesKey(RelayKeys.SELECTED_STREAM))
        }
    }

    // ---- room UI choices (relay_config)

    suspend fun loadRoom(context: Context): RelayRoomSettings {
        val p = context.relayConfigDataStore.data.first()
        val mode = p[stringPreferencesKey(RelayKeys.LISTEN_MODE)]
            ?.let { runCatching { RelayListenMode.valueOf(it) }.getOrNull() }
            ?: RelayListenMode.SINGLE
        val source = p[stringPreferencesKey(RelayKeys.PUBLISH_SOURCE)]
            ?.let { runCatching { RelayPublishSource.valueOf(it) }.getOrNull() }
            ?: RelayPublishSource.OFF
        return RelayRoomSettings(
            listenMode = mode,
            selectedStreamId = p[intPreferencesKey(RelayKeys.SELECTED_STREAM)] ?: 0,
            subscribed = p[stringSetPreferencesKey(RelayKeys.SUBSCRIBED_STREAMS)]
                .orEmpty()
                .mapNotNull { it.toIntOrNull() }
                .filter { it in 1..0xFFFF }
                .toSet(),
            publishSource = source,
            injectEnabled = p[booleanPreferencesKey(RelayKeys.INJECT_ENABLED)] ?: false,
        )
    }

    suspend fun saveRoom(context: Context, room: RelayRoomSettings) {
        context.relayConfigDataStore.edit { p ->
            p[stringPreferencesKey(RelayKeys.LISTEN_MODE)] = room.listenMode.name
            p[intPreferencesKey(RelayKeys.SELECTED_STREAM)] = room.selectedStreamId
            p[stringSetPreferencesKey(RelayKeys.SUBSCRIBED_STREAMS)] = room.subscribed.map { it.toString() }.toSet()
            p[stringPreferencesKey(RelayKeys.PUBLISH_SOURCE)] = room.publishSource.name
            p[booleanPreferencesKey(RelayKeys.INJECT_ENABLED)] = room.injectEnabled
        }
    }
}
