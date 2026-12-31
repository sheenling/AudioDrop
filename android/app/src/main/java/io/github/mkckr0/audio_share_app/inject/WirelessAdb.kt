/*
 *    Wireless debugging, with the port discovered *before* the code is asked for — that ordering is
 *    the whole point: the pairing server only listens while the "Pair device with pairing code"
 *    dialog is open, so asking for the code first races a port that may not exist yet (the earlier
 *    attempt failed with ECONNREFUSED no matter how many retries). Flow, as in VirtuMic's
 *    notification ("Port 36897 found. Enter Wi-Fi pairing code:"):
 *        1. discover `_adb-tls-pairing._tcp`   → we now know host:port
 *        2. show the six-digit prompt (the UI does this, using [findPairingEndpoint]'s result)
 *        3. Kadb.pair(host, port, code)
 *        4. discover `_adb-tls-connect._tcp`   → shell endpoint
 *        5. adb auth with the persisted RSA identity
 *    Trap: `Kadb.create(host, port)` only *stores* the address — the socket opens lazily, so
 *    `connectionCheck()` returns false right after `create()` and a "create then check" loop rejects
 *    every port; the only honest probe is running a command (`echo`). The mDNS LAN address is what
 *    adbd advertises and is dialed first; loopback is only a fallback (the TLS listener does not
 *    answer on it on every ROM). Step 4 re-runs on every connect because adbd moves the port on
 *    each wireless-debugging toggle and right after pairing — keep *all* discovered ports and dial
 *    them in turn, LAN address first.
 */

package io.github.mkckr0.audio_share_app.inject

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.flyfishxu.kadb.Kadb
import io.github.mkckr0.audio_share_app.R
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.shell.AdbShellResponse
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object WirelessAdb {

    private const val TAG = "ADBWireless"
    private const val CERT_FILE = "adb_cert.pem"
    private const val KEY_FILE = "adb_key.pem"

    const val PAIRING = "_adb-tls-pairing._tcp"
    const val CONNECT = "_adb-tls-connect._tcp"

    private const val CONNECT_TIMEOUT_MS = 4000
    private const val SOCKET_TIMEOUT_MS = 5000

    /** adbd's TLS listener answers on loopback on most ROMs; the advertised LAN address is primary. */
    const val LOOPBACK = "127.0.0.1"

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var paired: Boolean = false
        private set

    /** Last port that answered, tried first next time. */
    @Volatile
    private var lastConnectPort: Int? = null

    /**
     * `NsdManager` allows only one discovery listener per service type per process. Pairing stops its
     * listener and `openSession` starts another one immediately; without this lock the second
     * `discoverServices` throws `IllegalArgumentException` ("listener already in use"), which used to
     * be swallowed as "no adbd port found". The device logs showed exactly that: `DISCOVER_SERVICES`
     * followed 24 ms later by `STOP_DISCOVERY`.
     */
    private val discoveryLock = Mutex()

    fun resetError() {
        lastError = null
    }

    data class Endpoint(val port: Int, val host: String?)

    // --- step 1: find the pairing endpoint -----------------------------------------------------

    /**
     * Discovers the pairing server. Call this *while the dialog with the 6-digit code is open* —
     * that is when adbd listens on `_adb-tls-pairing`. Returns null if nothing advertised in time.
     */
    suspend fun findPairingEndpoint(context: Context, timeoutMs: Long = 10_000): Endpoint? =
        discoverAll(context, PAIRING, timeoutMs, max = 1).firstOrNull()

    // --- step 3: pair with the code the user typed ---------------------------------------------

    suspend fun pair(context: Context, endpoint: Endpoint, code: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            InjectText.init(context)
            lastError = null
            val outcome = runCatching {
                ensureIdentity(context)
                val first = attemptPair(endpoint, code)
                if (first.isSuccess) {
                    first
                } else {
                    // The dialog may have rotated its port while the user typed. adbd re-advertises
                    // the pairing service, so one fresh lookup before giving up turns most
                    // "rejected" cases into a success — and costs nothing when the port was fine.
                    Log.w(TAG, "pair on ${endpoint.port} failed; re-discovering")
                    val fresh = findPairingEndpoint(context, 6000)?.takeIf { it.port != endpoint.port }
                    if (fresh != null) {
                        Log.i(TAG, "pairing port moved: ${endpoint.port} → ${fresh.port}")
                        val second = attemptPair(fresh, code)
                        if (second.isSuccess) second else first
                    } else {
                        first
                    }
                }
            }
            outcome.getOrElse { t ->
                lastError = describe(t)
                Log.w(TAG, "pair failed: $lastError", t)
                return@withContext Result.failure(t)
            }.also { result ->
                if (result.isFailure) {
                    lastError = describe(result.exceptionOrNull()!!)
                    Log.w(TAG, "pair failed: $lastError", result.exceptionOrNull()!!)
                }
            }
        }

    private suspend fun attemptPair(endpoint: Endpoint, code: String): Result<Unit> {
        // LAN address first — that is what adbd advertises and what VirtuMic dials. Loopback is a
        // fallback only: the pairing server does not listen on 127.0.0.1 on every ROM.
        val hosts = listOfNotNull(endpoint.host?.takeIf { it.isNotBlank() }, LOOPBACK).distinct()
        var last: Throwable? = null
        for (host in hosts) {
            val r = runCatching { Kadb.pair(host, endpoint.port, code, "AudioDrop") }
            if (r.isSuccess) {
                paired = true
                lastConnectPort = null // adbd restarts its listener after pairing
                Log.i(TAG, "paired via $host:${endpoint.port}")
                return Result.success(Unit)
            }
            last = r.exceptionOrNull()
            Log.w(TAG, "pair $host:${endpoint.port} failed: ${describe(last!!)}")
        }
        return Result.failure(last ?: IllegalStateException("pairing failed"))
    }

    // --- step 4+5: connect and run a shell command ---------------------------------------------

    /**
     * Opens a shell session on an existing pairing. Null when adbd refuses every endpoint.
     *
     * `Kadb.create` does not touch the network, so every candidate is probed with a real command;
     * that is the only way to tell "adbd answered" from "the object was constructed".
     */
    suspend fun openSession(context: Context): Result<Kadb> = withContext(Dispatchers.IO) {
        InjectText.init(context)
        lastError = null
        runCatching {
            ensureIdentity(context)
            if (!wirelessDebuggingEnabled(context)) {
                throw IllegalStateException(InjectText.get(R.string.wireless_err_disabled))
            }
            // Right after a pairing adbd tears its listener down and re-binds on a new port, so the
            // first round can legitimately find nothing. Give it two rounds ~1 s apart; each round
            // also re-runs mDNS, which is what picks the new port up.
            repeat(2) { attempt ->
                val candidates = LinkedHashSet<Pair<String, Int>>()

                var endpoints = findAllConnectEndpoints(context, 6000)
                if (endpoints.isEmpty()) {
                    delay(700)
                    endpoints = findAllConnectEndpoints(context, 6000)
                }
                for (ep in endpoints) {
                    ep.host?.takeIf { it.isNotBlank() }?.let { h -> candidates += h to ep.port }
                }
                // Loopback is a fallback only: some ROMs only advertise the Wi-Fi address.
                for (ep in endpoints) {
                    candidates += LOOPBACK to ep.port
                }

                // mDNS is not the only source of truth. adbd publishes its TLS port in
                // `service.adb.tls.port`, and reading it directly needs no NsdManager at all — which
                // matters on emulators and on ROMs where discovery is flaky. The device this was
                // debugged on answered on that port while mDNS returned nothing.
                val propPort = readTlsPort()
                if (propPort > 0) {
                    localAddresses().forEach { h -> candidates += h to propPort }
                    candidates += LOOPBACK to propPort
                }

                lastConnectPort?.let { candidates += LOOPBACK to it }

                var last: Throwable? = null
                for ((host, port) in candidates) {
                    val kadb = Kadb.create(host, port, CONNECT_TIMEOUT_MS, SOCKET_TIMEOUT_MS)
                    val probe = runCatching { kadb.shell("echo audiodrop") }
                    val answered = probe.getOrNull()?.output?.contains("audiodrop") == true
                    if (answered) {
                        lastConnectPort = port
                        Log.i(TAG, "connected via $host:$port")
                        return@withContext Result.success(kadb)
                    }
                    last = probe.exceptionOrNull() ?: IllegalStateException(
                        InjectText.get(R.string.wireless_err_no_response, host, port)
                    )
                    runCatching { kadb.close() }
                    Log.w(TAG, "connect $host:$port failed: ${describe(last!!)}")
                }
                if (attempt == 0) {
                    Log.i(TAG, "no endpoint answered yet; retrying after adbd rebinds")
                    delay(1200)
                } else {
                    throw last ?: IllegalStateException(InjectText.get(R.string.wireless_err_no_port))
                }
            }
            throw IllegalStateException(InjectText.get(R.string.wireless_err_no_port))
        }.onFailure {
            lastError = describe(it)
            Log.w(TAG, "openSession failed: $lastError", it)
        }
    }

    suspend fun shell(kadb: Kadb, command: String): AdbShellResponse = withContext(Dispatchers.IO) {
        kadb.shell(command)
    }

    // --- identity ------------------------------------------------------------------------------

    fun ensureIdentity(context: Context): Unit = synchronized(this) {
        val dir = File(context.filesDir, "adb").apply { mkdirs() }
        val certFile = File(dir, CERT_FILE)
        val keyFile = File(dir, KEY_FILE)
        if (certFile.length() > 0 && keyFile.length() > 0) {
            val restored = runCatching {
                KadbCert.set(certFile.readBytes(), keyFile.readBytes())
                KadbCert.get()
            }
            if (restored.isSuccess) {
                return@synchronized
            }
            // KadbCert.set() validates the certificate and throws once it has expired. The bytes stay
            // in the static fields, so KadbCert.get() would hand the expired pair straight back —
            // only generating a new key pair clears them.
            Log.w(TAG, "stored identity unusable (${describe(restored.exceptionOrNull()!!)}); regenerating")
            certFile.delete()
            keyFile.delete()
        }
        val (cert, key) = generateIdentity()
        certFile.writeBytes(cert)
        keyFile.writeBytes(key)
        Log.i(TAG, "generated adb identity")
    }

    private fun generateIdentity(): Pair<ByteArray, ByteArray> {
        // `CertUtils` is Kotlin-`internal` in kadb, so it cannot be called by name. `KadbCert.get()`
        // (public, with defaults) generates a fresh key pair only when its two static fields are
        // empty — and after an expired `set()` they still hold the old bytes. Clearing them through
        // reflection is therefore the only public way to force a regeneration.
        runCatching {
            val cls = Class.forName("com.flyfishxu.kadb.cert.KadbCert")
            cls.getDeclaredField("cert").apply { isAccessible = true }.set(null, ByteArray(0))
            cls.getDeclaredField("key").apply { isAccessible = true }.set(null, ByteArray(0))
        }.onFailure { Log.w(TAG, "reset of KadbCert failed: ${describe(it)}") }
        return KadbCert.get()
    }

    fun forgetIdentity(context: Context) {
        synchronized(this) {
            val dir = File(context.filesDir, "adb")
            File(dir, CERT_FILE).delete()
            File(dir, KEY_FILE).delete()
            paired = false
            lastConnectPort = null
            Log.i(TAG, "saved adb identity removed")
        }
    }

    fun describe(t: Throwable): String = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    /**
     * Best-effort check of the system's wireless-debugging switch (`adb_wifi_enabled`, the key the
     * Settings app uses; there is no public API). Absent or unreadable counts as enabled so an
     * unknown ROM never blocks a working connection. When it is explicitly off, discovery would
     * otherwise spin for up to ~80 s before failing — fail fast instead.
     */
    private fun wirelessDebuggingEnabled(context: Context): Boolean = runCatching {
        val raw = android.provider.Settings.Global.getString(
            context.contentResolver, "adb_wifi_enabled"
        )
        raw == null || raw != "0"
    }.getOrDefault(true)

    // --- port sources that do not need NsdManager ----------------------------------------------

    /**
     * adbd writes its wireless-debugging TLS port into `service.adb.tls.port`. `System.getProperty`
     * does not see it, and there is no public API, so `getprop` is read the way every ADB helper
     * does. Returns 0 when the property is unset (wireless debugging off).
     */
    private fun readTlsPort(): Int = runCatching {
        val p = ProcessBuilder("getprop", "service.adb.tls.port")
            .redirectErrorStream(true)
            .start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor()
        text.trim().toIntOrNull() ?: 0
    }.getOrDefault(0)

    /** Interface addresses worth dialling, Wi-Fi first: adbd binds both loopback and the LAN. */
    private fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .sortedByDescending { it.name.startsWith("wlan") }
            .flatMap { nif -> nif.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filterNot { it.isLoopbackAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
    }.getOrDefault(emptyList())

    // --- mDNS ----------------------------------------------------------------------------------

    private suspend fun findAllConnectEndpoints(context: Context, timeoutMs: Long): List<Endpoint> =
        discoverAll(context, CONNECT, timeoutMs)

    private suspend fun discoverAll(
        context: Context,
        type: String,
        timeoutMs: Long,
        max: Int = 6,
    ): List<Endpoint> {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return emptyList()
        // mDNS answers are multicast; without the lock they are dropped as soon as the screen is off.
        val lock = runCatching {
            (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.createMulticastLock("audiodrop-adb")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }.getOrNull()
        try {
            // NsdManager keeps one listener per (uid, type). Serialising here plus a short pause
            // after the previous listener was torn down is what makes the pairing → connect handoff
            // work; without it the second discoverServices throws immediately.
            return discoveryLock.withLock {
                delay(250)
                requestDiscovery(nsd, type, max, timeoutMs)
            }
        } finally {
            runCatching { lock?.release() }
        }
    }

    private suspend fun requestDiscovery(
        nsd: NsdManager,
        type: String,
        max: Int,
        timeoutMs: Long,
    ): List<Endpoint> {
        var lastError: Throwable? = null
        repeat(3) { attempt ->
            // Results land in a sink that outlives the timed scope. `withTimeoutOrNull` cancels the
            // collector and returns null, and that used to throw away a port that had already been
            // found — the device log showed `live adb-… on 10.0.2.15:37289` right before
            // "attempt 1 failed: empty".
            val sink = java.util.Collections.synchronizedList(mutableListOf<Endpoint>())
            val outcome = runCatching {
                withTimeoutOrNull(timeoutMs) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        liveDiscover(nsd, type, max, sink)
                    } else {
                        legacyDiscover(nsd, type, max, sink)
                    }
                }
            }
            val got = sink.toList()
            if (got.isNotEmpty()) return got
            lastError = outcome.exceptionOrNull()
            // "listener already in use" clears itself once the previous discovery actually stops.
            Log.w(TAG, "discovery $type attempt ${attempt + 1} empty: ${lastError?.let { describe(it) } ?: "-"}")
            delay(600L * (attempt + 1))
        }
        lastError?.let { Log.w(TAG, "discovery $type gave up: ${describe(it)}") }
        return emptyList()
    }

    /**
     * API 34+: registerServiceInfoCallback pushes the live port, so a cached record cannot stick.
     *
     * Discovery ends a short grace period after the first hit instead of waiting for `max` of them:
     * a phone advertises exactly one adbd, so waiting for six means idling until the timeout on every
     * single connect.
     *
     * Annotated because both `ServiceInfoCallback` and `unregisterServiceInfoCallback` are API 34:
     * without it lint (correctly) fails the build, since minSdk is 24. The only caller is behind a
     * `Build.VERSION.SDK_INT >= UPSIDE_DOWN_CAKE` check.
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun liveDiscover(
        nsd: NsdManager,
        type: String,
        max: Int,
        sink: MutableList<Endpoint>,
    ): Unit = suspendCancellableCoroutine { cont ->
        val found = LinkedHashMap<Int, Endpoint>()
        var discovery: NsdManager.DiscoveryListener? = null
        var infoCallback: NsdManager.ServiceInfoCallback? = null
        var gracePosted = false
        val seen = HashSet<String>()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())

        fun finish() {
            handler.removeCallbacksAndMessages(null)
            infoCallback?.let { cb -> runCatching { nsd.unregisterServiceInfoCallback(cb) } }
            discovery?.let { l -> runCatching { nsd.stopServiceDiscovery(l) } }
            if (cont.isActive) cont.resume(Unit)
        }

        fun publish(port: Int, host: String?) {
            if (port <= 0) return
            if (found[port] == null) {
                found[port] = Endpoint(port, host)
                sink += Endpoint(port, host)
            }
            if (found.size >= max) {
                finish()
            } else if (!gracePosted) {
                // One is normally all there is; do not sit out the whole timeout waiting for more.
                gracePosted = true
                handler.postDelayed({ finish() }, 500)
            }
        }

        discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "discovery failed for $type: $errorCode")
                finish()
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!seen.add(serviceInfo.serviceName) || infoCallback != null) {
                    return
                }
                val cb = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        Log.w(TAG, "service info callback failed: $errorCode")
                        // Fall back to the port mDNS already told us about, if any.
                        @Suppress("DEPRECATION")
                        publish(serviceInfo.port, serviceInfo.host?.hostAddress)
                        infoCallback = null
                    }

                    override fun onServiceUpdated(info: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val host = info.host?.hostAddress
                        Log.i(TAG, "live ${info.serviceName} on $host:${info.port}")
                        publish(info.port, host)
                    }

                    override fun onServiceLost() {
                        finish()
                    }

                    override fun onServiceInfoCallbackUnregistered() {}
                }
                // The record from onServiceFound already carries a usable port on most ROMs; publish
                // it right away so a slow/failing callback cannot cost us the whole attempt.
                @Suppress("DEPRECATION")
                publish(serviceInfo.port, serviceInfo.host?.hostAddress)
                runCatching { nsd.registerServiceInfoCallback(serviceInfo, { it.run() }, cb) }
                    .onSuccess { infoCallback = cb }
            }
        }

        cont.invokeOnCancellation { finish() }
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, discovery) }
            .onFailure { finish() }
    }

    private suspend fun legacyDiscover(
        nsd: NsdManager,
        type: String,
        max: Int,
        sink: MutableList<Endpoint>,
    ): Unit = suspendCancellableCoroutine { cont ->
        val found = LinkedHashMap<Int, Endpoint>()
        var listener: NsdManager.DiscoveryListener? = null
        val resolving = HashSet<String>()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var gracePosted = false

        fun finish() {
            handler.removeCallbacksAndMessages(null)
            listener?.let { l -> runCatching { nsd.stopServiceDiscovery(l) } }
            if (cont.isActive) cont.resume(Unit)
        }

        fun publish(port: Int, host: String?) {
            if (port <= 0) return
            if (found[port] == null) {
                found[port] = Endpoint(port, host)
                sink += Endpoint(port, host)
            }
            if (found.size >= max) {
                finish()
            } else if (!gracePosted) {
                gracePosted = true
                handler.postDelayed({ finish() }, 500)
            }
        }

        listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                finish()
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val key = serviceInfo.serviceName
                if (!resolving.add(key)) {
                    return
                }
                runCatching {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            resolving.remove(key)
                        }

                        override fun onServiceResolved(info: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = info.host?.hostAddress
                            Log.i(TAG, "found ${info.serviceName} on $host:${info.port}")
                            publish(info.port, host)
                        }
                    })
                }.onFailure { resolving.remove(key) }
            }
        }

        cont.invokeOnCancellation { finish() }
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { finish() }
    }
}
