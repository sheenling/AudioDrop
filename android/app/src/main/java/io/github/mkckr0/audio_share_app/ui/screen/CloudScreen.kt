/*
 *    Phone screen — Cloud / Room (AudioDrop Relay 0.3.0).
 *
 *    Everything here is hidden / inert unless the persisted `cloud_relay_enabled` master switch is
 *    ON. With the switch off the screen only shows the switch and an explanation, exactly like
 *    0.2.1 with no cloud feature.
 */

package io.github.mkckr0.audio_share_app.ui.screen

import android.Manifest
import android.app.Activity
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.CallMerge
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.audio.MicCapture
import io.github.mkckr0.audio_share_app.audio.PlaybackCapture
import io.github.mkckr0.audio_share_app.inject.InjectRuntime
import io.github.mkckr0.audio_share_app.model.AudioMode
import io.github.mkckr0.audio_share_app.model.InjectionPrefs
import io.github.mkckr0.audio_share_app.model.RelayPublishSource
import io.github.mkckr0.audio_share_app.service.RelayClient
import io.github.mkckr0.audio_share_app.service.RelayController
import io.github.mkckr0.audio_share_app.service.RelayFingerprint
import io.github.mkckr0.audio_share_app.service.RelayInvite
import io.github.mkckr0.audio_share_app.service.RelayListenMode
import io.github.mkckr0.audio_share_app.ui.base.PreferenceCategory
import io.github.mkckr0.audio_share_app.ui.base.PreferenceScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun CloudScreen(onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    LifecycleStartEffect(Unit) {
        RelayController.rememberContext(context)
        RelayController.ensureLoaded(context)
        onStopOrDispose { }
    }

    // Injection attachment / receive mode are plain statics: poll while the page is visible.
    var injectionAttached by remember { mutableStateOf(InjectRuntime.isAttached) }
    var injectionMode by remember { mutableStateOf(InjectionPrefs(context).mode) }
    LaunchedEffect(Unit) {
        while (true) {
            val attached = InjectRuntime.isAttached
            if (attached != injectionAttached) injectionAttached = attached
            val mode = InjectionPrefs(context).mode
            if (mode != injectionMode) injectionMode = mode
            delay(1000)
        }
    }

    // --- MediaProjection consent flow for device-audio publishing (mirrors HomeScreen's uplink flow).
    val projectionManager = remember {
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
    }
    var waitingForProjection by rememberSaveable { mutableStateOf(false) }
    var pendingPublish by rememberSaveable { mutableStateOf<String?>(null) }
    var requestProjectionAfterPermission by rememberSaveable { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingPublish
        pendingPublish = null
        if (pending == null) return@rememberLauncherForActivityResult
        if (!granted) {
            RelayController.reportPermissionDenied(context)
            return@rememberLauncherForActivityResult
        }
        if (pending == "mic") {
            RelayController.setPublishSource(context, RelayPublishSource.MIC)
        } else if (pending == "device") {
            requestProjectionAfterPermission = true
        }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val resume = waitingForProjection
        waitingForProjection = false
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val data = result.data!!
            val resultCode = result.resultCode
            scope.launch {
                // getMediaProjection() requires the mediaProjection-type foreground service to be
                // running already; startForegroundService() only posts, so wait until ready first.
                val ready = runCatching { RelayController.prepareProjection(context) }
                    .onFailure { Log.w("CloudScreen", "prepareProjection failed: ${it.message}") }
                    .getOrDefault(false)
                val projection = runCatching {
                    projectionManager?.getMediaProjection(resultCode, data)
                }.onFailure {
                    Log.w("CloudScreen", "getMediaProjection failed (fgReady=$ready): ${it.className()}: ${it.message}")
                }.getOrNull()
                if (projection != null) {
                    if (resume) {
                        RelayController.setPublishSource(context, RelayPublishSource.DEVICE, projection)
                    } else {
                        runCatching { projection.stop() }
                        // prepareProjection() ran for this unused grant: drop the projection type again.
                        RelayController.dropProjection(context)
                    }
                } else if (resume) {
                    RelayController.reportProjectionDenied(context)
                } else {
                    RelayController.dropProjection(context)
                }
            }
            return@rememberLauncherForActivityResult
        }
        if (resume) RelayController.reportProjectionDenied(context)
    }

    LaunchedEffect(requestProjectionAfterPermission) {
        if (!requestProjectionAfterPermission) return@LaunchedEffect
        requestProjectionAfterPermission = false
        if (PlaybackCapture.isSupported() && projectionManager != null) {
            waitingForProjection = true
            projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
        } else {
            RelayController.reportProjectionDenied(context)
        }
    }

    fun startMicPublish() {
        if (!MicCapture.hasPermission(context)) {
            pendingPublish = "mic"
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            RelayController.setPublishSource(context, RelayPublishSource.MIC)
        }
    }

    fun startDevicePublish() {
        if (!PlaybackCapture.isSupported()) {
            RelayController.setPublishSource(context, RelayPublishSource.DEVICE)
            return
        }
        if (!MicCapture.hasPermission(context)) {
            pendingPublish = "device"
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            requestProjectionAfterPermission = true
        }
    }

    val enabled = RelayController.masterEnabled
    val state = RelayController.state
    val invite = RelayController.invite
    val active = RelayController.isActive
    val ending = RelayController.sessionEnding
    // While a teardown is still finishing (after Disconnect / FAILED) fields and Connect stay
    // locked; the service signals completion through RelayController.sessionEnding.
    val locked = active || ending
    val streams = RelayController.streams
    val subscribed = RelayController.subscribed
    val listenMode = RelayController.listenMode
    val selectedStreamId = RelayController.selectedStreamId
    val publishSource = RelayController.publishSource
    val stats = RelayController.stats

    PreferenceScreen(title = null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cloud_back))
            }
            Text(
                text = stringResource(R.string.label_cloud_room),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }

        // Master switch: always visible so the feature can be turned on; everything below is hidden
        // while it is off.
        CardBox {
            SettingSwitch(
                icon = Icons.Default.Cloud,
                title = stringResource(R.string.cloud_master_title),
                summary = stringResource(
                    if (enabled) R.string.cloud_master_hint_on else R.string.cloud_master_hint_off
                ),
                checked = enabled,
                onCheckedChange = { RelayController.setMasterEnabled(context, it) },
            )
        }
        if (!enabled) {
            CardBox { Hint(stringResource(R.string.cloud_off_hint)) }
            return@PreferenceScreen
        }

        // ---------------- Invite
        var code by rememberSaveable { mutableStateOf("") }
        LaunchedEffect(invite) {
            if (invite != null) code = ""
        }
        PreferenceCategory(stringResource(R.string.cloud_invite_title)) {
            Hint(stringResource(R.string.cloud_invite_hint))
            OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                enabled = !locked,
                label = { Text(stringResource(R.string.cloud_invite_label)) },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 5,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { RelayController.importInvite(context, code) },
                    enabled = !locked && code.isNotBlank(),
                ) { Text(stringResource(R.string.cloud_import)) }
                if (invite != null) {
                    OutlinedButton(
                        onClick = { RelayController.forgetInvite(context) },
                        enabled = !locked,
                    ) { Text(stringResource(R.string.cloud_forget)) }
                }
            }
            RelayController.inviteError?.let { Hint(it, MaterialTheme.colorScheme.error) }
            if (invite != null) {
                InviteDetails(context, invite)
            } else {
                Hint(stringResource(R.string.cloud_no_invite))
            }
        }

        // ---------------- Connection
        PreferenceCategory(stringResource(R.string.cloud_connection_title)) {
            Button(
                onClick = { if (active) RelayController.disconnect(context) else RelayController.connect(context) },
                enabled = active || (invite != null && !ending),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(if (active) R.string.cloud_disconnect else R.string.cloud_connect))
            }
            KeyValue(stringResource(R.string.cloud_state), stateText(context, state))
            RelayController.lastError?.let {
                Hint(stringResource(R.string.cloud_last_error) + ": " + it, MaterialTheme.colorScheme.error)
            }
            RelayController.listeningError?.let {
                Hint(it, MaterialTheme.colorScheme.error)
            }
            if (state == RelayClient.State.CONNECTED || state == RelayClient.State.RECONNECTING) {
                KeyValue(
                    stringResource(R.string.cloud_rtt),
                    if (stats.rttMs >= 0) stringResource(R.string.cloud_rtt_ms, stats.rttMs) else "—",
                )
                KeyValue(stringResource(R.string.cloud_peers), RelayController.peerCount.toString())
                KeyValue(
                    stringResource(R.string.cloud_grants),
                    stringResource(
                        R.string.cloud_grants_value,
                        stringResource(if (RelayController.grantsPub) R.string.cloud_role_yes else R.string.cloud_role_no),
                        stringResource(if (RelayController.grantsSub) R.string.cloud_role_yes else R.string.cloud_role_no),
                    ),
                )
            }
            if (state != RelayClient.State.IDLE) {
                RelayController.serverCertSha256?.let {
                    KeyValue(stringResource(R.string.cloud_server_cert), RelayFingerprint.groups(it, 8))
                }
            }
            if (invite == null) Hint(stringResource(R.string.cloud_no_invite))
        }

        // ---------------- Listen: mode selector + room stream list
        PreferenceCategory(stringResource(R.string.cloud_listen_card)) {
            Hint(stringResource(R.string.cloud_mode_hint))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip(
                    text = stringResource(R.string.cloud_mode_single),
                    selected = listenMode == RelayListenMode.SINGLE,
                    onClick = { RelayController.setListenMode(context, RelayListenMode.SINGLE) },
                )
                ChoiceChip(
                    text = stringResource(R.string.cloud_mode_mix),
                    selected = listenMode == RelayListenMode.MIX_ALL,
                    onClick = { RelayController.setListenMode(context, RelayListenMode.MIX_ALL) },
                )
                ChoiceChip(
                    text = stringResource(R.string.cloud_mode_server),
                    selected = listenMode == RelayListenMode.SERVER_ONLY,
                    onClick = { RelayController.setListenMode(context, RelayListenMode.SERVER_ONLY) },
                )
            }
            if (streams.isEmpty()) {
                Hint(stringResource(R.string.cloud_streams_empty))
            } else {
                HorizontalDivider()
                streams.forEachIndexed { index, s ->
                    val isOwn = s.streamId == RelayController.publishedStreamId
                    val title = buildString {
                        append(s.label.ifBlank { s.identity.ifBlank { "Stream #${s.streamId}" } })
                        append("  #").append(s.streamId)
                        if (isOwn) append(" (").append(context.getString(R.string.cloud_stream_you)).append(")")
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(
                                        R.string.cloud_stream_meta,
                                        s.identity.ifBlank { "?" },
                                        s.sourceKind.ifBlank { "?" },
                                        s.channels,
                                        s.frameMs,
                                        s.bitrateBps / 1000,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = s.streamId in subscribed,
                                onCheckedChange = { RelayController.setSubscribed(context, s.streamId, it) },
                            )
                        }
                        if (listenMode == RelayListenMode.SINGLE) {
                            ChoiceChip(
                                text = stringResource(
                                    if (selectedStreamId == s.streamId) R.string.cloud_stream_selected
                                    else R.string.cloud_stream_select
                                ),
                                selected = selectedStreamId == s.streamId,
                                onClick = { RelayController.setSelectedStream(context, s.streamId) },
                            )
                        }
                    }
                    if (index != streams.lastIndex) HorizontalDivider()
                }
            }
        }

        // ---------------- Injection gate
        val modeAllowsInject = injectionMode == AudioMode.INJECT || injectionMode == AudioMode.BOTH
        val injectSummary = when {
            !injectionAttached -> stringResource(R.string.cloud_inject_hint_not_attached)
            !modeAllowsInject -> stringResource(R.string.cloud_inject_hint_mode)
            else -> stringResource(R.string.cloud_inject_hint_attached)
        }
        PreferenceCategory(stringResource(R.string.cloud_inject_title)) {
            SettingSwitch(
                icon = Icons.AutoMirrored.Filled.CallMerge,
                title = stringResource(R.string.cloud_inject_switch),
                summary = injectSummary,
                checked = RelayController.injectEnabled,
                enabled = injectionAttached && modeAllowsInject,
                onCheckedChange = { RelayController.setInjectEnabled(context, it) },
            )
        }

        // ---------------- Publish
        val canPublish = state == RelayClient.State.CONNECTED && RelayController.grantsPub
        val publishKind = when (publishSource) {
            RelayPublishSource.MIC -> stringResource(R.string.cloud_publish_mic)
            RelayPublishSource.DEVICE -> stringResource(R.string.cloud_publish_device)
            RelayPublishSource.OFF -> ""
        }
        PreferenceCategory(stringResource(R.string.cloud_publish_title)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip(
                    text = stringResource(R.string.cloud_publish_off),
                    selected = publishSource == RelayPublishSource.OFF,
                    onClick = { RelayController.setPublishSource(context, RelayPublishSource.OFF) },
                )
                ChoiceChip(
                    text = stringResource(R.string.cloud_publish_mic),
                    selected = publishSource == RelayPublishSource.MIC,
                    enabled = canPublish,
                    onClick = { startMicPublish() },
                )
                ChoiceChip(
                    text = stringResource(R.string.cloud_publish_device),
                    selected = publishSource == RelayPublishSource.DEVICE,
                    enabled = canPublish && PlaybackCapture.isSupported(),
                    onClick = { startDevicePublish() },
                )
            }
            Hint(stringResource(R.string.cloud_publish_hint))
            when {
                state != RelayClient.State.CONNECTED -> Hint(stringResource(R.string.cloud_publish_connect_first))
                !RelayController.grantsPub -> Hint(stringResource(R.string.cloud_publish_no_grant))
            }
            val publishedId = RelayController.publishedStreamId
            if (publishedId != 0 && publishSource != RelayPublishSource.OFF) {
                Hint(
                    text = stringResource(R.string.cloud_publish_state_live, publishedId, publishKind),
                    color = MaterialTheme.colorScheme.tertiary,
                )
            } else {
                Hint(stringResource(R.string.cloud_publish_state_off))
            }
            RelayController.publishError?.let {
                Hint(it, MaterialTheme.colorScheme.error)
            }
        }

        // ---------------- Stats
        if (state != RelayClient.State.IDLE) {
            PreferenceCategory(stringResource(R.string.cloud_stats_title)) {
                KeyValue(
                    stringResource(R.string.cloud_stats_audio),
                    if (stats.playing) stringResource(R.string.cloud_stats_playing, stats.activeStreams)
                    else stringResource(R.string.cloud_stats_idle),
                )
                KeyValue(
                    stringResource(R.string.cloud_rtt),
                    if (stats.rttMs >= 0) stringResource(R.string.cloud_rtt_ms, stats.rttMs) else "—",
                )
                KeyValue(
                    stringResource(R.string.cloud_stats_buffer),
                    stringResource(R.string.cloud_stats_buffer_value, stats.jitterTargetMs, stats.bufferedMs),
                )
                KeyValue(
                    stringResource(R.string.cloud_stats_late),
                    stringResource(R.string.cloud_stats_late_value, stats.late, stats.dropped),
                )
                KeyValue(
                    stringResource(R.string.cloud_stats_plc),
                    stringResource(R.string.cloud_stats_plc_value, stats.plc, stats.underruns),
                )
                KeyValue(
                    stringResource(R.string.cloud_stats_rx),
                    stringResource(R.string.cloud_stats_rx_value, stats.rxPackets, formatBytes(stats.rxBytes)),
                )
                KeyValue(
                    stringResource(R.string.cloud_stats_tx),
                    stringResource(R.string.cloud_stats_tx_value, stats.txMedia, formatBytes(stats.txBytes)),
                )
                if (RelayController.publishedStreamId != 0) {
                    KeyValue(
                        stringResource(R.string.cloud_stats_publish),
                        stringResource(
                            R.string.cloud_stats_publish_value,
                            stats.txPublishedFrames,
                            formatBytes(stats.txPublishedBytes),
                        ),
                    )
                }
                KeyValue(
                    stringResource(R.string.cloud_stats_queue),
                    stringResource(R.string.cloud_rtt_ms, stats.queuedMs),
                )
            }
        }
    }
}

private fun Throwable.className(): String = javaClass.simpleName

@Composable
private fun InviteDetails(context: Context, invite: RelayInvite) {
    HorizontalDivider()
    KeyValue(stringResource(R.string.cloud_host), "${invite.host}:${invite.port}")
    KeyValue(stringResource(R.string.cloud_room), invite.room)
    KeyValue(stringResource(R.string.cloud_identity), invite.identity)
    KeyValue(stringResource(R.string.cloud_expires), formatExpiry(context, invite.tokenPayload.expiresAt))
    KeyValue(
        stringResource(R.string.cloud_token_roles),
        stringResource(R.string.cloud_grants_value,
            stringResource(if (invite.tokenPayload.canPublish) R.string.cloud_role_yes else R.string.cloud_role_no),
            stringResource(if (invite.tokenPayload.canSubscribe) R.string.cloud_role_yes else R.string.cloud_role_no),
        ),
    )
    KeyValue(stringResource(R.string.cloud_ca_fingerprint), invite.caFingerprintShort())
    Hint(stringResource(R.string.cloud_ca_fingerprint_note))
}

private fun formatExpiry(context: Context, expiresAt: Long?): String {
    if (expiresAt == null || expiresAt <= 0L) return "—"
    val text = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(expiresAt * 1000L))
    val expired = expiresAt <= System.currentTimeMillis() / 1000L
    return if (expired) text + context.getString(R.string.cloud_expired_suffix) else text
}

@Composable
private fun stateText(context: Context, state: RelayClient.State): String = stringResource(
    when (state) {
        RelayClient.State.IDLE -> R.string.cloud_state_idle
        RelayClient.State.CONNECTING -> R.string.cloud_state_connecting
        RelayClient.State.AUTHENTICATING -> R.string.cloud_state_auth
        RelayClient.State.CONNECTED -> R.string.cloud_state_connected
        RelayClient.State.RECONNECTING -> R.string.cloud_state_reconnecting
        RelayClient.State.FAILED -> R.string.cloud_state_failed
    }
)

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
    return String.format(Locale.US, "%.1f MB", kb / 1024.0)
}
