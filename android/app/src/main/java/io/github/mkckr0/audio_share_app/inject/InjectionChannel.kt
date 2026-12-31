/*
 *    The three ways to obtain the shell identity, and the one thing they have in common.
 *
 *    Injection itself does not care where the shell came from. `adoptShellPermissionIdentity` only
 *    works in a process started by adbd, so every route ends with the same command —
 *
 *        am instrument --no-restart <pkg>/<pkg>.inject.InjectInstrumentation
 *
 *    — and the policy then registers in-process (see InjectInstrumentation). What differs is only how
 *    that shell is produced:
 *
 *      WIRELESS  Android's own wireless debugging. No extra app, no root; pair once with the 6-digit code.
 *      SHIZUKU   Shizuku's shell service (`Shizuku.newProcess`). Needs the Shizuku app running and
 *                this app authorised once; no dialog, no wireless debugging.
 *      ROOT      a local `su`. Works offline, but needs the phone rooted.
 *
 *    Audio latency is identical on all three: it is set by the AudioTrack buffer inside the process,
 *    not by how the shell identity arrived. Only the time to *establish* injection differs — root
 *    is instant, Shizuku about a second, wireless a few seconds while adbd is dialled.
 *
 *    `Shizuku.newProcess` is declared private in api 13.1.5 (reflection is the only way), so it
 *    is called through reflection and the returned process is drained on a background thread.
 */

package io.github.mkckr0.audio_share_app.inject

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import io.github.mkckr0.audio_share_app.R
import java.lang.reflect.Method
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Channel(val prefValue: String) {
    WIRELESS("wireless"),
    SHIZUKU("shizuku"),
    ROOT("root");

    companion object {
        fun from(value: String?): Channel = entries.firstOrNull { it.prefValue == value } ?: WIRELESS
    }
}

object InjectionChannel {

    private const val TAG = "InjectChannel"
    private const val SHIZUKU_REQUEST_CODE = 1001

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Hidden permissions only a shell holds. Shizuku grants them to a forked process, and
     * `adoptShellPermissionIdentity` with an explicit list means the policy registration succeeds
     * regardless of what the manifest declares.
     */
    val REQUIRED_PERMISSIONS = listOf(
        "android.permission.MODIFY_AUDIO_ROUTING",
        "android.permission.MODIFY_AUDIO_SETTINGS",
        "android.permission.MANAGE_AUDIO_POLICY",
        "android.permission.CAPTURE_AUDIO_OUTPUT",
        "android.permission.RECORD_AUDIO",
    )

    /**
     * `-w` is mandatory, not cosmetic. Without it `am` posts the start request and exits at once;
     * the system then tears the connection down before `UiAutomationConnection` has been bound, so
     * `Instrumentation.getUiAutomation()` returns null and the whole injection fails with
     * "failed to get UiAutomation". Verified on a real device: without `-w` it fails every time,
     * with `-w` the log shows `UiAutomation: Initialized for user 0` followed by `policy live`.
     *
     * The flip side is that `-w` blocks until the instrumentation finishes — and ours deliberately
     * never finishes while injection is live — so the caller must not wait on this command.
     */
    fun instrumentationCommand(packageName: String): String =
        "am instrument -w --no-restart $packageName/$packageName.inject.InjectInstrumentation"

    /**
     * The same command, detached from the shell that starts it.
     *
     * `-w` blocks for as long as the instrumentation runs, and ours runs for as long as injection is
     * live, so awaiting it would hang the caller (and, over wireless ADB, keep the shell open until
     * the app is killed). `setsid` + `nohup` detach it into its own session so closing the ADB shell
     * does not send SIGHUP; output is dropped because the instrumentation already logs to logcat
     * under the `ADInject` tag.
     */
    fun detachedInstrumentationCommand(packageName: String): String =
        "setsid nohup ${instrumentationCommand(packageName)} >/dev/null 2>&1 &"

    // --- availability ---------------------------------------------------------------------------

    fun isShizukuAvailable(): Boolean = runCatching {
        rikka.shizuku.Shizuku.pingBinder()
    }.getOrDefault(false)

    fun isShizukuGranted(): Boolean = runCatching {
        !rikka.shizuku.Shizuku.isPreV11() &&
            rikka.shizuku.Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** One call for the UI: is this route usable right now? Root is probed separately (it blocks). */
    fun availability(channel: Channel): Boolean = when (channel) {
        Channel.WIRELESS -> true
        Channel.SHIZUKU -> isShizukuAvailable() && isShizukuGranted()
        Channel.ROOT -> false // answered by the async probe in the screen
    }

    /** Cheap `su` probe: run `id` and look for uid=0, with a short timeout. */
    suspend fun isRootAvailable(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            // readText() blocks in a way withTimeout cannot interrupt — a Magisk/KernelSU prompt
            // would leave this probe pending forever, so a watchdog destroys the process instead
            // (destroy closes the pipe, which unblocks the read).
            val watchdog = Thread({
                runCatching { Thread.sleep(2_500) }
                runCatching { p.destroy() }
            }, "su-probe-timeout").apply { isDaemon = true; start() }
            val out = runCatching { p.inputStream.bufferedReader().readText() }.getOrDefault("")
            watchdog.interrupt()
            runCatching { p.waitFor() }
            out.contains("uid=0")
        }.getOrDefault(false)
    }

    // --- start ----------------------------------------------------------------------------------

    /**
     * `am instrument` cannot be started twice for the same process: the second one either gets a
     * null `UiAutomation` or makes the system throw inside `ProcessRecord.setActiveInstrumentation`.
     * Both were observed while testing, so overlapping starts are refused outright.
     */
    @Volatile
    private var starting = false

    suspend fun start(context: Context, channel: Channel): Result<Unit> = withContext(Dispatchers.IO) {
        InjectText.init(context)
        // WAITING is the normal steady state (the writer flips READY to WAITING as soon as its
        // queue is empty, i.e. whenever the PC is not streaming), and isAttached covers the window
        // before the writer first runs. Only checking READY let a second tap launch a second
        // `am instrument --no-restart` for the same process.
        if (InjectRuntime.state == InjectRuntime.State.READY ||
            InjectRuntime.state == InjectRuntime.State.WAITING ||
            InjectRuntime.isAttached
        ) {
            return@withContext Result.success(Unit)
        }
        if (starting) {
            return@withContext Result.failure(
                IllegalStateException(InjectText.get(R.string.inject_err_starting))
            )
        }
        starting = true
        try {
            runCatching {
                when (channel) {
                    Channel.WIRELESS -> startWireless(context)
                    Channel.SHIZUKU -> startShizuku(context)
                    Channel.ROOT -> startRoot(context)
                }
                awaitReady()
                Unit
            }.onFailure { t ->
                Log.w(TAG, "start($channel) failed: ${t.message}", t)
            }
        } finally {
            starting = false
        }
    }

    private suspend fun startWireless(context: Context) {
        // The pairing (port discovery + code) is a separate, user-driven step; here we only connect.
        val session = WirelessAdb.openSession(context).getOrElse {
            throw IllegalStateException(
                WirelessAdb.lastError ?: InjectText.get(R.string.inject_err_not_paired)
            )
        }
        try {
            // `-w` blocks until the instrumentation ends, which never happens while injection is
            // live, so it is detached on the device instead of awaited over this shell.
            val cmd = detachedInstrumentationCommand(context.packageName)
            Log.i(TAG, "wireless: $cmd")
            val result = session.shell(cmd)
            Log.i(TAG, "instrument launched exit=${result.exitCode} out=${result.output} err=${result.errorOutput}")
            if (result.exitCode != 0) {
                // e.g. `setsid`/`nohup` missing or the shell refused: say why instead of waiting
                // out the full awaitReady timeout with only a generic message.
                val detail = result.errorOutput.ifBlank { result.output }.trim()
                throw IllegalStateException(
                    InjectText.get(R.string.inject_err_wireless_exit, result.exitCode) +
                        if (detail.isEmpty()) "" else ": $detail"
                )
            }
        } finally {
            runCatching { session.close() }
        }
    }

    private suspend fun startShizuku(context: Context) {
        if (!isShizukuAvailable()) {
            throw IllegalStateException(InjectText.get(R.string.inject_err_shizuku_not_running))
        }
        if (!isShizukuGranted()) {
            // Request and wait for the answer on the Shizuku popup. The old code threw at once, so
            // the first tap could never succeed even after the user tapped "Allow" in the dialog
            // that had just appeared — a second tap was always required. The result listener ends
            // the wait immediately on both answers; polling is only a fallback for ROMs that drop
            // the callback.
            val answer = java.util.concurrent.atomic.AtomicInteger(Int.MIN_VALUE)
            val listener = rikka.shizuku.Shizuku.OnRequestPermissionResultListener { code, grant ->
                if (code == SHIZUKU_REQUEST_CODE) answer.set(grant)
            }
            runCatching { rikka.shizuku.Shizuku.addRequestPermissionResultListener(listener) }
            try {
                runCatching { rikka.shizuku.Shizuku.requestPermission(SHIZUKU_REQUEST_CODE) }
                var waited = 0
                while (waited < 30_000 && answer.get() == Int.MIN_VALUE &&
                    !isShizukuGranted() && isShizukuAvailable()
                ) {
                    delay(100)
                    waited += 100
                }
            } finally {
                runCatching { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(listener) }
            }
            if (!isShizukuGranted()) {
                throw IllegalStateException(InjectText.get(R.string.inject_err_shizuku_not_granted))
            }
        }
        val cmd = detachedInstrumentationCommand(context.packageName)
        Log.i(TAG, "shizuku: $cmd")
        val process = newShellProcess(arrayOf("sh", "-c", cmd))
        io.launch {
            runCatching {
                val out = process.inputStream.bufferedReader().readText()
                val code = runCatching { process.waitFor() }.getOrDefault(-1)
                Log.i(TAG, "shizuku instrument exit=$code out=$out")
            }.onFailure { Log.w(TAG, "shizuku drain failed: $it") }
        }
    }

    private fun startRoot(context: Context) {
        val cmd = detachedInstrumentationCommand(context.packageName)
        // `su 2000` keeps the uid adbd would give us — some ROMs only let shell talk to the audio
        // service. Magisk and KernelSU both accept `su <user> -c <cmd>` (AOSP's su does not parse
        // options, but it also refuses callers that are neither root nor shell, so an app can never
        // reach it). If the uid switch is refused, a plain root shell is just as good: both
        // ActivityManagerService.startInstrumentation and the shell-permission delegate check
        // accept ROOT_UID as well as SHELL_UID.
        val attempts = arrayOf(
            arrayOf("su", "2000", "-c", cmd),
            arrayOf("su", "-c", cmd),
        )
        var lastError = InjectText.get(R.string.inject_err_su_unavailable)
        for (attempt in attempts) {
            Log.i(TAG, "root: ${attempt.joinToString(" ")}")
            val process = try {
                ProcessBuilder(*attempt).redirectErrorStream(true).start()
            } catch (t: Throwable) {
                // ProcessBuilder only throws when su cannot be executed at all (no binary,
                // permission denied); a refusal by su itself arrives as an exit code below.
                lastError = InjectText.get(
                    R.string.inject_err_root_exec_failed,
                    attempt[0],
                    t.message ?: t.javaClass.simpleName,
                )
                continue
            }
            // The instrumentation is backgrounded, so su exits as soon as the shell has spawned
            // it. Waiting for that exit is what makes the fallback reachable — the old code only
            // fell back when start() threw, which never happens when su runs and refuses the uid.
            // A permission prompt is different: su stays alive, so it is left running.
            val out = StringBuilder()
            val drain = Thread({
                runCatching {
                    process.inputStream.bufferedReader().forEachLine { line ->
                        synchronized(out) { out.appendLine(line) }
                    }
                }
            }, "su-drain").apply { isDaemon = true; start() }
            val exit = intArrayOf(Int.MIN_VALUE)
            val waiter = Thread({
                exit[0] = runCatching { process.waitFor() }.getOrDefault(-1)
            }, "su-wait").apply { isDaemon = true; start() }
            // A Magisk/KernelSU "Grant superuser?" prompt keeps `su` alive until answered. Wait up
            // to 15 s for that answer: the old 3 s give-up returned long before awaitReady's own
            // 15 s timeout, so a slow tap on the prompt produced a failure message while injection
            // actually started afterwards. If su is still alive, leave it; awaitReady keeps
            // waiting for the instrumentation. If it exited non-zero after being alive for a while,
            // the prompt was denied — do not try the second form (it would prompt all over again).
            val startedAt = System.nanoTime()
            waiter.join(15_000)
            val aliveMs = (System.nanoTime() - startedAt) / 1_000_000
            if (exit[0] == Int.MIN_VALUE) {
                Log.i(TAG, "root: su still alive after 15 s; leaving it to finish (permission prompt?)")
                return
            }
            drain.join(500)
            val text = synchronized(out) { out.toString().trim() }
            if (text.isNotEmpty()) Log.i(TAG, "root: su output: $text")
            if (exit[0] == 0) return
            lastError = text.ifBlank { InjectText.get(R.string.inject_err_root_exit_code, exit[0]) }
            if (aliveMs >= 2_000) {
                Log.w(TAG, "root: su exited ${exit[0]} after ${aliveMs} ms (prompt denied?): $lastError")
                throw IllegalStateException(InjectText.get(R.string.inject_err_root_failed, lastError))
            }
            Log.w(TAG, "root: ${attempt.joinToString(" ")} failed ($lastError); trying the next form")
        }
        throw IllegalStateException(InjectText.get(R.string.inject_err_root_failed, lastError))
    }

    /**
     * `Shizuku.newProcess` is private in api 13.1.5. Reflecting it is the documented workaround
     * (the standard approach); the class lives in our APK, so hidden-API rules do not apply.
     */
    private fun newShellProcess(command: Array<String>): Process {
        val cls: Class<*> = Class.forName("rikka.shizuku.Shizuku")
        val m: Method = cls.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        )
        m.isAccessible = true
        val any = m.invoke(null, command, null, null)
            ?: throw IllegalStateException(InjectText.get(R.string.inject_err_shizuku_null))
        return any as? Process
            ?: throw IllegalStateException(
                InjectText.get(R.string.inject_err_shizuku_type, any.javaClass.name)
            )
    }

    /**
     * Waits for the in-process registration, which is the only trustworthy success signal.
     *
     * `WAITING` counts as success. `InjectRuntime.attach()` publishes `READY`, but the writer thread
     * immediately flips it to `WAITING` when its queue is empty — which it always is at that point,
     * because the PC is not streaming yet. Waiting only for `READY` therefore reported a timeout on
     * every start even though the device log showed `policy live` 100 ms earlier.
     */
    private suspend fun awaitReady() {
        var waited = 0
        while (waited < 15_000) {
            when (InjectRuntime.state) {
                InjectRuntime.State.READY,
                InjectRuntime.State.WAITING -> return

                InjectRuntime.State.ERROR -> throw IllegalStateException(
                    InjectRuntime.detail.ifBlank { InjectText.get(R.string.inject_err_start_failed) }
                )

                else -> Unit
            }
            delay(200)
            waited += 200
        }
        throw IllegalStateException(InjectText.get(R.string.inject_err_timeout))
    }
}
