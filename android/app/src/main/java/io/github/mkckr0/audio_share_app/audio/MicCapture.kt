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

package io.github.mkckr0.audio_share_app.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log

/**
 * Opens the phone's microphone for the uplink, with as little processing as the device allows.
 *
 * Two things here are not obvious:
 *
 *  - Source: `MIC` applies AEC and noise suppression, `VOICE_COMMUNICATION` adds the whole call
 *    chain. The only honest "no processing" options are `UNPROCESSED` (truly raw; availability must
 *    be asked via `PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED`) and `VOICE_RECOGNITION` (no AGC/NR).
 *
 *  - Mono fallback: `CHANNEL_IN_MONO` is not accepted on every device or input route. On failure we
 *    retry with stereo and report the channel count actually obtained — reading stereo as mono
 *    plays the stream at double speed.
 */
object MicCapture {

    private const val TAG = "MicCapture"

    const val SAMPLE_RATE = 48_000

    enum class Source(val raw: Boolean) {
        /** Truly raw: no device denoising, no AGC. */
        UNPROCESSED(true),

        /** Documented as having no AGC and no noise suppression, but not strictly raw. */
        VOICE_RECOGNITION(false)
    }

    /**
     * Which microphone. The system default order (AOSP `Engine::getDeviceForInputSource`) prefers a
     * plugged-in headset over the builtin mic, and `setPreferredDevice` only affects our own
     * `AudioRecord` — other apps are untouchable (platform limit), hence the manual choice.
     */
    enum class Input {
        /** Follow the system (default order above). */
        AUTO,
        /** Force the phone's builtin microphone. */
        BUILTIN,
        /** Force a headset / external mic (wired or USB; Bluetooth SCO is not supported). */
        HEADSET,
    }

    /** Capture channels. AUTO matches the old behavior: try mono first, fall back to stereo. */
    enum class ChannelMode { AUTO, MONO, STEREO }

    fun parseInput(name: String?): Input =
        runCatching { Input.valueOf(name ?: "AUTO") }.getOrDefault(Input.AUTO)

    fun parseChannels(name: String?): ChannelMode =
        runCatching { ChannelMode.valueOf(name ?: "AUTO") }.getOrDefault(ChannelMode.AUTO)

    /** Channel count actually obtained on the last successful open: 1 or 2. Default mono. */
    @Volatile
    var actualChannels: Int = 1
        private set

    /** Input device actually routed to last time, for display. null = system did not report. */
    @Volatile
    var actualDevice: String? = null
        private set

    /** String resource for a requested-but-missing device (headset unplugged etc.), for display. */
    @Volatile
    var deviceWarningRes: Int? = null
        private set

    /** True when the last routing read-back found the uplink record on the injection mix (echo). */
    @Volatile
    var routedToMix: Boolean = false
        private set

    /** Reason for the last failure, for display. null when open succeeded. */
    @Volatile
    var lastError: String? = null
        private set

    /**
     * Application context from [open]: `readRoutedDevice()` runs on the sender thread with only the
     * `AudioRecord` in hand, yet device names need string resources, so keep one here.
     */
    @Volatile
    private var appContext: Context? = null

    /**
     * The current uplink AudioRecord and the user's input choice. While injecting it must be pinned
     * to a real input device — on Android 12/13 EXCLUDE_UID pulls in every other uid instead of
     * excluding us (see Injector), so only explicit routing bypasses the mix; `setPreferredDevice`
     * also works on an already-active record.
     */
    @Volatile
    private var activeRecord: AudioRecord? = null

    @Volatile
    private var activeInput: Input = Input.AUTO

    /** Whether the current source is truly raw capture. */
    @Volatile
    var source: Source = Source.VOICE_RECOGNITION
        private set

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Picks the capture source. Only the string "true" from `getProperty` counts as supported.
     */
    fun pickSource(context: Context): Source {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val supported = am?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        // Never blindly use UNPROCESSED while injecting: the two recordings can share one input and
        // ours gets muted or fed the injected mix (observed on vivo).
        // So while injecting, avoid whichever source the target is using (avoidSharedInput).
        val injecting = io.github.mkckr0.audio_share_app.inject.InjectRuntime.isAttached
        val targets = io.github.mkckr0.audio_share_app.inject.Injector.currentTargetUids()
        val picked: Source = if (injecting) {
            avoidSharedInput(context, targets) ?: Source.VOICE_RECOGNITION
        } else if (supported) {
            Source.UNPROCESSED
        } else {
            Source.VOICE_RECOGNITION
        }
        source = picked
        Log.i(TAG, "source=$picked (unprocessed supported=$supported, injecting=$injecting)")
        return picked
    }

    /**
     * Pick a recording source different from the target's, to avoid a shared input stream: APM lets
     * recordings with the same source share one input, whoever opens last wins — measured on vivo
     * as us being muted or recording our own injected output. Prefer UNPROCESSED (when supported),
     * then VOICE_RECOGNITION; null means sharing is unavoidable, surface it honestly.
     */
    fun avoidSharedInput(context: Context, uids: Set<Int>): Source? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val unprocessedOk =
            am?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        if (unprocessedOk &&
            !targetUsesSource(context, uids, MediaRecorder.AudioSource.UNPROCESSED)
        ) {
            Log.i(TAG, "our recorder uses UNPROCESSED (no shared input with the target)")
            return Source.UNPROCESSED
        }
        // Safe when the target is not using VOICE_RECOGNITION.
        if (!targetUsesSource(context, uids, MediaRecorder.AudioSource.VOICE_RECOGNITION)) {
            return Source.VOICE_RECOGNITION
        }
        // Both taken: sharing the input is the only option left — report it, do not pretend it works.
        Log.w(TAG, "target occupies both UNPROCESSED and VOICE_RECOGNITION; the input will be shared")
        return null
    }

    /** Whether the target app (or an unknown-uid third party) is recording with [source]. */
    private fun targetUsesSource(context: Context, uids: Set<Int>, source: Int): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val configs = runCatching { am.activeRecordingConfigurations }.getOrNull() ?: return false
        if (configs.isEmpty()) {
            return false
        }
        val getUid = runCatching {
            android.media.AudioRecordingConfiguration::class.java.getMethod("getClientUid")
        }.getOrNull() ?: return false
        return configs.any { cfg ->
            if (cfg.clientAudioSource != source) {
                return@any false
            }
            val uid = runCatching { getUid.invoke(cfg) as? Int }.getOrNull() ?: -1
            // Exclude our own recording, or it would count as "target occupied".
            if (uid == android.os.Process.myUid()) {
                return@any false
            }
            // Hidden uid (-1): assume it may be the target — switching sources is the safe side.
            uid <= 0 || uids.isEmpty() || uid in uids
        }
    }

    /**
     * Lists usable input devices for the settings page. `GET_DEVICES_INPUTS` should already contain
     * only inputs, but some ROMs mix in sinks, so filter by `isSource` again.
     */
    fun inputDevices(context: Context): List<android.media.AudioDeviceInfo> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return emptyList()
        return runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS).toList() }
            .getOrDefault(emptyList())
            .filter { it.isSource }
    }

    /**
     * Human-readable device name for the UI; all type names come from string resources.
     * `TYPE_WIRED_HEADPHONES` is an API 26 constant: inlined at compile time so comparing it on
     * minSdk 24 is safe, but it means headphones without a mic.
     */
    fun describe(context: Context, device: android.media.AudioDeviceInfo?): String? {
        device ?: return null
        val type = when (device.type) {
            android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC ->
                context.getString(io.github.mkckr0.audio_share_app.R.string.mic_dev_builtin)
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ->
                context.getString(io.github.mkckr0.audio_share_app.R.string.mic_dev_wired_headset)
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET ->
                context.getString(io.github.mkckr0.audio_share_app.R.string.mic_dev_usb_headset)
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE ->
                context.getString(io.github.mkckr0.audio_share_app.R.string.mic_dev_usb)
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ->
                context.getString(io.github.mkckr0.audio_share_app.R.string.mic_dev_bluetooth_sco)
            else -> context.getString(io.github.mkckr0.audio_share_app.R.string.mic_dev_other, device.type)
        }
        val name = runCatching { device.productName?.toString() }.getOrNull()
        return if (name.isNullOrBlank() || name == type) {
            type
        } else {
            context.getString(io.github.mkckr0.audio_share_app.R.string.mic_dev_with_name, type, name)
        }
    }

    /**
     * Picks an input device per the user's choice; null = not found (the caller falls back to the
     * system default rather than failing — the user keeps sound either way). `TYPE_USB_HEADSET` is
     * marked API 26 but is a `static final int`, inlined at compile time, so comparing it on
     * minSdk 24/25 triggers no field lookup.
     */
    @SuppressLint("InlinedApi")
    private fun pickDevice(context: Context, input: Input): android.media.AudioDeviceInfo? {
        if (input == Input.AUTO) {
            return null
        }
        val all = inputDevices(context)
        // Some ROMs report mic headsets only as WIRED_HEADPHONES, so accept both types.
        // Bluetooth SCO is deliberately NOT offered: using it needs SCO activation
        // (setCommunicationDevice/startBluetoothSco) plus BLUETOOTH_CONNECT/MODIFY_AUDIO_SETTINGS,
        // which this app does not implement — a SCO entry would only fall back to the built-in mic
        // silently. A2DP is output-only and has no microphone.
        val headsets = all.filter {
            it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        }
        return when (input) {
            Input.HEADSET -> headsets.firstOrNull()
            Input.BUILTIN -> all.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC }
            Input.AUTO -> null
        }
    }

    /**
     * Opens the microphone at 48 kHz / 16-bit; channels follow [channelMode], AUTO tries mono then
     * stereo.
     *
     * @return null on failure with the reason in [lastError]; never throws to the caller.
     */
    @SuppressLint("MissingPermission")
    fun open(
        context: Context,
        input: Input = Input.AUTO,
        channelMode: ChannelMode = ChannelMode.AUTO,
    ): AudioRecord? {
        lastError = null
        deviceWarningRes = null
        actualDevice = null
        routedToMix = false
        appContext = context.applicationContext

        if (!hasPermission(context)) {
            lastError = "permission"
            return null
        }

        val picked = pickSource(context)
        val audioSource = when (picked) {
            Source.UNPROCESSED -> MediaRecorder.AudioSource.UNPROCESSED
            Source.VOICE_RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        }

        val wanted = pickDevice(context, input)
        if (input != Input.AUTO && wanted == null) {
            // Requested device missing (headset unplugged etc.): warn and keep recording on the
            // system default rather than failing the whole uplink.
            deviceWarningRes = when (input) {
                Input.HEADSET -> io.github.mkckr0.audio_share_app.R.string.mic_input_no_headset
                Input.BUILTIN -> io.github.mkckr0.audio_share_app.R.string.mic_input_no_builtin
                Input.AUTO -> null
            }
            Log.w(TAG, "requested $input but no matching device; falling back to default")
        }

        // Mono is the protocol default (half the bandwidth). Only AUTO falls back; an explicit
        // choice gets only that mode, so STEREO never silently becomes mono.
        val candidates = when (channelMode) {
            ChannelMode.AUTO -> intArrayOf(1, 2)
            ChannelMode.MONO -> intArrayOf(1)
            ChannelMode.STEREO -> intArrayOf(2)
        }

        for (channels in candidates) {
            val channelMask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
            val minBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBytes <= 0) {
                Log.w(TAG, "getMinBufferSize failed for $channels ch: $minBytes")
                continue
            }

            val record = try {
                AudioRecord.Builder()
                    .setAudioSource(audioSource)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    // Exactly the minimum. Any extra is added latency, and this path exists to be
                    // as immediate as the platform allows.
                    .setBufferSizeInBytes(minBytes)
                    .build()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord.Builder($channels ch) threw: ${t.javaClass.simpleName}: ${t.message}")
                continue
            }

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                // Not initialised: there is nothing to release that would not throw in turn.
                Log.w(TAG, "AudioRecord not initialised ($channels ch), state=${record.state}")
                runCatching { record.release() }
                continue
            }

            if (wanted != null) {
                // The return value only means the request was accepted, not that routing changed;
                // readRoutedDevice() reads back what actually happened.
                val accepted = runCatching { record.setPreferredDevice(wanted) }.getOrDefault(false)
                Log.i(TAG, "setPreferredDevice accepted=$accepted type=${wanted.type}")
            }

            actualChannels = channels
            onRecordOpened(record, input)
            Log.i(TAG, "opened: $channels ch, source=$picked, min buffer=$minBytes")
            return record
        }

        // A rejected explicit channel count is not "mic busy" but an unsupported channel config;
        // reporting it separately lets the UI offer an actionable fix (switch to auto).
        lastError = when {
            !hasPermission(context) -> "permission"
            channelMode != ChannelMode.AUTO -> "channels"
            else -> "unavailable"
        }
        Log.w(TAG, "no usable microphone configuration ($lastError)")
        return null
    }

    /**
     * Registers the recording after [open] succeeds; pins it immediately if injecting, so the first
     * recording never lands on the injection channel.
     */
    fun onRecordOpened(record: AudioRecord, input: Input) {
        activeRecord = record
        activeInput = input
        if (io.github.mkckr0.audio_share_app.inject.InjectRuntime.isAttached) {
            pinAwayFromMix(record, input)
        }
    }

    /** Call before release. Clears only our own record; the playback-capture record is unaffected. */
    fun onRecordReleased(record: AudioRecord) {
        if (activeRecord === record) {
            activeRecord = null
        }
    }

    /**
     * Moves the running uplink recording out of the injection mix while injecting. On Android 12/13
     * this is the only way to exclude ourselves (the mix rule is OR there, EXCLUDE_UID backfires);
     * on 14+ re-pinning is a harmless no-op.
     */
    fun pinActiveIfInjected() {
        if (!io.github.mkckr0.audio_share_app.inject.InjectRuntime.isAttached) {
            return
        }
        val record = activeRecord ?: return
        pinAwayFromMix(record, activeInput)
    }

    private fun pinAwayFromMix(record: AudioRecord, input: Input) {
        val ctx = appContext ?: return
        // Explicit choice first; on AUTO keep the record's real input, then fall back in AOSP's
        // default order. Sinks are filtered out — some ROMs report headsets as WIRED_HEADPHONES.
        val target = listOfNotNull(
            pickDevice(ctx, input),
            realInputOf(record),
            autoInput(ctx),
        ).firstOrNull { it.isSource } ?: return
        // The return value only means the request was accepted; readRoutedDevice() reads the real routing.
        val accepted = runCatching { record.setPreferredDevice(target) }.getOrDefault(false)
        Log.i(
            TAG,
            "pin away from injection: type=${target.type} name=${target.productName} " +
                "accepted=$accepted input=$input"
        )
    }

    /** The open record's real input; null when it landed on the injection channel (REMOTE_SUBMIX). */
    private fun realInputOf(record: AudioRecord): android.media.AudioDeviceInfo? =
        runCatching { record.routedDevice }.getOrNull()?.takeIf {
            it.isSource && it.type != android.media.AudioDeviceInfo.TYPE_REMOTE_SUBMIX
        }

    /**
     * AUTO fallback order, AOSP `Engine::getDeviceForInputSource` priority for MIC: wired headset →
     * USB headset → USB device → BLE headset → builtin mic. Bluetooth SCO is excluded: it only
     * becomes the default input for call scenarios, not for VOICE_RECOGNITION / UNPROCESSED.
     */
    private fun autoInput(context: Context): android.media.AudioDeviceInfo? {
        val all = inputDevices(context)
        val order = intArrayOf(
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
            android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
            android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC,
        )
        for (type in order) {
            all.firstOrNull { it.type == type }?.let { return it }
        }
        return null
    }

    /**
     * Reads back the real routing after recording starts: `setPreferredDevice` is only a request,
     * and only `getRoutedDevice()` reflects the device actually in use.
     *
     * While injecting, a record that somehow landed on the injection mix (REMOTE_SUBMIX) — possible
     * on Android 12/13, where the mix rule is OR'ed and `EXCLUDE_UID` cannot exclude us — would
     * send the PC's own audio back to the PC. Re-pin to a real input once and log the outcome.
     */
    @SuppressLint("InlinedApi")
    fun readRoutedDevice(record: AudioRecord) {
        val ctx = appContext ?: return
        var dev = runCatching { record.routedDevice }.getOrNull()
        if (io.github.mkckr0.audio_share_app.inject.InjectRuntime.isAttached &&
            dev?.type == android.media.AudioDeviceInfo.TYPE_REMOTE_SUBMIX
        ) {
            Log.w(TAG, "uplink recorder is on the injection mix; re-pinning to a real input")
            pinAwayFromMix(record, activeInput)
            runCatching { Thread.sleep(120) }
            dev = runCatching { record.routedDevice }.getOrNull()
            if (dev?.type == android.media.AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
                Log.w(TAG, "uplink recorder still on the injection mix after re-pin (echo possible)")
            }
        }
        routedToMix = dev?.type == android.media.AudioDeviceInfo.TYPE_REMOTE_SUBMIX
        actualDevice = runCatching { describe(ctx, dev) }.getOrNull()
        Log.i(TAG, "routed device=${actualDevice ?: "unknown"} mix=$routedToMix")
    }
}
