/*
 *    Phone screen 1 — connect.
 *
 *    The PC address, one start/stop control, and the choice that defines the whole product:
 *    speaker (listen), mic injection, or both. Everything else lives on its own screen.
 */

package io.github.mkckr0.audio_share_app.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.text.isDigitsOnly
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.Player
import androidx.media3.session.SessionCommand
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.audio.MicCapture
import io.github.mkckr0.audio_share_app.audio.PlaybackCapture
import io.github.mkckr0.audio_share_app.inject.InjectRuntime
import io.github.mkckr0.audio_share_app.model.AudioMode
import io.github.mkckr0.audio_share_app.model.InjectionPrefs
import io.github.mkckr0.audio_share_app.service.AudioPlayer
import io.github.mkckr0.audio_share_app.service.PlaybackService
import io.github.mkckr0.audio_share_app.service.UplinkController
import io.github.mkckr0.audio_share_app.ui.MainActivity
import io.github.mkckr0.audio_share_app.ui.screen.HomeScreenViewModel.UiState
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(viewModel: HomeScreenViewModel = viewModel()) {
    val context = LocalContext.current
    val activity = context as MainActivity
    val scope = rememberCoroutineScope()
    val prefs = remember { InjectionPrefs(context) }

    LifecycleStartEffect(Unit) {
        UplinkController.rememberContext(context)
        onStopOrDispose { }
    }

    when (val uiState = viewModel.uiState.collectAsStateWithLifecycle().value) {
        UiState.Loading -> {}
        is UiState.Success -> {
            var host by remember(uiState.host) { mutableStateOf(uiState.host) }
            var port by remember(uiState.port) { mutableStateOf(uiState.port.toString()) }
            var started by remember { mutableStateOf(false) }
            // Receiving (whether sound is actually taken). Distinct from started (connection): you can
            // be connected yet not receive. The state lives in AudioPlayer and the float ball reads the
            // same copy, so the two cannot disagree.
            val receiving = AudioPlayer.receiving
            // Which way receiving plays — null = not chosen yet. Like the send card's three chips: no
            // choice highlights nothing and shows no volume bar. prefs.mode only updates when the user
            // actually taps a chip, and can itself be null (never chosen), so keep its nullability here.
            var receiveMode by remember { mutableStateOf(prefs.mode) }
            // Both sliders are shared with the floating ball panel (same prefs), so they are hoisted
            // here and re-read in LifecycleStartEffect below whenever Home comes back to the front.
            var gain by remember { mutableFloatStateOf(prefs.gainPercent / 100f) }
            var speaker by remember { mutableFloatStateOf(prefs.speakerVolume) }

            // InjectRuntime is a plain static shared with the instrumentation, so it does not
            // recompose by itself; poll it while this screen is visible.
            var injected by remember { mutableStateOf(InjectRuntime.state == InjectRuntime.State.READY) }
            androidx.compose.runtime.LaunchedEffect(Unit) {
                while (true) {
                    // Write state only when it actually changed: a Compose mutableState write
                    // recomposes the whole page, and an unconditional write per second rebuilt Home
                    // (send card, log card included) every second — one of the sources of "sluggish
                    // UI" on mid-range phones.
                    val now = InjectRuntime.state == InjectRuntime.State.READY ||
                        InjectRuntime.state == InjectRuntime.State.WAITING
                    if (now != injected) {
                        injected = now
                    }
                    kotlinx.coroutines.delay(1000)
                }
            }

            val isHostError by remember { derivedStateOf { host.isEmpty() } }
            val isPortError by remember { derivedStateOf { port.isEmpty() } }

            /** Connect/disconnect does exactly one thing: build or tear down the link. Sending and receiving belong to the two cards below. */
            fun connect() {
                val portValue = port.toIntOrNull()
                if (isHostError || isPortError || portValue == null) {
                    return
                }
                scope.launch {
                    viewModel.saveNetWorkSettings(host, portValue).join()
                    // "Connect" only builds the link: connecting never auto-starts receiving; the receive card's switch decides that.
                    val controller = activity.awaitMediaController()
                    controller.play()
                    controller.sendCustomCommand(
                        SessionCommand(
                            if (AudioPlayer.receiving) PlaybackService.ACTION_RECEIVE_ON
                            else PlaybackService.ACTION_RECEIVE_OFF,
                            Bundle.EMPTY,
                        ),
                        Bundle.EMPTY,
                    )
                }
            }

            fun disconnect() {
                scope.launch { activity.awaitMediaController().stop() }
            }

            /** Toggles only "take sound"; the connection stays untouched. */
            fun setReceiving(on: Boolean) {
                scope.launch {
                    activity.awaitMediaController().sendCustomCommand(
                        SessionCommand(
                            if (on) PlaybackService.ACTION_RECEIVE_ON else PlaybackService.ACTION_RECEIVE_OFF,
                            Bundle.EMPTY,
                        ),
                        Bundle.EMPTY,
                    )
                }
            }

            /**
             * A chip on the receive card tapped. Toggle-style like the send card's chips: tap once to
             * actually start receiving that way, tap again to stop. It never connects to the PC — the
             * button above owns that; this only expresses "take sound or not". With no connection the
             * intent is remembered and AudioPlayer re-sends cmd_play per it after connecting.
             */
            fun chooseMode(next: AudioMode) {
                if (receiveMode == next && AudioPlayer.receiving) {
                    // Tap again = stop receiving. The chip highlight follows receiving and turns itself
                    // off; receiveMode / prefs.mode are kept so the next enable reuses the last way.
                    setReceiving(false)
                    return
                }
                receiveMode = next
                prefs.mode = next
                setReceiving(true)
                if (started) {
                    scope.launch {
                        activity.awaitMediaController().volume =
                            if (next == AudioMode.INJECT) 0f else prefs.speakerVolume
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = context.getString(R.string.page_connect),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = context.getString(R.string.page_connect_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                CardBox {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = {
                                if (it.isEmpty() || !it.contains(Regex("\\s"))) {
                                    host = it
                                }
                            },
                            enabled = !started,
                            isError = isHostError,
                            label = { Text(context.getString(R.string.label_host)) },
                            singleLine = true,
                            modifier = Modifier.weight(0.7f),
                        )
                        OutlinedTextField(
                            value = port,
                            onValueChange = {
                                // toIntOrNull, not toInt: a long paste ("65530123456789") overflows and
                                // toInt() would throw out of the text field's change handler.
                                if (it.isEmpty()) {
                                    port = it
                                } else if (it.isDigitsOnly()) {
                                    val parsed = it.toIntOrNull()
                                    if (parsed != null && parsed in 1..65535) {
                                        port = it
                                    }
                                }
                            },
                            enabled = !started,
                            isError = isPortError,
                            label = { Text(context.getString(R.string.label_port)) },
                            singleLine = true,
                            modifier = Modifier.weight(0.3f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                    }
                    // Connect only builds/tears down the link; which way receiving plays is the cards' business.
                    Button(
                        onClick = { if (started) disconnect() else connect() },
                        enabled = started || (!isHostError && !isPortError && port.toIntOrNull() != null),
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text(
                            context.getString(
                                if (started) R.string.label_disconnect else R.string.label_connect
                            )
                        )
                    }
                }

                // One card per direction, identical layout: name left of the title, a master switch right.
                // The switch only governs "take sound": on = hear the PC, off = mute; it NEVER connects —
                // the button above owns that, neither substitutes the other (explicit user requirement).
                SectionCard(
                    title = context.getString(R.string.receiving_card_title),
                    checked = receiving,
                    onCheckedChange = { on ->
                        if (on) {
                            // Default to speaker when nothing is chosen — the most common case; better
                            // than a lit switch that plays nothing.
                            if (receiveMode == null) {
                                receiveMode = AudioMode.LISTEN
                                prefs.mode = AudioMode.LISTEN
                            }
                            setReceiving(true)
                            scope.launch {
                                activity.awaitMediaController().volume =
                                    if (receiveMode == AudioMode.INJECT) 0f else prefs.speakerVolume
                            }
                        } else {
                            // Turning receiving off: the chip highlight follows receiving and dies with it;
                            // receiveMode is not cleared here — the next enable reuses the last way.
                            setReceiving(false)
                        }
                    },
                ) {
                    Hint(
                        context.getString(
                            when {
                                !started -> R.string.receiving_hint_need_connection
                                receiveMode == null -> R.string.receiving_hint_parallel
                                else -> R.string.mode_hint
                            }
                        )
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // Chip highlight = currently receiving this way. All off when the switch is off;
                        // turning it on lights the last one again (remembered by receiveMode).
                        ChoiceChip(
                            text = context.getString(R.string.mode_listen),
                            selected = receiving && receiveMode == AudioMode.LISTEN,
                            onClick = { chooseMode(AudioMode.LISTEN) },
                        )
                        ChoiceChip(
                            text = context.getString(R.string.mode_inject),
                            selected = receiving && receiveMode == AudioMode.INJECT,
                            onClick = { chooseMode(AudioMode.INJECT) },
                        )
                        ChoiceChip(
                            text = context.getString(R.string.mode_both),
                            selected = receiving && receiveMode == AudioMode.BOTH,
                            onClick = { chooseMode(AudioMode.BOTH) },
                        )
                    }

                    // The injection hint shows only when injection is really the active receive path.
                    // With the switch off, the extra controls below must collapse with it — judging by
                    // receiveMode alone left the volume/gain sliders behind after turning the switch
                    // off, looking like the off had failed.
                    val injectActive = receiving &&
                        (receiveMode == AudioMode.INJECT || receiveMode == AudioMode.BOTH)
                    val speakerActive = receiving &&
                        (receiveMode == AudioMode.LISTEN || receiveMode == AudioMode.BOTH)

                    if (injectActive) {
                        Hint(
                            text = context.getString(
                                if (injected) R.string.mode_inject_active
                                else R.string.mode_inject_inactive
                            ),
                            color = if (injected) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                    }

                    // Injection gain only exists on the injection path, so it is shown whenever that path is
                    // in use — including speaker+inject, where the speaker plays the same audio but the
                    // gain is still what the target app records.
                    if (injectActive) {
                        Text(
                            text = context.getString(R.string.label_gain) + "  " + (gain * 100).toInt() + " %",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Slider(
                            value = gain,
                            onValueChange = {
                                gain = it
                                prefs.gainPercent = (it * 100).toInt()
                                InjectRuntime.gain = it
                            },
                            valueRange = 0f..2f,
                        )
                        Hint(context.getString(R.string.gain_hint))
                    }

                    // Speaker volume: independent of the phone's volume keys, and independent of the
                    // injection gain above. Shown for speaker and speaker+inject — and never before the
                    // user has picked anything.
                    if (speakerActive) {
                        // Switching into mic mode sets the media volume to 0, so re-apply the user's
                        // own speaker level whenever the mode shows this slider again. Without this
                        // the slider came back at 0 % and the speaker stayed silent.
                        // Only while receiving: a connected-but-idle link should not change volume.
                        androidx.compose.runtime.LaunchedEffect(receiveMode, receiving) {
                            if (receiving) {
                                activity.awaitMediaController().volume = speaker
                            }
                        }
                        Text(
                            text = context.getString(R.string.label_speaker_volume) + "  " +
                                (speaker * 100).toInt() + " %",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Slider(
                            value = speaker,
                            onValueChange = {
                                speaker = it
                                prefs.speakerVolume = it
                                scope.launch { activity.awaitMediaController().volume = it }
                            },
                            valueRange = 0f..1f,
                        )
                        Hint(context.getString(R.string.speaker_volume_hint))
                    }
                }

                // Send (phone → PC). Layout identical to the card above: name left, master switch right.
                // Master = any lane sending; opening starts the last-chosen lane, closing stops both.
                SendCard()

                CardBox {
                    CardTitle(context.getString(R.string.section_log))
                    SelectionContainer {
                        Text(
                            text = AudioPlayer.message.ifEmpty { context.getString(R.string.label_idle) },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(96.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    }
                    // Playback drops used to be invisible: the old code ignored the short write and
                    // the audio just glitched. Only shown once something was actually dropped.
                    var dropped by remember { mutableLongStateOf(0L) }
                    androidx.compose.runtime.LaunchedEffect(started) {
                        while (started) {
                            dropped = AudioPlayer.droppedBytes
                            kotlinx.coroutines.delay(1000)
                        }
                    }
                    if (dropped > 0) {
                        Hint(
                            text = context.getString(R.string.label_dropped, dropped / 1024),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            LifecycleStartEffect(true) {
                // On returning to the foreground, re-read state that either side may have changed: the
                // mode may have been switched on the float ball, the connection may have been made
                // there. Without re-reading, this page keeps showing stale highlights.
                receiveMode = prefs.mode
                // The float ball panel edits the same gain and speaker volume; re-read them too so
                // the two sliders (and their % labels) do not show the values from before the panel.
                gain = prefs.gainPercent / 100f
                speaker = prefs.speakerVolume
                val listener = object : Player.Listener {
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        started = playWhenReady
                    }
                }
                scope.launch {
                    activity.awaitMediaController().run {
                        started = playWhenReady
                        // Touch the media volume only while actually receiving. It used to set it
                        // unconditionally per the receive mode, so a user whose last mode was mic had
                        // their media volume crushed to 0 just by returning Home — even while not
                        // receiving, killing other apps' music too. The receive card already guards
                        // this; the two places must agree.
                        if (AudioPlayer.receiving) {
                            volume = if (receiveMode == AudioMode.INJECT) 0f else prefs.speakerVolume
                        }
                        addListener(listener)
                    }
                }
                onStopOrDispose {
                    scope.launch {
                        activity.awaitMediaController().removeListener(listener)
                    }
                }
            }

            // On connect (inside AudioPlayer) receiving is already reset to off; no state change needed
            // here: the UI reads AudioPlayer.receiving directly, so the switch follows on its own.
        }
    }
}

/**
 * Send (phone → PC).
 *
 * Layout identical to the receive card above: name left of the title, one master switch right. The
 * top half listens to the PC, this one sends the phone's audio out — two independent directions, one
 * or both can run.
 *
 * The master switch governs all of send (off = both lanes stop). Mic / speaker below are the two
 * sub-switches: mic only, speaker only, or both. Each lane's permission is requested the first time
 * that lane is enabled.
 */
private const val BOTH_START = "both"

@Composable
private fun SendCard() {
    val context = LocalContext.current

    val micLane = UplinkController.lane(UplinkController.Source.MIC)
    val outLane = UplinkController.lane(UplinkController.Source.PLAYBACK)
    // The lane used last; remembered so the master switch reuses it on the next enable.
    val prefs = remember { InjectionPrefs(context) }
    var lastSource by remember {
        mutableStateOf(
            if (prefs.lastUplinkSource == UplinkController.Source.PLAYBACK.name) {
                UplinkController.Source.PLAYBACK
            } else {
                UplinkController.Source.MIC
            }
        )
    }
    val anyRunning = micLane.isRunning || outLane.isRunning

    // A MediaProjection can only come from the system dialog, and since Android 14 a token is
    // single-use, so it must NOT be cached: every speaker enable re-requests it, and stopping must
    // call stop() — else the system "casting" indicator hangs and the next session fails on the stale token.
    val projectionManager = remember {
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
    }
    // Saved across configuration changes: the projection consent dialog rotates the activity, and
    // losing this flag made the grant result resume nothing.
    var waitingForProjection by rememberSaveable { mutableStateOf(false) }
    // The grant callback must be able to launch coroutines: waiting for the foreground service suspends, and the callback itself runs on main.
    val projectionScope = rememberCoroutineScope()
    // RECORD_AUDIO is required by BOTH sending lanes (AudioPlaybackCapture needs it too). Ask for
    // it BEFORE the screen-capture consent, and remember which control was tapped, so the grant
    // resumes that lane instead of always starting the microphone lane. Saved across configuration
    // changes for the same reason as waitingForProjection.
    var pendingStart by rememberSaveable { mutableStateOf<String?>(null) }
    var requestProjectionAfterPermission by rememberSaveable { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingStart
        pendingStart = null
        if (pending == null) {
            return@rememberLauncherForActivityResult
        }
        val wantsMic = pending == UplinkController.Source.MIC.name || pending == BOTH_START
        val wantsProjection = pending == UplinkController.Source.PLAYBACK.name || pending == BOTH_START
        if (!granted) {
            // Surface the missing permission on the tapped control instead of staying silently idle.
            if (wantsMic) UplinkController.markPermissionDenied(UplinkController.Source.MIC)
            if (wantsProjection) UplinkController.markPermissionDenied(UplinkController.Source.PLAYBACK)
            return@rememberLauncherForActivityResult
        }
        if (wantsMic) {
            UplinkController.start(context, UplinkController.Source.MIC)
        }
        // The speaker lane needs the system screen-capture consent dialog next; a state flag makes
        // the recomposition after the permission callback run the projection launcher.
        if (wantsProjection) {
            requestProjectionAfterPermission = true
        }
    }

    /** Starts the RECORD_AUDIO request for one pending control ([pendingStart] key); no-op while one is up. */
    fun requestRecordPermissionFor(key: String) {
        if (pendingStart == null) {
            pendingStart = key
            permissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // Resume with whatever requested the grant, not an unconditional speaker start.
        val resume = waitingForProjection
        waitingForProjection = false
        if (result.resultCode == android.app.Activity.RESULT_OK && result.data != null) {
            val data = result.data!!
            val resultCode = result.resultCode
            // The token must NOT be fetched synchronously here.
            //
            // getMediaProjection() requires a mediaProjection-type foreground service to be running
            // already, while startForegroundService() merely posts the request to the main thread —
            // startForeground() waits for it to go idle. This callback IS the main thread, so a
            // synchronous call necessarily precedes foreground entry: the check fails with
            // SecurityException (formerly swallowed by runCatching — "tapped allow, nothing started,
            // second try works"). Suspend until the service is really ready, then take the token.
            projectionScope.launch {
                val ready = runCatching { UplinkController.prepareProjection(context) }
                    .onFailure { Log.w("HomeScreen", "prepareProjection failed: ${it.message}") }
                    .getOrDefault(false)
                val projection = runCatching {
                    projectionManager?.getMediaProjection(resultCode, data)
                }.onFailure {
                    Log.w("HomeScreen", "getMediaProjection failed (fgReady=$ready): ${it.javaClass.simpleName}: ${it.message}")
                }.getOrNull()
                if (projection != null) {
                    if (resume) {
                        // Hand the token straight to UplinkController: it stop()s on stop/failure/
                        // link loss. If the page held it, switching tabs (destroying the Composable)
                        // would orphan the token — the "casting" indicator stays on and the next
                        // capture gets a dead token.
                        UplinkController.start(
                            context,
                            UplinkController.Source.PLAYBACK,
                            projection,
                            onNeedPermission = { requestRecordPermissionFor(UplinkController.Source.PLAYBACK.name) },
                        )
                    } else {
                        // Nobody wants this grant anymore (speaker toggled off during the dialog): release now, do not leave the indicator up.
                        runCatching { projection.stop() }
                    }
                    return@launch
                }
                // Token unavailable: surface the reason instead of stalling on "starting".
                if (resume) {
                    UplinkController.start(
                        context,
                        UplinkController.Source.PLAYBACK,
                        onNeedPermission = { requestRecordPermissionFor(UplinkController.Source.PLAYBACK.name) },
                    )
                }
            }
            return@rememberLauncherForActivityResult
        }
        // The user denied screen capture. Surface the state instead of stalling on "starting".
        if (resume) {
            UplinkController.start(
                context,
                UplinkController.Source.PLAYBACK,
                onNeedPermission = { requestRecordPermissionFor(UplinkController.Source.PLAYBACK.name) },
            )
        }
    }

    // Resume the speaker lane's screen-capture consent after RECORD_AUDIO was just granted.
    androidx.compose.runtime.LaunchedEffect(requestProjectionAfterPermission) {
        if (!requestProjectionAfterPermission) return@LaunchedEffect
        requestProjectionAfterPermission = false
        if (PlaybackCapture.isSupported() && projectionManager != null) {
            waitingForProjection = true
            projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
        } else {
            UplinkController.start(context, UplinkController.Source.PLAYBACK)
        }
    }

    /**
     * Stops the speaker lane. Token release is [UplinkController]'s job and is not touched here — it
     * used to stop() the token itself, but a destroyed page loses that reference; ownership now lives
     * in exactly one place, the controller.
     */
    fun stopPlaybackLane() {
        UplinkController.stop(context, UplinkController.Source.PLAYBACK)
    }

    /** Opens one lane; a missing RECORD_AUDIO is requested first, then the lane (or its projection dialog) resumes. */
    fun startLane(source: UplinkController.Source) {
        lastSource = source
        prefs.lastUplinkSource = source.name
        if (!MicCapture.hasPermission(context)) {
            requestRecordPermissionFor(source.name)
            return
        }
        when (source) {
            UplinkController.Source.MIC ->
                UplinkController.start(
                    context,
                    source,
                    onNeedPermission = { requestRecordPermissionFor(UplinkController.Source.MIC.name) },
                )

            UplinkController.Source.PLAYBACK -> {
                // AudioPlaybackCapture is Android 10+ only. Below that, MediaProjection still exists
                // for screen capture — asking for that consent just to fail afterwards is a dead
                // permission prompt, so go straight to the controller, which reports "needs
                // Android 10" for the speaker lane without touching a projection token.
                if (!PlaybackCapture.isSupported()) {
                    UplinkController.start(
                        context,
                        source,
                        onNeedPermission = { requestRecordPermissionFor(UplinkController.Source.PLAYBACK.name) },
                    )
                } else if (projectionManager != null) {
                    // No token caching: re-authorize per session, else Android 14+ hands back a dead token.
                    waitingForProjection = true
                    projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
                } else {
                    UplinkController.start(context, source)
                }
            }
        }
    }

    /** Sends one lane only: stop the other, then start this one. */
    fun startOnly(source: UplinkController.Source) {
        when (source) {
            UplinkController.Source.MIC -> stopPlaybackLane()
            UplinkController.Source.PLAYBACK ->
                UplinkController.stop(context, UplinkController.Source.MIC)
        }
        startLane(source)
    }

    /** Sends both. The mic starts immediately; the speaker goes through the grant dialog — if denied, the mic keeps running, nothing wasted. */
    fun startBoth() {
        if (!MicCapture.hasPermission(context)) {
            requestRecordPermissionFor(BOTH_START)
            return
        }
        startLane(UplinkController.Source.MIC)
        startLane(UplinkController.Source.PLAYBACK)
    }

    fun stopAllLanes() {
        UplinkController.stop(context, UplinkController.Source.MIC)
        stopPlaybackLane()
    }

    SectionCard(
        title = context.getString(R.string.sending_card_title),
        checked = anyRunning,
        onCheckedChange = { on ->
            if (on) {
                // The floating ball panel can change the last source too; re-read the pref instead
                // of trusting the value captured when this card composed.
                lastSource = if (prefs.lastUplinkSource == UplinkController.Source.PLAYBACK.name) {
                    UplinkController.Source.PLAYBACK
                } else {
                    UplinkController.Source.MIC
                }
                startLane(lastSource)
            } else {
                stopAllLanes()
            }
        },
    ) {
        // Same layout as the receive card above: one chip row. Mic and speaker can be chosen singly or
        // as "send both" — mirroring the receive card's speaker+inject, so the two cards are symmetric.
        // Each chip is a toggle: lit = that lane runs, tap again to close (that lane stops; the other
        // is unaffected). The speaker lane needs AudioPlaybackCapture (Android 10+): on Android
        // 7-9 those two chips are greyed out with the reason spelled out below, instead of letting
        // the tap reach a lane that can never start.
        val speakerSupported = PlaybackCapture.isSupported()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceChip(
                text = context.getString(R.string.sending_lane_mic),
                selected = micLane.isRunning && !outLane.isRunning,
                onClick = {
                    if (micLane.isRunning && !outLane.isRunning) {
                        UplinkController.stop(context, UplinkController.Source.MIC)
                    } else {
                        startOnly(UplinkController.Source.MIC)
                    }
                },
            )
            ChoiceChip(
                text = context.getString(R.string.sending_lane_playback),
                selected = outLane.isRunning && !micLane.isRunning,
                enabled = speakerSupported,
                onClick = {
                    if (outLane.isRunning && !micLane.isRunning) {
                        stopPlaybackLane()
                    } else {
                        startOnly(UplinkController.Source.PLAYBACK)
                    }
                },
            )
            ChoiceChip(
                text = context.getString(R.string.sending_both),
                selected = micLane.isRunning && outLane.isRunning,
                enabled = speakerSupported,
                onClick = { if (micLane.isRunning && outLane.isRunning) stopAllLanes() else startBoth() },
            )
        }

        if (!speakerSupported) {
            Hint(
                text = context.getString(R.string.send_state_needs_q),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        val status = when {
            micLane.isRunning && outLane.isRunning ->
                context.getString(R.string.sending_state_both) to MaterialTheme.colorScheme.tertiary
            else -> laneStatus(context, micLane)
                ?: laneStatus(context, outLane)
                ?: (context.getString(R.string.sending_hint_parallel) to null)
        }
        Hint(
            text = status.first,
            color = status.second ?: MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** One lane's status text + whether to color it red. null = the lane is idle, nothing extra to say. */
@Composable
private fun laneStatus(
    context: Context,
    lane: UplinkController.Lane,
): Pair<String, androidx.compose.ui.graphics.Color?>? = when (lane.state) {
    UplinkController.State.RUNNING -> {
        val detail = when {
            lane.source == UplinkController.Source.PLAYBACK ->
                context.getString(R.string.sending_lane_playback_hint)
            lane.unprocessed -> context.getString(R.string.mic_source_raw)
            else -> context.getString(R.string.mic_source_recognition)
        }
        // Second line: device + queue delay. The device name shows headset-vs-builtin at a glance;
        // queue delay is the only latency metric the phone can measure itself (growth = piling up).
        val extras = buildList {
            lane.warning?.let { add(it) }
            lane.inputDevice?.let { add(it) }
            if (lane.channels > 0) {
                add(if (lane.channels == 1) context.getString(R.string.track_mono) else context.getString(R.string.channel_count, lane.channels))
            }
            if (lane.queuedMs > 0) {
                add(context.getString(R.string.send_state_queue, lane.queuedMs))
            }
        }
        val text = context.getString(
            R.string.send_state_running,
            formatBytes(lane.sentBytes),
            lane.droppedFrames,
        ) + "\n" + detail + (if (extras.isEmpty()) "" else "\n" + extras.joinToString(" · "))
        text to MaterialTheme.colorScheme.tertiary
    }
    UplinkController.State.STARTING ->
        context.getString(R.string.send_state_starting) to null
    UplinkController.State.NO_PERMISSION ->
        if (lane.detail == "projection") {
            context.getString(R.string.send_state_no_projection) to MaterialTheme.colorScheme.error
        } else {
            context.getString(R.string.send_state_no_permission) to MaterialTheme.colorScheme.error
        }
    UplinkController.State.BUSY -> {
        val text = when {
            lane.detail == "needs Android 10" -> R.string.send_state_needs_q
            lane.source == UplinkController.Source.PLAYBACK -> R.string.send_state_no_audio
            lane.detail == "channels" -> R.string.send_state_channels
            else -> R.string.send_state_busy
        }
        context.getString(text) to MaterialTheme.colorScheme.error
    }
    UplinkController.State.FAILED ->
        if (lane.detail == "projection_stopped") {
            context.getString(R.string.send_state_projection_stopped) to MaterialTheme.colorScheme.error
        } else {
            context.getString(R.string.send_state_error, lane.detail) to MaterialTheme.colorScheme.error
        }
    UplinkController.State.IDLE -> null
}

/**
 * A card with a master switch: title left, switch right, content below.
 *
 * Both the play and send cards use it, so their layout is naturally identical — exactly what the
 * user asked for.
 */
@Composable
private fun SectionCard(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    CardBox {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
        content()
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) {
        return "$bytes B"
    }
    val kb = bytes / 1024.0
    if (kb < 1024) {
        return String.format("%.1f KB", kb)
    }
    return String.format("%.1f MB", kb / 1024.0)
}
