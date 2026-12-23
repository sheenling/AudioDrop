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

import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * Host parsing / normalisation shared by the invite parser, the SAN matcher and the socket code.
 * No Android types: unit tested on the JVM.
 */
object RelayHost {
    /**
     * Normalises a connect host: strips IPv6 brackets, lower-cases DNS names and drops one
     * trailing DNS root dot. Returns null for anything that is neither a valid IP literal nor a
     * strict hostname (Ldh labels, no wildcards, no whitespace).
     */
    fun normalize(raw: String): String? {
        var s = raw.trim()
        if (s.isEmpty() || s.length > 260) return null
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length - 1)
        }
        if (s.isEmpty()) return null
        if (s.contains(':')) {
            // IPv6 literal (zone identifiers are not valid in an invite).
            val ip = parseIpv4OrIpv6(s) ?: return null
            return if (ip.size == 16) s.lowercase() else null
        }
        if (s.all { it in '0'..'9' || it == '.' }) {
            // Numeric dotted form must be a valid IPv4 literal; never treat it as a DNS name.
            return if (parseIpv4(s) != null) s else null
        }
        if (s.endsWith(".")) s = s.dropLast(1)
        s = s.lowercase()
        if (s.isEmpty() || s.length > 253) return null
        for (label in s.split('.')) {
            if (label.isEmpty() || label.length > 63) return null
            if (label.startsWith("-") || label.endsWith("-")) return null
            if (!label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) return null
        }
        return s
    }

    /** Parses an IPv4 or IPv6 literal into 4 or 16 bytes; null when [s] is not an IP literal. */
    fun parseIp(s: String): ByteArray? = parseIpv4OrIpv6(s.trim())

    private fun parseIpv4OrIpv6(s: String): ByteArray? {
        if (s.isEmpty()) return null
        if (s.contains(':')) {
            val v6 = parseIpv6(s)
            if (v6 != null) return v6
            // IPv4-mapped forms are handled inside parseIpv6; fall through to IPv4 only when no ':'.
            return null
        }
        return parseIpv4(s)
    }

    internal fun parseIpv4(s: String): ByteArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3) return null
            if (p.length > 1 && p[0] == '0') return null
            var v = 0
            for (c in p) {
                if (c !in '0'..'9') return null
                v = v * 10 + (c - '0')
            }
            if (v > 255) return null
            out[i] = v.toByte()
        }
        return out
    }

    internal fun parseIpv6(s: String): ByteArray? {
        if (s.isEmpty() || s.length > 45) return null
        if (s.any { it == '%' || it.isWhitespace() || it == '[' || it == ']' }) return null
        val doubleColon = s.indexOf("::")
        if (doubleColon >= 0 && s.indexOf("::", doubleColon + 1) >= 0) return null // at most one "::"
        val headStr: String
        val tailStr: String
        if (doubleColon >= 0) {
            headStr = s.substring(0, doubleColon)
            tailStr = s.substring(doubleColon + 2)
        } else {
            headStr = s
            tailStr = ""
        }
        val head = parseIpv6Groups(headStr, allowIpv4Tail = doubleColon < 0)
        val tail = if (doubleColon >= 0) parseIpv6Groups(tailStr, allowIpv4Tail = true) else emptyList()
        if (head == null || tail == null) return null
        val total = head.size + tail.size
        if (doubleColon >= 0) {
            if (total >= 8) return null // "::" must stand for at least one zero group
        } else {
            if (total != 8) return null
        }
        val groups = IntArray(8)
        for (i in head.indices) groups[i] = head[i]
        val zeros = 8 - total
        for (i in tail.indices) groups[head.size + zeros + i] = tail[i]
        val out = ByteArray(16)
        for (i in 0 until 8) {
            out[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (groups[i] and 0xFF).toByte()
        }
        return out
    }

    /** Parses colon-separated 16-bit groups; an embedded IPv4 tail counts as two groups. */
    private fun parseIpv6Groups(s: String, allowIpv4Tail: Boolean): List<Int>? {
        if (s.isEmpty()) return emptyList()
        val parts = s.split(':')
        val out = ArrayList<Int>(8)
        for ((idx, p) in parts.withIndex()) {
            if (p.isEmpty()) return null
            if (idx == parts.size - 1 && p.contains('.')) {
                if (!allowIpv4Tail) return null
                val v4 = parseIpv4(p) ?: return null
                out.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                out.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
                continue
            }
            if (p.length > 4) return null
            var v = 0
            for (c in p) {
                val d = when (c) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> return null
                }
                v = (v shl 4) or d
            }
            out.add(v)
        }
        if (out.size > 8) return null
        return out
    }
}

/**
 * Certificate identity verification per RFC 6125 without the JDK/Conscrypt hostname verifier:
 * - IP literal connect hosts only match IP SAN entries (type 7), compared byte-wise (4 or 16 bytes).
 * - DNS connect hosts only match dNSName SAN entries (type 2), case-insensitively. A wildcard is
 *   accepted only as the complete left-most label (`*.example.com`), matches exactly one label,
 *   requires at least two suffix labels and never matches a punycode (`xn--`) left-most label.
 * - No CN fallback: the relay server certificate is expected to carry SAN entries (modern rules).
 */
object RelaySan {
    private const val SAN_DNS = 2
    private const val SAN_IP = 7

    fun matches(host: String, dnsNames: List<String>, ipAddresses: List<ByteArray>): Boolean {
        val norm = RelayHost.normalize(host) ?: return false
        val ip = RelayHost.parseIp(norm)
        if (ip != null) {
            return ipAddresses.any { it.size == ip.size && it.contentEquals(ip) }
        }
        return dnsNames.any { dnsMatches(norm, it) }
    }

    /** RFC 6125-style DNS name match between an already-normalised host and one dNSName entry. */
    fun dnsMatches(normalizedHost: String, rawPattern: String): Boolean {
        var pattern = rawPattern.trim()
        if (pattern.isEmpty()) return false
        if (pattern.endsWith(".")) pattern = pattern.dropLast(1)
        pattern = pattern.lowercase()
        val host = normalizedHost.lowercase()
        if (host.isEmpty() || host.contains('*')) return false
        if (!pattern.contains('*')) {
            return constantTimeEquals(pattern, host)
        }
        // Wildcard form must be exactly "*." + suffix, nothing else.
        if (!pattern.startsWith("*.")) return false
        val suffix = pattern.substring(2)
        if (suffix.isEmpty() || suffix.contains('*') || suffix.startsWith('.') || suffix.endsWith('.')) {
            return false
        }
        val suffixLabels = suffix.split('.')
        if (suffixLabels.size < 2 || suffixLabels.any { it.isEmpty() }) return false
        val hostLabels = host.split('.')
        // The wildcard covers exactly one label, so the host must have exactly one more label.
        if (hostLabels.size != suffixLabels.size + 1) return false
        val left = hostLabels[0]
        if (left.isEmpty()) return false
        // Wildcards must not match punycode labels (RFC 6125 §6.4.3).
        if (left.startsWith("xn--")) return false
        for (i in suffixLabels.indices) {
            if (!constantTimeEquals(suffixLabels[i], hostLabels[i + 1])) return false
        }
        return true
    }

    /** Extracts dNSName and IP SAN entries from a certificate. */
    fun extractSans(cert: X509Certificate): Pair<List<String>, List<ByteArray>> {
        val dns = ArrayList<String>()
        val ips = ArrayList<ByteArray>()
        val sans = runCatching { cert.subjectAlternativeNames }.getOrNull() ?: return dns to ips
        for (entry in sans) {
            if (entry == null || entry.size < 2) continue
            val type = (entry[0] as? Number)?.toInt() ?: continue
            val value = entry[1] ?: continue
            when (type) {
                SAN_DNS -> (value as? String)?.let { dns.add(it) }
                SAN_IP -> when (value) {
                    is ByteArray -> ips.add(value)
                    is String -> RelayHost.parseIp(value)?.let { ips.add(it) }
                }
            }
        }
        return dns to ips
    }

    /** True when [cert] carries a SAN entry matching [host]. */
    fun verify(cert: X509Certificate, host: String): Boolean {
        val (dns, ips) = extractSans(cert)
        return matches(host, dns, ips)
    }

    /** Throws [CertificateException] with a clear message when [cert] does not match [host]. */
    fun verifyOrThrow(cert: X509Certificate, host: String) {
        if (!verify(cert, host)) {
            throw CertificateException("Server certificate is not valid for host $host (SAN mismatch)")
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }
}

/**
 * Trust manager wrapping the CA-only delegate built from the imported invite CA.
 *
 * Every `checkServerTrusted` overload first runs the delegate chain validation (only the imported
 * CA is a trust anchor; system roots are never consulted) and then explicitly verifies the leaf
 * certificate SAN against the connect host via [RelaySan]. Client certificates are not supported.
 * There is no "ignore certificate" switch anywhere.
 */
class RelayTrustManager(
    private val delegate: X509TrustManager,
    private val host: String,
) : X509ExtendedTrustManager() {

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Client certificates are not supported")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        throw CertificateException("Client certificates are not supported")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
        throw CertificateException("Client certificates are not supported")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = requireLeaf(chain)
        delegate.checkServerTrusted(chain, authType)
        RelaySan.verifyOrThrow(leaf, host)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        val leaf = requireLeaf(chain)
        val d = delegate
        if (d is X509ExtendedTrustManager) {
            d.checkServerTrusted(chain, authType, socket)
        } else {
            d.checkServerTrusted(chain, authType)
        }
        RelaySan.verifyOrThrow(leaf, host)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
        val leaf = requireLeaf(chain)
        val d = delegate
        if (d is X509ExtendedTrustManager) {
            d.checkServerTrusted(chain, authType, engine)
        } else {
            d.checkServerTrusted(chain, authType)
        }
        RelaySan.verifyOrThrow(leaf, host)
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers

    private fun requireLeaf(chain: Array<out X509Certificate>?): X509Certificate {
        if (chain == null || chain.isEmpty() || chain[0] == null) {
            throw CertificateException("Server presented no certificate")
        }
        return chain[0]
    }
}
