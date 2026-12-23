/*
 *    Direct LAN (ADP/1, 0.3.0) screen: host card, join card, status, publish, injection gate.
 *
 *    Always available (no master switch): two AudioDrop devices on the same network (or the same
 *    device over loopback) pair with an address + port + 6-digit code shown by the host. The
 *    transport is plaintext TCP on the local network; the code is only a casual access gate.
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMerge
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.audio.MicCapture
import io.github.mkckr0.audio_share_app.audio.PlaybackCapture
import io.github.mkckr0.audio_share_app.inject.InjectRuntime
import io.github.mkckr0.audio_share_app.model.AudioMode
import io.github.mkckr0.audio_share_app.model.InjectionPrefs
import io.github.mkckr0.audio_share_app.model.RelayPublishSource
import io.github.mkckr0.audio_share_app.service.DirectClient
import io.github.mkckr0.audio_share_app.service.DirectController
import io.github.mkckr0.audio_share_app.service.DirectProtocol
import io.github.mkckr0.audio_share_app.ui.base.PreferenceCategory
import io.github.mkckr0.audio_share_app.ui.base.PreferenceScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
fun DirectScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    LifecycleStartEffect(Unit) {
        DirectController.rememberContext(context)
        DirectController.ensureLoaded(context)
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

    // Local IPv4 addresses can change while hosting (Wi-Fi <-> hotspot): refresh off the main thread.
    var addresses by remember { mutableStateOf(listOf<Pair<String, String>>()) }
    LaunchedEffect(Unit) {
        while (true) {
            val found = runCatching {
                withContext(Dispatchers.IO) { DirectProtocol.localIpv4Addresses() }
            }.getOrDefault(emptyList())
            if (found != addresses) addresses = found
            delay(2000)
        }
    }

    // --- MediaProjection consent flow for device-audio publishing (same flow as CloudScreen).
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
            DirectController.reportPermissionDenied(context)
            return@rememberLauncherForActivityResult
        }
        if (pending == "mic") {
            DirectController.setPublishSource(context, RelayPublishSource.MIC)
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
                val ready = runCatching { DirectController.prepareProjection(context) }
                    .onFailure { Log.w("DirectScreen", "prepareProjection failed: ${it.message}") }
                    .getOrDefault(false)
                val projection = runCatching {
                    projectionManager?.getMediaProjection(resultCode, data)
                }.onFailure {
                    Log.w("DirectScreen", "getMediaProjection failed (fgReady=$ready): ${it.javaClass.simpleName}: ${it.message}")
                }.getOrNull()
                if (projection != null) {
                    if (resume) {
                        DirectController.setPublishSource(context, RelayPublishSource.DEVICE, projection)
                    } else {
                        runCatching { projection.stop() }
                        // prepareProjection() ran for this unused grant: drop the projection type again.
                        DirectController.dropProjection(context)
                    }
                } else if (resume) {
                    DirectController.reportProjectionDenied(context)
                } else {
                    DirectController.dropProjection(context)
                }
            }
            return@rememberLauncherForActivityResult
        }
        if (resume) DirectController.reportProjectionDenied(context)
    }

    LaunchedEffect(requestProjectionAfterPermission) {
        if (!requestProjectionAfterPermission) return@LaunchedEffect
        requestProjectionAfterPermission = false
        if (PlaybackCapture.isSupported() && projectionManager != null) {
            waitingForProjection = true
            projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
        } else {
            DirectController.reportProjectionDenied(context)
        }
    }

    fun startMicPublish() {
        if (!MicCapture.hasPermission(context)) {
            pendingPublish = "mic"
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            DirectController.setPublishSource(context, RelayPublishSource.MIC)
        }
    }

    fun startDevicePublish() {
        if (!PlaybackCapture.isSupported()) {
            DirectController.setPublishSource(context, RelayPublishSource.DEVICE)
            return
        }
        if (!MicCapture.hasPermission(context)) {
            pendingPublish = "device"
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            requestProjectionAfterPermission = true
        }
    }

    val state = DirectController.state
    val hosting = DirectController.isHosting
    val joining = DirectController.isJoining
    val active = DirectController.isActive
    val ending = DirectController.sessionEnding
    // While a teardown is still finishing (after Disconnect / FAILED) fields and start buttons
    // stay locked; the service signals completion through DirectController.sessionEnding.
    val locked = active || ending
    val port = DirectController.port
    val peerPort = DirectController.peerPort
    val publishSource = DirectController.publishSource
    val stats = DirectController.stats

    PreferenceScreen(title = stringResource(R.string.label_direct)) {
        // ---------------- Host
        PreferenceCategory(stringResource(R.string.direct_host_title)) {
            OutlinedTextField(
                value = port,
                onValueChange = { DirectController.setPort(context, it) },
                enabled = !locked,
                label = { Text(stringResource(R.string.direct_port_label)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            if (hosting && DirectController.hostCode.isNotEmpty()) {
                Text(
                    text = DirectController.hostCode,
                    style = MaterialTheme.typography.displaySmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 6.sp,
                    color = MaterialTheme.colorScheme.primary,
                )
                Hint(stringResource(R.string.direct_host_code_hint))
            }
            if (hosting) {
                Hint(stringResource(R.string.direct_host_addresses_title))
                if (addresses.isEmpty()) {
                    Hint(stringResource(R.string.direct_host_no_address))
                } else {
                    addresses.forEach { (iface, addr) ->
                        KeyValue(iface, "$addr:$port")
                    }
                }
                Hint(stringResource(R.string.direct_host_join_hint))
            } else {
                Hint(stringResource(R.string.direct_host_idle_hint))
            }
            Button(
                onClick = {
                    if (hosting) {
                        DirectController.disconnect(context)
                    } else {
                        DirectController.startHost(context, DirectController.port)
                    }
                },
                enabled = hosting || (!joining && !ending && port.isNotBlank()),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(if (hosting) R.string.direct_host_stop else R.string.direct_host_start))
            }
        }

        // ---------------- Join
        PreferenceCategory(stringResource(R.string.direct_join_title)) {
            OutlinedTextField(
                value = DirectController.host,
                onValueChange = { DirectController.setHost(context, it) },
                enabled = !locked,
                label = { Text(stringResource(R.string.direct_host_address_label)) },
                placeholder = { Text(stringResource(R.string.direct_host_address_placeholder)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = peerPort,
                onValueChange = { DirectController.setPeerPort(context, it) },
                enabled = !locked,
                label = { Text(stringResource(R.string.direct_port_label)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = DirectController.code,
                onValueChange = { DirectController.setCode(context, it) },
                enabled = !locked,
                label = { Text(stringResource(R.string.direct_code_label)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    if (joining) {
                        DirectController.disconnect(context)
                    } else {
                        DirectController.connect(
                            context,
                            DirectController.host,
                            DirectController.peerPort,
                            DirectController.code,
                        )
                    }
                },
                enabled = joining || (
                    !hosting && !ending && DirectController.host.isNotBlank() && peerPort.isNotBlank() &&
                        DirectProtocol.isValidPairingCode(DirectController.code)
                    ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(if (joining) R.string.direct_disconnect else R.string.direct_connect))
            }
            Hint(stringResource(R.string.direct_join_hint))
        }

        // ---------------- Status
        PreferenceCategory(stringResource(R.string.direct_status_title)) {
            KeyValue(stringResource(R.string.direct_state), directStateText(state))
            if (ending) {
                Hint(stringResource(R.string.direct_ending_hint))
            }
            DirectController.lastError?.let {
                Hint(stringResource(R.string.direct_last_error) + ": " + it, MaterialTheme.colorScheme.error)
            }
            DirectController.listeningError?.let {
                Hint(it, MaterialTheme.colorScheme.error)
            }
            DirectController.peerDevice?.let {
                KeyValue(stringResource(R.string.direct_peer), it)
            }
            if (DirectController.sessionId != 0L) {
                KeyValue(
                    stringResource(R.string.direct_session_id),
                    String.format(Locale.US, "%016X", DirectController.sessionId),
                )
            }
            val rtt = if (stats.rttMs >= 0) stats.rttMs else DirectController.rttMs
            if (state == DirectClient.State.CONNECTED || state == DirectClient.State.LISTENING) {
                KeyValue(
                    stringResource(R.string.direct_rtt),
                    if (rtt >= 0) stringResource(R.string.direct_rtt_ms, rtt) else "—",
                )
            }
            if (state != DirectClient.State.IDLE) {
                KeyValue(
                    stringResource(R.string.direct_stats_rx),
                    stringResource(R.string.direct_stats_rx_value, stats.rxPackets, formatBytes(stats.rxBytes)),
                )
                KeyValue(
                    stringResource(R.string.direct_stats_tx),
                    stringResource(R.string.direct_stats_tx_value, stats.txMedia, formatBytes(stats.txBytes)),
                )
                KeyValue(
                    stringResource(R.string.direct_stats_queue),
                    stringResource(R.string.direct_rtt_ms, stats.queuedMs),
                )
            }
            if (state == DirectClient.State.CONNECTED) {
                HorizontalDivider()
                Text(
                    text = stringResource(R.string.direct_streams_title),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                val streams = DirectController.streams
                if (streams.isEmpty()) {
                    Hint(stringResource(R.string.direct_streams_empty))
                } else {
                    streams.forEach { s ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = buildString {
                                    append(s.label.ifBlank { s.identity.ifBlank { "Stream #${s.streamId}" } })
                                    append("  #").append(s.streamId)
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(
                                    R.string.direct_stream_meta,
                                    s.sourceKind.ifBlank { "?" },
                                    s.channels,
                                    s.frameMs,
                                    s.bitrateBps / 1000,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                HorizontalDivider()
                Text(
                    text = stringResource(R.string.direct_listen_title),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                KeyValue(
                    stringResource(R.string.direct_stats_audio),
                    if (stats.playing) stringResource(R.string.direct_stats_playing, stats.activeStreams)
                    else stringResource(R.string.direct_stats_idle),
                )
                KeyValue(
                    stringResource(R.string.direct_stats_buffer),
                    stringResource(R.string.direct_stats_buffer_value, stats.jitterTargetMs, stats.bufferedMs),
                )
                KeyValue(
                    stringResource(R.string.direct_stats_late),
                    stringResource(R.string.direct_stats_late_value, stats.late, stats.dropped),
                )
                KeyValue(
                    stringResource(R.string.direct_stats_plc),
                    stringResource(R.string.direct_stats_plc_value, stats.plc, stats.underruns),
                )
            }
        }

        // ---------------- Publish
        val canPublish = state == DirectClient.State.CONNECTED
        val publishKind = when (publishSource) {
            RelayPublishSource.MIC -> stringResource(R.string.direct_publish_mic)
            RelayPublishSource.DEVICE -> stringResource(R.string.direct_publish_device)
            RelayPublishSource.OFF -> ""
        }
        PreferenceCategory(stringResource(R.string.direct_publish_title)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip(
                    text = stringResource(R.string.direct_publish_off),
                    selected = publishSource == RelayPublishSource.OFF,
                    onClick = { DirectController.setPublishSource(context, RelayPublishSource.OFF) },
                )
                ChoiceChip(
                    text = stringResource(R.string.direct_publish_mic),
                    selected = publishSource == RelayPublishSource.MIC,
                    enabled = canPublish,
                    onClick = { startMicPublish() },
                )
                ChoiceChip(
                    text = stringResource(R.string.direct_publish_device),
                    selected = publishSource == RelayPublishSource.DEVICE,
                    enabled = canPublish && PlaybackCapture.isSupported(),
                    onClick = { startDevicePublish() },
                )
            }
            Hint(stringResource(R.string.direct_publish_hint))
            if (!canPublish) {
                Hint(stringResource(R.string.direct_publish_connect_first))
            }
            val publishedId = DirectController.publishedStreamId
            if (publishedId != 0 && publishSource != RelayPublishSource.OFF) {
                Hint(
                    text = stringResource(R.string.direct_publish_state_live, publishedId, publishKind),
                    color = MaterialTheme.colorScheme.tertiary,
                )
            } else {
                Hint(stringResource(R.string.direct_publish_state_off))
            }
            DirectController.publishError?.let {
                Hint(it, MaterialTheme.colorScheme.error)
            }
        }

        // ---------------- Injection gate
        val modeAllowsInject = injectionMode == AudioMode.INJECT || injectionMode == AudioMode.BOTH
        val injectSummary = when {
            !injectionAttached -> stringResource(R.string.direct_inject_hint_not_attached)
            !modeAllowsInject -> stringResource(R.string.direct_inject_hint_mode)
            else -> stringResource(R.string.direct_inject_hint_attached)
        }
        PreferenceCategory(stringResource(R.string.direct_inject_title)) {
            SettingSwitch(
                icon = Icons.AutoMirrored.Filled.CallMerge,
                title = stringResource(R.string.direct_inject_switch),
                summary = injectSummary,
                checked = DirectController.injectEnabled,
                enabled = injectionAttached && modeAllowsInject,
                onCheckedChange = { DirectController.setInjectEnabled(context, it) },
            )
        }

        // ---------------- Plaintext notice
        CardBox {
            Hint(stringResource(R.string.direct_plaintext_hint))
        }
    }
}

@Composable
private fun directStateText(state: DirectClient.State): String = stringResource(
    when (state) {
        DirectClient.State.IDLE -> R.string.direct_state_idle
        DirectClient.State.LISTENING -> R.string.direct_state_listening
        DirectClient.State.CONNECTING -> R.string.direct_state_connecting
        DirectClient.State.AUTHENTICATING -> R.string.direct_state_auth
        DirectClient.State.CONNECTED -> R.string.direct_state_connected
        DirectClient.State.FAILED -> R.string.direct_state_failed
    }
)

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
    return String.format(Locale.US, "%.1f MB", kb / 1024.0)
}
