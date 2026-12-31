/*
 *    Phone screen 2 — inject as a microphone.
 *
 *    The pairing code is NOT typed here. Android's "Pair device with pairing code" dialog is dismissed the moment
 *    the user switches back to this app, and the pairing endpoint disappears with it. Instead the
 *    six digits are typed in the notification shade (RemoteInput), which floats over that dialog:
 *    see inject/PairingService.kt.
 *
 *    There is no port field either. `adbd` picks a new port on every wireless-debugging toggle and again right
 *    after a successful pairing, so `WirelessAdb` finds one by itself (mDNS, LAN address first).
 *    Once paired, opening this screen reconnects and re-enables injection with no input at all.
 *
 *    Three routes to the same shell identity, all ending in the same `am instrument`:
 *      Wireless ADB  pair once, then automatic
 *      Shizuku     no dialog, needs the Shizuku app
 *      Root        no dialog, needs `su`
 *
 *    Two microphone modes, and they are the only scope control:
 *      Take over all recording apps (VIRTUAL) — every app that declares RECORD_AUDIO is matched.
 *      Follow the app list (SYSTEM)           — only the apps checked in the list are matched; the rest keep the
 *                                real microphone. Apps that are not checked are never touched.
 */

package io.github.mkckr0.audio_share_app.ui.screen

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.inject.Channel
import io.github.mkckr0.audio_share_app.inject.InjectRuntime
import io.github.mkckr0.audio_share_app.inject.InjectionChannel
import io.github.mkckr0.audio_share_app.inject.PairingService
import io.github.mkckr0.audio_share_app.inject.PairingSession
import io.github.mkckr0.audio_share_app.inject.RecordingDiag
import io.github.mkckr0.audio_share_app.model.InjectionPrefs
import io.github.mkckr0.audio_share_app.model.MicPolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class TargetApp(
    val uid: Int,
    val label: String,
    val packageName: String,
    val canRecord: Boolean,
)

private fun Drawable?.toIconBitmap(): Bitmap? = runCatching {
    this?.toBitmap(width = 96, height = 96)
}.getOrNull()

/**
 * Every app the user could plausibly pick: the ones with a launcher icon, plus anything that
 * declares RECORD_AUDIO (voice recorders often have no launcher icon). `QUERY_ALL_PACKAGES` in the
 * manifest is what makes this complete on Android 11+.
 *
 * Icons are NOT decoded here. The old code called `info.loadIcon(pm)` + `toBitmap(96,96)` per
 * package: with 100+ apps that was 100+ disk reads and bitmap scalings on the main thread, and
 * opening this page froze for seconds (worst on mid-range SoCs). Now only names and UIDs are read;
 * an icon is decoded on demand once its row is visible.
 *
 * Must be called on IO: `getInstalledPackages` is itself a synchronous PackageManager query.
 */
private fun loadTargets(context: Context): List<TargetApp> {
    val pm = context.packageManager
    @Suppress("DEPRECATION")
    val packages = runCatching {
        pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
    }.getOrDefault(emptyList())

    // One query collects the set of packages with a launcher icon, instead of calling
    // getLaunchIntentForPackage per package. The latter is a queryIntentActivities per package — one
    // binder IPC each; 150 apps meant 150 cross-process queries and 1-2 s on mid-range SoCs, the main
    // reason this page was slow to open. One queryIntentActivities here, then pure in-memory
    // filtering; the manifest's <queries> declares the LAUNCHER intent and QUERY_ALL_PACKAGES is set,
    // so the result is equivalent.
    val launcherPackages = runCatching {
        pm.queryIntentActivities(
            android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER),
            0,
        ).mapNotNullTo(HashSet()) { it.activityInfo?.packageName }
    }.getOrDefault(HashSet())

    return packages.asSequence()
        .filter { it.packageName != context.packageName }
        .mapNotNull { pkg ->
            val info = pkg.applicationInfo ?: return@mapNotNull null
            val canRecord =
                pkg.requestedPermissions?.contains(Manifest.permission.RECORD_AUDIO) == true
            val isLauncher = pkg.packageName in launcherPackages
            if (!canRecord && !isLauncher) {
                return@mapNotNull null
            }
            val label = runCatching { pm.getApplicationLabel(info).toString() }
                .getOrDefault(pkg.packageName)
            TargetApp(info.uid, label, pkg.packageName, canRecord)
        }
        .sortedWith(compareBy({ !it.canRecord }, { it.label.lowercase() }))
        .toList()
}

@Composable
fun InjectScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { InjectionPrefs(context) }
    var policy by remember { mutableStateOf(prefs.micPolicy) }
    var targets by remember { mutableStateOf(prefs.targetUids) }
    var tick by remember { mutableIntStateOf(0) }
    var search by remember { mutableStateOf("") }
    var onlyRecorders by remember { mutableStateOf(true) }

    var copied by remember { mutableStateOf(false) }
    var channel by remember { mutableStateOf(Channel.from(prefs.channel)) }
    var channelBusy by remember { mutableStateOf(false) }
    var channelMessage by remember { mutableStateOf("") }
    var rootChecked by remember { mutableStateOf(false) }
    var rootOk by remember { mutableStateOf(false) }

    // su probing spawns a process, so it runs once off the main thread rather than per frame.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        rootOk = InjectionChannel.isRootAvailable()
        rootChecked = true
    }

    // Scanning installed packages is a synchronous PackageManager query (tens to hundreds of ms with
    // 100+ apps) and must leave the main thread, else the whole page freezes — this page's biggest jank source.
    var apps by remember { mutableStateOf<List<TargetApp>>(emptyList()) }
    var appsLoaded by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        apps = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            loadTargets(context)
        }
        appsLoaded = true
    }
    val filtered = remember(apps, search, onlyRecorders) {
        apps.filter { app ->
            (!onlyRecorders || app.canRecord) &&
                (search.isBlank() ||
                    app.label.contains(search, ignoreCase = true) ||
                    app.packageName.contains(search, ignoreCase = true))
        }
    }

    // Counter state lives in statics shared with the instrumentation, so poll it.
    //
    // Tick only when something actually changed. tick++ recomposes the whole page, including the
    // follow-mode app list (100+ items); the old unconditional increment every 500 ms rebuilt the
    // list twice a second, which is exactly why scrolling felt bad on mid-range phones. An idle loop
    // now writes no state at all.
    CounterTicker(onTick = { tick++ })

    val state = remember(tick) { InjectRuntime.state }
    val detail = remember(tick) { InjectRuntime.detail }
    val fed = remember(tick) { InjectRuntime.bytesFed }
    val underruns = remember(tick) { InjectRuntime.underruns }
    val busy = channelBusy
    val progress = channelMessage
    val active = state == InjectRuntime.State.READY || state == InjectRuntime.State.WAITING

    // The pairing service owns the work; the screen just mirrors PairingSession on each tick.
    val pairingStage = remember(tick) { PairingSession.stage }
    val pairingMessage = remember(tick) {
        when (PairingSession.stage) {
            PairingSession.Stage.DONE -> context.getString(R.string.pair_ok)
            else -> PairingSession.detail
        }
    }
    val pairingActive = pairingStage == PairingSession.Stage.SEARCHING ||
        pairingStage == PairingSession.Stage.AWAITING_CODE ||
        pairingStage == PairingSession.Stage.PAIRING ||
        pairingStage == PairingSession.Stage.ENABLING

    // Once paired, stop nagging: Shizuku/root need no pairing so they auto-try every time; wireless
    // ADB also auto-tries and only prompts for pairing on failure. It used to gate on everPaired
    // alone, forcing Shizuku/root users to tap manually on every visit.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return@LaunchedEffect
        }
        val autoTry = prefs.everPaired || channel != Channel.WIRELESS
        if (autoTry && !active && !channelBusy) {
            channelBusy = true
            channelMessage = context.getString(R.string.self_busy)
            scope.launch {
                val result = InjectionChannel.start(context, channel)
                channelMessage = if (result.isSuccess) "" else result.exceptionOrNull()?.message.orEmpty()
                channelBusy = false
            }
        }
    }

    // Recording diagnostics are a reflection walk over the audio service; sample them twice a
    // second on a worker thread, not on every recomposition of the main thread.
    var recorders by remember { mutableStateOf("") }
    androidx.compose.runtime.LaunchedEffect(active) {
        if (!active) {
            recorders = ""
            return@LaunchedEffect
        }
        var last = ""
        while (true) {
            val now = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                RecordingDiag.describe(context)
            }
            // Write state only when the content really changed. This used to write unconditionally
            // every 1.5 s, and any Compose write recomposes the page (including the 100+-item app
            // list) — an untouched Inject page was rebuilt every second. The recorder list changes on
            // the order of tens of seconds; nearly all rounds were empty writes.
            if (now != last) {
                last = now
                recorders = now
            }
            delay(1500)
        }
    }

    val command = "adb shell " + InjectionChannel.instrumentationCommand(context.packageName)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = context.getString(R.string.page_inject),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = context.getString(R.string.page_inject_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        CardBox {
            CardTitle(context.getString(R.string.section_inject_status))
            val (title, color) = when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.S ->
                    context.getString(R.string.inject_unsupported) to MaterialTheme.colorScheme.error

                state == InjectRuntime.State.ERROR ->
                    context.getString(R.string.inject_error) to MaterialTheme.colorScheme.error

                active -> context.getString(R.string.inject_ready) to MaterialTheme.colorScheme.tertiary

                else -> context.getString(R.string.inject_idle) to MaterialTheme.colorScheme.onSurfaceVariant
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = color,
            )
            if (detail.isNotEmpty()) {
                Hint(detail)
            }
            if (active) {
                KeyValue(context.getString(R.string.stat_fed), "${fed / 1024} KiB")
                KeyValue(context.getString(R.string.stat_underruns), underruns.toString())
                OutlinedButton(
                    onClick = { InjectRuntime.stopRequested = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(context.getString(R.string.inject_stop))
                }
            }
        }

        if (!active) {
            CardBox {
                CardTitle(context.getString(R.string.section_self_enable))
                Hint(context.getString(R.string.channel_hint))

                // Three ways to the same shell identity. Root and Shizuku need no dialog at all;
                // wireless is the only one that works on a stock, unrooted, non-Shizuku phone.
                ChannelOption(
                    title = context.getString(R.string.channel_wireless),
                    detail = context.getString(R.string.channel_wireless_detail),
                    selected = channel == Channel.WIRELESS,
                    onClick = {
                        channel = Channel.WIRELESS
                        prefs.channel = channel.prefValue
                        channelMessage = ""
                    },
                )
                ChannelOption(
                    title = context.getString(R.string.channel_shizuku),
                    detail = context.getString(
                        if (InjectionChannel.availability(Channel.SHIZUKU)) {
                            R.string.channel_shizuku_ready
                        } else {
                            R.string.channel_shizuku_detail
                        }
                    ),
                    selected = channel == Channel.SHIZUKU,
                    onClick = {
                        channel = Channel.SHIZUKU
                        prefs.channel = channel.prefValue
                        channelMessage = ""
                    },
                )
                ChannelOption(
                    title = context.getString(R.string.channel_root),
                    detail = context.getString(
                        if (rootChecked && rootOk) R.string.channel_root_ready
                        else R.string.channel_root_detail
                    ),
                    selected = channel == Channel.ROOT,
                    onClick = {
                        channel = Channel.ROOT
                        prefs.channel = channel.prefValue
                        channelMessage = ""
                    },
                )

                // Wireless is the only route with a user-visible step. The order matters, and it is
                // VirtuMic's: find the port first, then ask for the code — in the notification
                // shade, because an in-app dialog would dismiss the system pairing dialog.
                if (channel == Channel.WIRELESS) {
                    // Without POST_NOTIFICATIONS the reply box never appears, so pairing cannot
                    // work at all on Android 13+. Say so instead of failing silently.
                    // Cannot `remember`: the page does not recompose after the user dismisses the
                    // system permission dialog, so a cached false would keep this red text up forever;
                    // conversely, toggling notifications off in system settings would not be picked up.
                    var notificationsOn by remember { mutableStateOf(true) }
                    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                        notificationsOn = androidx.core.app.NotificationManagerCompat
                            .from(context).areNotificationsEnabled()
                    }
                    if (!notificationsOn) {
                        Hint(
                            context.getString(R.string.notif_pair_no_permission),
                            MaterialTheme.colorScheme.error,
                        )
                    }
                    Button(
                        onClick = { PairingService.start(context) },
                        enabled = !busy && !pairingActive && notificationsOn &&
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(context.getString(R.string.action_pair))
                    }
                    Hint(context.getString(R.string.pair_howto))
                    if (pairingStage != PairingSession.Stage.IDLE) {
                        val text = when (pairingStage) {
                            PairingSession.Stage.SEARCHING -> context.getString(R.string.pair_finding)
                            PairingSession.Stage.AWAITING_CODE ->
                                context.getString(R.string.pair_port_found, PairingSession.port)
                            PairingSession.Stage.PAIRING -> context.getString(R.string.self_busy)
                            PairingSession.Stage.ENABLING ->
                                context.getString(R.string.notif_pair_progress_enable)
                            else -> pairingMessage
                        }
                        Hint(
                            text = text,
                            color = if (pairingStage == PairingSession.Stage.FAILED) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }

                Button(
                    onClick = {
                        channelBusy = true
                        channelMessage = context.getString(R.string.self_busy)
                        scope.launch {
                            val result = InjectionChannel.start(context, channel)
                            channelMessage = if (result.isSuccess) {
                                ""
                            } else {
                                result.exceptionOrNull()?.message.orEmpty()
                            }
                            channelBusy = false
                        }
                    },
                    // An attached session is already active (WAITING is the normal idle state while
                    // no audio is flowing); a second tap would only launch another instrumentation.
                    enabled = !busy && !active && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        context.getString(
                            when {
                                busy -> R.string.self_busy
                                channel == Channel.WIRELESS -> R.string.action_enable
                                else -> R.string.action_enable_now
                            }
                        )
                    )
                }

                if (progress.isNotEmpty()) {
                    Hint(progress, MaterialTheme.colorScheme.onSurface)
                }
            }
        }

        CardBox {
            CardTitle(context.getString(R.string.section_mic_policy))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip(
                    text = context.getString(R.string.policy_virtual),
                    selected = policy == MicPolicy.VIRTUAL,
                    onClick = {
                        policy = MicPolicy.VIRTUAL
                        prefs.micPolicy = policy
                    },
                )
                ChoiceChip(
                    text = context.getString(R.string.policy_system),
                    selected = policy == MicPolicy.SYSTEM,
                    onClick = {
                        policy = MicPolicy.SYSTEM
                        prefs.micPolicy = policy
                    },
                )
            }
            Hint(context.getString(R.string.policy_hint))
            if (policy == MicPolicy.SYSTEM && targets.isEmpty()) {
                Hint(context.getString(R.string.policy_need_target), MaterialTheme.colorScheme.error)
            }
        }

        if (policy == MicPolicy.SYSTEM) {
            CardBox {
                CardTitle(context.getString(R.string.section_targets))
                Hint(context.getString(R.string.targets_hint))

                // Chosen apps: shown by name (not by UID/package), so it is obvious what injection
                // covers without scrolling the whole list.
                if (targets.isNotEmpty()) {
                    val chosen = apps.filter { targets.contains(it.uid) }
                    Text(
                        text = context.getString(R.string.targets_chosen, chosen.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = chosen.joinToString("、") { it.label },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Hint(context.getString(R.string.policy_need_target), MaterialTheme.colorScheme.error)
                }

                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text(context.getString(R.string.label_search_apps)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChoiceChip(
                        text = context.getString(R.string.label_only_recorders),
                        selected = onlyRecorders,
                        onClick = { onlyRecorders = true },
                    )
                    ChoiceChip(
                        text = context.getString(R.string.label_show_all_apps),
                        selected = !onlyRecorders,
                        onClick = { onlyRecorders = false },
                    )
                }
                Text(
                    text = if (!appsLoaded) context.getString(R.string.targets_loading)
                    else "${filtered.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp),
                ) {
                    items(filtered, key = { it.packageName }) { app ->
                        AppRow(
                            app = app,
                            checked = targets.contains(app.uid),
                            onToggle = {
                                targets = if (targets.contains(app.uid)) targets - app.uid else targets + app.uid
                                prefs.targetUids = targets
                            },
                        )
                    }
                }
                Hint(context.getString(R.string.scope_restart_hint))
            }
        }

        CardBox {
            CardTitle(context.getString(R.string.section_diagnose))
            Hint(context.getString(R.string.diagnose_hint))
            // When inactive, keep only the one line explaining why it is empty: it used to print both
            // "shown only while injecting" and "none" — the same statement twice, reading like a fault.
            Text(
                text = when {
                    !active -> context.getString(R.string.diagnose_only_active)
                    recorders.isEmpty() -> context.getString(R.string.diagnose_none)
                    else -> recorders
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        CardBox {
            CardTitle(context.getString(R.string.section_adb_command))
            Hint(context.getString(R.string.inject_adb_hint))
            SelectionContainer {
                Text(
                    text = command,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            OutlinedButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("AudioDrop", command))
                    copied = true
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    context.getString(
                        if (copied) R.string.inject_copied else R.string.inject_copy_command
                    )
                )
            }
        }
    }

    // The pairing code is typed in the notification shade (see inject/PairingService.kt): switching
    // back to this page dismisses the system pairing dialog, and adbd stops listening on
    // `_adb-tls-pairing` the moment it closes — an in-app dialog can therefore never pair.
}

@Composable
private fun AppRow(app: TargetApp, checked: Boolean, onToggle: () -> Unit) {
    // Icons are now decoded on demand, one per row as it scrolls into view. Decoding all up front
    // (loadIcon + 96×96 scale each) cost hundreds of ms with 100+ apps. Decoding on IO; main thread gets results.
    val context = LocalContext.current
    var icon by remember(app.packageName) { mutableStateOf<Bitmap?>(null) }
    androidx.compose.runtime.LaunchedEffect(app.packageName) {
        icon = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                context.packageManager.getApplicationIcon(app.packageName).toIconBitmap()
            }.getOrNull()
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = { onToggle() })
        if (icon != null) {
            Image(
                bitmap = icon!!.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier
                    .size(32.dp)
                    .padding(end = 8.dp),
            )
        }
        Column {
            // The app name is the headline; the package name is only a subtitle, because a user picks
            // "WeChat", not "com.tencent.mm".
            Text(
                text = app.label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
            )
            Text(
                text = if (app.canRecord) app.packageName
                else "${app.packageName} · ${stringResource(R.string.label_app_no_record)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ChannelOption(
    title: String,
    detail: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(modifier = Modifier.padding(start = 4.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Polls injection/pairing state, calling back ONLY when the snapshot actually changed.
 *
 * Every callback recomposes the whole page, which contains the app list — an idle loop must not fire.
 */
@Composable
private fun CounterTicker(onTick: () -> Unit) {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        var last = ""
        while (true) {
            val now = buildString {
                append(InjectRuntime.state.ordinal)
                append('|').append(InjectRuntime.detail)
                append('|').append(InjectRuntime.bytesFed / 4096)
                append('|').append(InjectRuntime.underruns)
                append('|').append(PairingSession.stage.ordinal)
                append('|').append(PairingSession.detail)
                append('|').append(PairingSession.port)
            }
            if (now != last) {
                last = now
                onTick()
            }
            delay(500)
        }
    }
}
