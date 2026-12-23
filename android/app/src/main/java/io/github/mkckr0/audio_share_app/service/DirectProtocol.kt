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

package io.github.mkckr0.audio_share_app.service

import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Random

/**
 * Pure ADP/1 (Direct LAN, docs/20-direct-lan.md) policy helpers.
 *
 * Nothing here touches Android, so the handshake / publish-validation decisions are covered by
 * plain JVM unit tests. The wire framing itself is shared with ARP/1 through [RelayFrame] /
 * [RelayFrameDecoder] / [RelayMedia].
 */
object DirectProtocol {
    /** Default listening port of the host. */
    const val DEFAULT_PORT = 42740

    /** Pairing code: exactly 6 ASCII digits, leading zeros kept (`000000`..`999999`). */
    const val PAIRING_CODE_LENGTH = 6

    const val PROTOCOL_VERSION = 1
    const val AUTH_WINDOW_MS = 10_000
    const val HEARTBEAT_MS = 5_000
    const val LIVENESS_TIMEOUT_MS = 20_000
    const val MAX_FRAME_BYTES = RelayFrame.MAX_LEN
    const val MAX_MEDIA_FRAME_BYTES = RelayFrame.MAX_MEDIA_LEN

    const val SAMPLE_RATE = 48_000
    /** `Codec.CODEC_OPUS` in protos/relay.proto. */
    const val CODEC_OPUS = 1
    const val MIN_BITRATE_BPS = 6_000
    const val MAX_BITRATE_BPS = 256_000

    /** Clients truncate `PublishRequest.label` to at most 48 UTF-8 bytes (docs/20 §4). */
    const val MAX_LABEL_BYTES = 48

    /** Outcome of the host-side AUTH validation, in the exact order of docs/20 §3. */
    enum class AuthDecision {
        OK,
        AUTH_TIMEOUT,
        PROTOCOL_ERROR,
        BAD_REQUEST,
        UNSUPPORTED,
        LIMIT_EXCEEDED,
        AUTH_FAILED,
    }

    /** 6 uniform decimal digits; leading zeros are preserved. [random] may be a [SecureRandom]. */
    fun generatePairingCode(random: Random): String {
        val sb = StringBuilder(PAIRING_CODE_LENGTH)
        repeat(PAIRING_CODE_LENGTH) { sb.append('0' + random.nextInt(10)) }
        return sb.toString()
    }

    /** True for exactly 6 ASCII digits (`0`..`9`), nothing else. */
    fun isValidPairingCode(code: String): Boolean =
        code.length == PAIRING_CODE_LENGTH && code.all { it in '0'..'9' }

    /** Constant-time string comparison for pairing codes / tokens (UTF-8 bytes). */
    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** Random non-zero 64-bit session id for WELCOME. */
    fun nonzeroSessionId(random: SecureRandom): Long {
        while (true) {
            val v = random.nextLong()
            if (v != 0L) return v
        }
    }

    /**
     * Host-side AUTH decision mirroring docs/20 §3 (validation order is significant):
     *  1. no AUTH frame within 10 s -> AUTH_TIMEOUT
     *  2. first frame is not AUTH -> PROTOCOL_ERROR
     *  3. malformed AUTH protobuf / bad proto_min..proto_max range -> BAD_REQUEST
     *  4. proto_min > 1 || proto_max < 1 -> UNSUPPORTED
     *  5. another guest is already connected -> LIMIT_EXCEEDED
     *  6. token is not the current pairing code -> AUTH_FAILED
     *  7. else OK
     *
     * "Bad range" means a version of 0 or `proto_min > proto_max` (no overlap is representable).
     */
    fun decideAuth(
        timedOut: Boolean,
        isAuthFrame: Boolean,
        malformed: Boolean,
        protoMin: Int,
        protoMax: Int,
        busy: Boolean,
        codeMatches: Boolean,
    ): AuthDecision {
        if (timedOut) return AuthDecision.AUTH_TIMEOUT
        if (!isAuthFrame) return AuthDecision.PROTOCOL_ERROR
        if (malformed) return AuthDecision.BAD_REQUEST
        if (protoMin <= 0 || protoMax <= 0 || protoMin > protoMax) return AuthDecision.BAD_REQUEST
        if (protoMin > PROTOCOL_VERSION || protoMax < PROTOCOL_VERSION) return AuthDecision.UNSUPPORTED
        if (busy) return AuthDecision.LIMIT_EXCEEDED
        if (!codeMatches) return AuthDecision.AUTH_FAILED
        return AuthDecision.OK
    }

    /**
     * Validates a PublishRequest the same way the Go relay server does
     * (relay/internal/server/conn.go validatePublishRequest).
     *
     * @return null when the request is acceptable, otherwise the PUBLISH_RESULT reason.
     */
    fun validatePublish(
        codec: Int,
        sampleRate: Int,
        channels: Int,
        frameMs: Int,
        bitrateBps: Int,
    ): String? = when {
        codec != CODEC_OPUS -> "unsupported codec (only CODEC_OPUS is supported)"
        sampleRate != SAMPLE_RATE -> "sample_rate must be 48000"
        channels != 1 && channels != 2 -> "channels must be 1 or 2"
        frameMs != 10 && frameMs != 20 -> "frame_ms must be 10 or 20"
        bitrateBps < MIN_BITRATE_BPS || bitrateBps > MAX_BITRATE_BPS ->
            "bitrate_bps must be in [$MIN_BITRATE_BPS, $MAX_BITRATE_BPS]"
        else -> null
    }

    /**
     * Truncates [value] to at most [maxBytes] bytes of UTF-8 without splitting a code point.
     * Used for `label` (48 UTF-8 bytes) and display-safe device names.
     */
    fun truncateUtf8(value: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            val chars = Character.charCount(cp)
            val piece = value.substring(i, i + chars)
            val n = piece.toByteArray(Charsets.UTF_8).size
            if (used + n > maxBytes) break
            sb.append(piece)
            used += n
            i += chars
        }
        return sb.toString()
    }

    /** Local IPv4 addresses of this device for the host card; see [DirectNet.localIpv4Addresses]. */
    fun localIpv4Addresses(): List<Pair<String, String>> = DirectNet.localIpv4Addresses()
}

/**
 * Local IPv4 address discovery for the host card (pure java.net, no Android WifiManager needed,
 * so hotspot/tethering interfaces such as wlan0 / ap0 / rndis0 are included). Sorted with the
 * Wi-Fi / hotspot / USB-tethering / Ethernet interfaces first, then by name and address.
 */
object DirectNet {
    /** (interface name, IPv4 literal) pairs of up, non-loopback interfaces; distinct addresses. */
    fun localIpv4Addresses(): List<Pair<String, String>> {
        val found = ArrayList<Pair<String, String>>()
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        for (nif in interfaces) {
            val up = runCatching { nif.isUp }.getOrDefault(false)
            val loopback = runCatching { nif.isLoopback }.getOrDefault(true)
            if (!up || loopback) continue
            val name = nif.name ?: continue
            for (addr in nif.inetAddresses.toList()) {
                if (addr !is Inet4Address) continue
                if (addr.isLoopbackAddress || addr.isAnyLocalAddress) continue
                val host = addr.hostAddress ?: continue
                found.add(name to host)
            }
        }
        return found
            .sortedWith(compareBy({ priority(it.first) }, { it.first }, { it.second }))
            .distinctBy { it.second }
    }

    private fun priority(name: String): Int = when {
        name.startsWith("wlan") -> 0
        name.startsWith("ap") -> 1
        name.startsWith("rndis") -> 2
        name.startsWith("eth") -> 3
        name.startsWith("swlan") -> 4
        name.startsWith("usb") -> 5
        else -> 6
    }
}
