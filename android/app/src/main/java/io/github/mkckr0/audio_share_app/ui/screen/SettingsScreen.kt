/*
 *    Phone screen 4 — settings that change behaviour.
 *
 *    The previous version was mostly decoration (wallpaper colour, update checks that had no update
 *    channel). This one only keeps switches that do something, plus the two recoveries people
 *    actually need after a failed injection: open wireless debugging, and forget the saved ADB key.
 */

package io.github.mkckr0.audio_share_app.ui.screen

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatterySaver
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.BubbleChart
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DeveloperMode
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.mkckr0.audio_share_app.BuildConfig
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.audio.CaptureSupport
import io.github.mkckr0.audio_share_app.audio.DeviceAudio
import io.github.mkckr0.audio_share_app.audio.DeviceAudioInfo
import io.github.mkckr0.audio_share_app.audio.MicCapture
import io.github.mkckr0.audio_share_app.inject.InjectRuntime
import io.github.mkckr0.audio_share_app.inject.WirelessAdb
import io.github.mkckr0.audio_share_app.model.AppSettingsKeys
import io.github.mkckr0.audio_share_app.model.InjectionPrefs
import io.github.mkckr0.audio_share_app.model.RelayKeys
import io.github.mkckr0.audio_share_app.model.getBoolean
import io.github.mkckr0.audio_share_app.service.FloatingService
import io.github.mkckr0.audio_share_app.service.RelayController
import io.github.mkckr0.audio_share_app.ui.base.Preference
import io.github.mkckr0.audio_share_app.ui.base.PreferenceCategory
import io.github.mkckr0.audio_share_app.ui.base.PreferenceScreen
import io.github.mkckr0.audio_share_app.ui.base.SwitchPreference
import io.github.mkckr0.audio_share_app.ui.base.rememberIntent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ACTION_DEVELOPMENT_SETTINGS = "com.android.settings.APPLICATION_DEVELOPMENT_SETTINGS"

@SuppressLint("BatteryLife")
@Composable
fun SettingsScreen(onOpenCloud: () -> Unit = {}) {

    val context = LocalContext.current
    LaunchedEffect(Unit) { RelayController.ensureLoaded(context) }

    PreferenceScreen(title = context.getString(R.string.label_settings)) {

        // --- Streaming behaviour: reconnect and Wi-Fi power are read while a session runs (auto-
        // reconnect on the next drop, Wi-Fi lock immediately via AudioPlayer's settings collector).
        // Low-latency mode rebuilds the AudioTrack when a format is announced, so it applies on the
        // next connect; its hint says so.
        PreferenceCategory(context.getString(R.string.label_streaming)) {
            SwitchPreference(
                icon = Icons.Default.Refresh,
                key = AppSettingsKeys.AUTO_RECONNECT,
                title = context.getString(R.string.label_auto_reconnect),
                defaultValue = context.getBoolean(R.bool.default_auto_reconnect),
                summaryOn = context.getString(R.string.label_auto_reconnect_hint),
                summaryOff = context.getString(R.string.label_auto_reconnect_hint_off),
            )
            SwitchPreference(
                icon = Icons.Default.Wifi,
                key = AppSettingsKeys.WIFI_HIGH_PERF,
                title = context.getString(R.string.label_wifi_high_perf),
                defaultValue = context.getBoolean(R.bool.default_wifi_high_perf),
                summaryOn = context.getString(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        R.string.label_wifi_high_perf_hint_14
                    } else {
                        R.string.label_wifi_high_perf_hint
                    }
                ),
                summaryOff = context.getString(R.string.label_wifi_high_perf_hint_off),
            )
            // Low latency: default on, the single highest-payoff switch — the normal path goes through
            // the system mixer, Google's own numbers 205 ms vs 20 ms. Falls back automatically when the
            // device refuses; sound never disappears.
            SwitchPreference(
                icon = Icons.Default.Speed,
                key = AppSettingsKeys.LOW_LATENCY,
                title = context.getString(R.string.label_low_latency),
                defaultValue = context.getBoolean(R.bool.default_low_latency),
                summaryOn = context.getString(R.string.label_low_latency_hint),
                summaryOff = context.getString(R.string.label_low_latency_hint_off),
            )
            // Inject resampling: converts on the phone when the PC is not 48 kHz, without which injection cannot work.
            // Default on; off is just an A/B control for suspecting the resampler itself.
            SwitchPreference(
                icon = Icons.Default.GraphicEq,
                key = AppSettingsKeys.INJECT_RESAMPLE,
                title = context.getString(R.string.label_inject_resample),
                defaultValue = context.getBoolean(R.bool.default_inject_resample),
                summaryOn = context.getString(R.string.label_inject_resample_hint),
                summaryOff = context.getString(R.string.label_inject_resample_hint_off),
            )
        }

        // --- Cloud relay (0.3.0): an optional, fully separate cloud path. The master switch is
        // persisted in app_settings (`cloud_relay_enabled`, default false). While it is off the
        // Cloud / Room entry is hidden and nothing cloud-related is ever started or registered.
        PreferenceCategory(context.getString(R.string.label_cloud)) {
            SwitchPreference(
                icon = Icons.Default.Cloud,
                key = RelayKeys.CLOUD_RELAY_ENABLED,
                title = context.getString(R.string.cloud_master_title),
                defaultValue = false,
                summaryOn = context.getString(R.string.cloud_master_hint_on),
                summaryOff = context.getString(R.string.cloud_master_hint_off),
                onChange = { on -> RelayController.setMasterEnabled(context, on) },
            )
            if (RelayController.masterEnabled) {
                Preference(
                    icon = Icons.Default.CloudQueue,
                    title = context.getString(R.string.cloud_open_title),
                    summary = context.getString(R.string.cloud_open_summary),
                    onClick = onOpenCloud,
                )
            }
        }

        // --- Device audio capabilities: what *this phone* can do, not what the PC sends. The Audio
        // page answers "what is arriving"; people kept reading that as a hardware fact, so the two are
        // separated. Read on a worker thread: AudioManager.getProperty and the device list can block
        // on some ROMs.
        //
        // No icons on these rows: they are read-only values, and six identical glyphs said nothing
        // while making the list look like a wall of noise. Only the one actionable row (re-read)
        // keeps an icon.
        var deviceInfo by remember { mutableStateOf<DeviceAudioInfo?>(null) }
        val deviceScope = rememberCoroutineScope()
        val refreshDevice = {
            deviceScope.launch {
                deviceInfo = withContext(Dispatchers.IO) { DeviceAudio.read(context) }
            }
        }

        // Six read-only parameters that filled a screen nobody reads; folded into a dialog, read only
        // when opened. It used to read unconditionally on ON_RESUME — an audio-device walk on every
        // visit whose result only the dialog showed; with the dialog closed that was wasted IO.
        var deviceOpen by remember { mutableStateOf(false) }
        PreferenceCategory(context.getString(R.string.section_device_audio)) {
            Preference(
                icon = Icons.Default.Memory,
                title = context.getString(R.string.device_open_title),
                summary = context.getString(R.string.section_device_audio_hint),
                onClick = {
                    deviceOpen = true
                    refreshDevice()
                },
            )
        }
        if (deviceOpen) {
            AlertDialog(
                onDismissRequest = { deviceOpen = false },
                title = { Text(context.getString(R.string.device_open_title)) },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.6f).dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val info = deviceInfo
                        if (info == null) {
                            Text(
                                text = context.getString(R.string.device_unknown),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            DeviceRow(
                                context.getString(R.string.device_native_rate),
                                info.nativeSampleRate?.let { "$it Hz" },
                            )
                            DeviceRow(
                                context.getString(R.string.device_frames_per_buffer),
                                info.framesPerBuffer?.toString(),
                            )
                            DeviceRow(
                                context.getString(R.string.device_burst),
                                info.burstMs?.let { "%1.1f ms".format(it) },
                            )
                            DeviceRow(
                                context.getString(R.string.device_channels),
                                info.outputChannels?.let { ch ->
                                    if (ch == 1) context.getString(R.string.track_mono) else context.getString(R.string.channel_count, ch)
                                },
                            )
                            DeviceRow(
                                context.getString(R.string.device_output),
                                info.outputDevice,
                            )
                            DeviceRow(
                                context.getString(R.string.device_low_latency),
                                when (info.lowLatencySupported) {
                                    true -> context.getString(R.string.device_yes)
                                    false -> context.getString(R.string.device_no)
                                    null -> null
                                },
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { refreshDevice() }) {
                        Text(context.getString(R.string.label_refresh))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { deviceOpen = false }) {
                        Text(context.getString(R.string.label_close))
                    }
                },
            )
        }

        // --- Injection recovery: the two things that go wrong most often.
        PreferenceCategory(context.getString(R.string.label_injection)) {
            Preference(
                icon = Icons.Default.DeveloperMode,
                title = context.getString(R.string.label_open_wireless_debugging),
                summary = context.getString(R.string.label_open_wireless_debugging_hint),
                onClick = { openWirelessDebugging(context) },
            )
            Preference(
                icon = Icons.Default.DeleteForever,
                title = context.getString(R.string.label_reset_pairing),
                summary = context.getString(R.string.label_reset_pairing_hint),
                onClick = {
                    WirelessAdb.forgetIdentity(context)
                    WirelessAdb.resetError()
                    // WAITING counts too: the track is already attached in that state (the writer
                    // flipped READY to WAITING because the queue was empty), so injection is live.
                    InjectRuntime.stopRequested = InjectRuntime.state == InjectRuntime.State.READY ||
                        InjectRuntime.state == InjectRuntime.State.WAITING
                    Toast.makeText(context, R.string.label_reset_pairing_done, Toast.LENGTH_SHORT).show()
                },
            )
        }

        val getBatteryOptimizationState = {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (powerManager.isIgnoringBatteryOptimizations(BuildConfig.APPLICATION_ID)) {
                context.getString(R.string.label_ignored)
            } else {
                context.getString(R.string.label_not_ignored)
            }
        }
        var batteryOptimizationState by remember { mutableStateOf(getBatteryOptimizationState()) }

        val isOverlayAllowed = { Settings.canDrawOverlays(context) }
        var overlayState by remember { mutableStateOf(isOverlayAllowed()) }
        var ballOn by remember { mutableStateOf(FloatingService.canShow(context)) }

        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            batteryOptimizationState = getBatteryOptimizationState()
            overlayState = isOverlayAllowed()
            ballOn = FloatingService.canShow(context)
        }

        // The floating panel hides the ball itself ("Hide floating ball"), which flips the pref with
        // no lifecycle event here — the row kept claiming "Showing" until the user left and came
        // back. Poll the cheap pref check while this screen is composed so the summary stays true.
        LaunchedEffect(Unit) {
            while (true) {
                delay(1000)
                overlayState = isOverlayAllowed()
                ballOn = FloatingService.canShow(context)
            }
        }

        PreferenceCategory(context.getString(R.string.label_background)) {
            Preference(
                icon = Icons.Default.BatterySaver,
                title = context.getString(R.string.label_request_battery_optimization),
                summary = batteryOptimizationState,
                intent = rememberIntent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    "package:${BuildConfig.APPLICATION_ID}"
                )
            )
            Preference(
                icon = Icons.Default.BatteryStd,
                title = context.getString(R.string.label_battery_optimization_settings),
                intent = rememberIntent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            )
            // Floating ball: one switch. First enable sends the user to the system grant; a second tap makes it appear.
            // The grant (SYSTEM_ALERT_WINDOW) and "show it" are two things, but two rows would only make users guess.
            Preference(
                icon = Icons.Default.BubbleChart,
                title = context.getString(R.string.label_float),
                summary = when {
                    ballOn -> context.getString(R.string.label_float_on)
                    !overlayState -> context.getString(R.string.label_float_need_permission)
                    else -> context.getString(R.string.label_float_off)
                },
                onClick = {
                    when {
                        ballOn -> {
                            FloatingService.hide(context)
                            ballOn = false
                        }

                        !overlayState -> {
                            // Ask for the grant first instead of failing silently.
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        android.net.Uri.parse("package:${BuildConfig.APPLICATION_ID}")
                                    )
                                )
                            }
                            Toast.makeText(context, R.string.label_float_need_permission, Toast.LENGTH_SHORT).show()
                        }

                        else -> {
                            FloatingService.show(context)
                            ballOn = true
                        }
                    }
                },
            )
        }

        // --- Microphone: which device, how many channels.
        //
        // The system picks in WIRED_HEADSET → USB_HEADSET → BUILTIN_MIC order, so a mic headset steals
        // the microphone and the builtin one becomes unchoosable. setPreferredDevice constrains only
        // our own AudioRecord — apps like WeChat cannot be influenced (platform limit), so the copy
        // must say so plainly.
        val injectionPrefs = remember { InjectionPrefs(context) }
        var micInput by remember { mutableStateOf(injectionPrefs.micInput) }
        var micChannels by remember { mutableStateOf(injectionPrefs.micChannels) }
        var micDevices by remember { mutableStateOf<List<String>>(emptyList()) }
        var micOpen by remember { mutableStateOf(false) }
        val micScope = rememberCoroutineScope()
        val refreshMicDevices = {
            micScope.launch {
                micDevices = withContext(Dispatchers.IO) {
                    MicCapture.inputDevices(context).mapNotNull { MicCapture.describe(context, it) }
                }
            }
        }
        // Refresh on headset plug/unplug: users typically come here right after plugging one in.
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            micInput = injectionPrefs.micInput
            micChannels = injectionPrefs.micChannels
            refreshMicDevices()
        }
        PreferenceCategory(context.getString(R.string.section_microphone)) {
            Preference(
                icon = Icons.Default.Mic,
                title = context.getString(R.string.mic_input_title),
                summary = when (micInput) {
                    "BUILTIN" -> context.getString(R.string.mic_input_builtin)
                    "HEADSET" -> context.getString(R.string.mic_input_headset)
                    else -> context.getString(R.string.mic_input_auto)
                },
                onClick = {
                    micOpen = true
                    refreshMicDevices()
                },
            )
        }
        if (micOpen) {
            AlertDialog(
                onDismissRequest = { micOpen = false },
                title = { Text(context.getString(R.string.mic_input_title)) },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.6f).dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = context.getString(R.string.mic_input_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val options = listOf(
                            "AUTO" to context.getString(R.string.mic_input_auto),
                            "BUILTIN" to context.getString(R.string.mic_input_builtin),
                            "HEADSET" to context.getString(R.string.mic_input_headset),
                        )
                        // Vertical layout: the English labels ("Follow the system / Phone microphone /
                        // Headset microphone") overflow the dialog width in a row; rows only fit short labels.
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            options.forEach { (value, label) ->
                                ChoiceChip(
                                    text = label,
                                    selected = micInput == value,
                                    onClick = {
                                        micInput = value
                                        injectionPrefs.micInput = value
                                    },
                                )
                            }
                        }
                        HorizontalDivider()
                        Text(
                            text = context.getString(R.string.mic_channels_title),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val channelOptions = listOf(
                            "AUTO" to context.getString(R.string.mic_channels_auto),
                            "MONO" to context.getString(R.string.track_mono),
                            "STEREO" to context.getString(R.string.track_stereo),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            channelOptions.forEach { (value, label) ->
                                ChoiceChip(
                                    text = label,
                                    selected = micChannels == value,
                                    onClick = {
                                        micChannels = value
                                        injectionPrefs.micChannels = value
                                    },
                                )
                            }
                        }
                        Hint(
                            text = context.getString(R.string.mic_channels_hint),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        HorizontalDivider()
                        Text(
                            text = context.getString(R.string.mic_input_present),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (micDevices.isEmpty()) {
                            Text(
                                text = context.getString(R.string.mic_input_none),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else {
                            micDevices.forEach { name ->
                                Text(
                                    text = "· $name",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        Hint(
                            text = context.getString(R.string.mic_input_applies_next),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { micOpen = false }) {
                        Text(context.getString(R.string.label_close))
                    }
                },
            )
        }

        // --- Playback-capture support: which apps' audio cannot be captured. A read-only checkup, not a switch.
        // (The recording diagnostic lives only on the Injection page — that is where injection
        // failures are investigated; duplicating the list here was a copy of a copy.)
        // The scan walks every installed package + reads labels, so it must run on IO; results can
        // reach hundreds of rows, hence the dialog.
        var scanOpen by remember { mutableStateOf(false) }
        var scanRunning by remember { mutableStateOf(false) }
        var scanResult by remember { mutableStateOf<List<CaptureSupport.Entry>>(emptyList()) }
        var scanDone by remember { mutableStateOf(false) }
        var scanGuessed by remember { mutableStateOf(false) }
        val scanScope = rememberCoroutineScope()
        // Held so a second tap cancels the first scan instead of running two full package walks.
        var scanJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
        val runScan = {
            scanJob?.cancel()
            scanJob = scanScope.launch {
                scanRunning = true
                scanDone = false
                val result = withContext(Dispatchers.IO) { CaptureSupport.unsupportedApps(context) }
                scanResult = result
                scanGuessed = result.isNotEmpty() && result.none { it.certain }
                scanDone = true
                scanRunning = false
            }
        }
        PreferenceCategory(context.getString(R.string.label_capture_scan_group)) {
            Preference(
                icon = Icons.Default.Search,
                title = context.getString(R.string.label_capture_scan),
                summary = if (scanRunning) {
                    // The scan is not "starting send"; borrowing that string would make users think sending broke.
                    context.getString(R.string.capture_scan_running)
                } else {
                    context.getString(R.string.label_capture_scan_hint)
                },
                onClick = {
                    runScan()
                    scanOpen = true
                },
            )
        }
        if (scanOpen) {
            // The height cap follows the screen, not a fixed dp. App-heavy phones list dozens of rows:
            // a fixed dp hits the screen edge on small phones and wastes space on large ones — 60 % of
            // available height, list scrolls internally.
            val maxListHeight = (LocalConfiguration.current.screenHeightDp * 0.6f).dp
            AlertDialog(
                onDismissRequest = { scanOpen = false },
                title = { Text(context.getString(R.string.label_capture_scan)) },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = maxListHeight)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        when {
                            scanRunning -> Text(
                                text = context.getString(R.string.capture_scan_running),
                                style = MaterialTheme.typography.bodySmall,
                            )

                            !scanDone -> {}

                            scanResult.isEmpty() -> Text(
                                text = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                                    context.getString(R.string.capture_scan_limited)
                                } else {
                                    context.getString(R.string.capture_scan_none)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            else -> {
                                Text(
                                    text = context.getString(
                                        R.string.capture_scan_result, scanResult.size
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                if (scanGuessed) {
                                    Text(
                                        text = context.getString(R.string.capture_scan_guessed),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                }
                                scanResult.forEach { entry ->
                                    Column(modifier = Modifier.padding(top = 10.dp)) {
                                        Text(
                                            text = entry.label,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        Text(
                                            text = entry.packageName + " · " + context.getString(
                                                R.string.capture_scan_target, entry.targetSdk
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { runScan() }) {
                        Text(context.getString(R.string.label_refresh))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { scanOpen = false }) {
                        Text(context.getString(R.string.label_close))
                    }
                },
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PreferenceCategory(context.getString(R.string.label_notification)) {
                Preference(
                    icon = Icons.Default.Notifications,
                    title = context.getString(R.string.label_notification_settings),
                    intent = rememberIntent(
                        Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                        extras = Bundle().apply {
                            putString(Settings.EXTRA_APP_PACKAGE, BuildConfig.APPLICATION_ID)
                        }
                    )
                )
            }
        }

        PreferenceCategory(context.getString(R.string.label_about)) {
            Preference(
                icon = Icons.Default.Info,
                title = "AudioDrop",
                summary = remember { "${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE})" },
            )
            // This row used to have neither intent nor onClick — tapping did nothing and it looked broken.
            var creditsOpen by remember { mutableStateOf(false) }
            val creditsText = remember(creditsOpen) {
                if (!creditsOpen) ""
                else runCatching {
                    context.assets.open("third_party_licenses.txt")
                        .bufferedReader().use { it.readText() }
                }.getOrElse { context.getString(R.string.credits_note) }
            }
            Preference(
                icon = Icons.Default.Description,
                title = context.getString(R.string.label_credits),
                summary = context.getString(R.string.label_credits_hint),
                onClick = { creditsOpen = true },
            )
            if (creditsOpen) {
                AlertDialog(
                    onDismissRequest = { creditsOpen = false },
                    title = { Text(context.getString(R.string.label_credits)) },
                    text = {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 420.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = context.getString(R.string.label_credits_hint),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                text = creditsText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { creditsOpen = false }) {
                            Text(context.getString(R.string.label_close))
                        }
                    },
                )
            }
            // One tap to the releases page — the only place new versions are published.
            Preference(
                icon = Icons.Default.OpenInNew,
                title = context.getString(R.string.label_github),
                summary = context.getString(R.string.label_github_hint),
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/sheenling/AudioDrop/releases"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                },
            )
        }
    }
}

/**
 * One parameter row in the dialog: name on top, grey value below. Shows "not provided" when the
 * device omits it.
 */
@Composable
private fun DeviceRow(title: String, value: String?) {
    Column {
        Text(text = title, style = MaterialTheme.typography.bodyMedium)
        Text(
            text = value ?: stringResource(R.string.device_unknown),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Opens Developer options → Wireless debugging. There is no public action for the wireless-debugging screen, so try
 * the known component first and fall back to the developer-options list.
 */
private fun openWirelessDebugging(context: Context) {
    val candidates = listOf(
        Intent().setComponent(
            ComponentName(
                "com.android.settings",
                "com.android.settings.Settings\$WirelessDebuggingActivity",
            )
        ),
        Intent(ACTION_DEVELOPMENT_SETTINGS),
    )
    for (intent in candidates) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching { context.startActivity(intent) }.isSuccess
        if (ok) {
            return
        }
    }
    Toast.makeText(context, R.string.label_open_wireless_debugging, Toast.LENGTH_SHORT).show()
}
