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

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * Invite code and token helpers. Pure Kotlin (no Android types, no third-party JSON library) so
 * the whole parser runs under plain JVM JUnit tests.
 *
 * Invite code: `AD1.<b64url(JSON)>` with JSON
 * `{"v":1,"host":"<ip-or-dns>","port":443,"ca":"<standard base64 DER>","token":"ad1..."}`.
 * Token: `ad1.<b64url(payload_json)>.<b64url(hmac)>`; the payload (`room,id,pub,sub,iat,exp`)
 * is decoded for display only — the HMAC is verified by the server, never here.
 */
class RelayInviteFormatException(message: String) : IllegalArgumentException(message)

data class RelayTokenPayload(
    val room: String,
    val identity: String,
    val canPublish: Boolean,
    val canSubscribe: Boolean,
    /** Unix seconds, or null when not present. Display only. */
    val issuedAt: Long?,
    /** Unix seconds, or null when not present. Display only. */
    val expiresAt: Long?,
)

class RelayInvite(
    val version: Int,
    val host: String,
    val port: Int,
    /** DER bytes of the single trusted CA certificate. */
    val caDer: ByteArray,
    /** Standard base64 (with padding) of [caDer], exactly as stored in the invite. */
    val caBase64: String,
    val token: String,
    val tokenPayload: RelayTokenPayload,
    /** Lower-case hex SHA-256 of [caDer] (64 chars). */
    val caSha256: String,
) {
    val room: String get() = tokenPayload.room
    val identity: String get() = tokenPayload.identity

    /** First 8 groups of two hex digits of the CA SHA-256, as shown in the UI. */
    fun caFingerprintShort(): String = RelayFingerprint.groups(caSha256, 8)

    override fun toString(): String =
        "RelayInvite(host=$host, port=$port, room=$room, identity=$identity, ca=${caFingerprintShort()})"
}

object RelayFingerprint {
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return hex(digest)
    }

    fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    /** Formats [groups] pairs of hex characters from [hexString], upper-case, space separated. */
    fun groups(hexString: String, groups: Int): String {
        val out = StringBuilder()
        var i = 0
        var count = 0
        while (i + 1 < hexString.length && count < groups) {
            if (count > 0) out.append(' ')
            out.append(hexString, i, i + 2)
            i += 2
            count++
        }
        return out.toString().uppercase()
    }

    private const val HEX = "0123456789abcdef"
}

object RelayInviteParser {
    const val INVITE_PREFIX = "AD1."
    const val TOKEN_PREFIX = "ad1."

    /** Maximum accepted invite text length; real codes are ~1.2–1.8 KB. */
    private const val MAX_CODE_CHARS = 16_384

    /**
     * Parses and validates an invite code. Whitespace inside the pasted text (line wraps from a
     * chat app) is ignored. All failures throw [RelayInviteFormatException] with a user-facing
     * message; the token itself is never included in any error text.
     */
    fun parse(code: String): RelayInvite {
        val compact = code.filterNot { it.isWhitespace() }
        if (compact.length > MAX_CODE_CHARS) {
            throw RelayInviteFormatException("Invite code is too long.")
        }
        if (!compact.startsWith(INVITE_PREFIX)) {
            throw RelayInviteFormatException("Invite code must start with AD1.")
        }
        val b64 = compact.substring(INVITE_PREFIX.length)
        if (b64.isEmpty()) throw RelayInviteFormatException("Invite code is empty.")
        val jsonBytes = try {
            B64Codec.decodeUrl(b64)
        } catch (e: IllegalArgumentException) {
            throw RelayInviteFormatException("Invite code is not valid base64url.")
        }
        val json = try {
            MiniJson.parse(String(jsonBytes, StandardCharsets.UTF_8))
        } catch (e: IllegalArgumentException) {
            throw RelayInviteFormatException("Invite data is not valid JSON.")
        }
        val obj = json as? Map<*, *> ?: throw RelayInviteFormatException("Invite data is not a JSON object.")

        val version = (obj["v"] as? Number)?.toInt()
            ?: throw RelayInviteFormatException("Invite has no version.")
        if (version != 1) throw RelayInviteFormatException("Unsupported invite version $version (expected 1).")

        val rawHost = obj["host"] as? String ?: throw RelayInviteFormatException("Invite has no host.")
        val host = RelayHost.normalize(rawHost)
            ?: throw RelayInviteFormatException("Invite host is not a valid IP address or hostname.")

        val portNum = obj["port"] as? Number ?: throw RelayInviteFormatException("Invite has no port.")
        if (portNum.toDouble() != portNum.toLong().toDouble()) {
            throw RelayInviteFormatException("Invite port is not an integer.")
        }
        val port = portNum.toLong()
        if (port < 1 || port > 65535) throw RelayInviteFormatException("Invite port must be 1-65535.")

        val caBase64 = obj["ca"] as? String ?: throw RelayInviteFormatException("Invite has no CA certificate.")
        val caDer = try {
            B64Codec.decodeStd(caBase64)
        } catch (e: IllegalArgumentException) {
            throw RelayInviteFormatException("Invite CA certificate is not valid base64.")
        }
        if (caDer.isEmpty()) throw RelayInviteFormatException("Invite CA certificate is empty.")
        // Must parse as an X.509 certificate; re-encode so the stored bytes are canonical DER.
        val canonicalDer = try {
            val cf = CertificateFactory.getInstance("X.509")
            val cert = cf.generateCertificate(ByteArrayInputStream(caDer)) as? X509Certificate
                ?: throw RelayInviteFormatException("Invite CA is not an X.509 certificate.")
            cert.encoded
        } catch (e: RelayInviteFormatException) {
            throw e
        } catch (t: Throwable) {
            throw RelayInviteFormatException("Invite CA is not a valid X.509 certificate.")
        }

        val token = obj["token"] as? String ?: throw RelayInviteFormatException("Invite has no token.")
        val payload = parseTokenPayload(token)

        return RelayInvite(
            version = version,
            host = host,
            port = port.toInt(),
            caDer = canonicalDer,
            caBase64 = B64Codec.encodeStd(canonicalDer),
            token = token,
            tokenPayload = payload,
            caSha256 = RelayFingerprint.sha256Hex(canonicalDer),
        )
    }

    /** Decodes the token payload for display. The HMAC signature is not verified here. */
    fun parseTokenPayload(token: String): RelayTokenPayload {
        if (!token.startsWith(TOKEN_PREFIX)) {
            throw RelayInviteFormatException("Invite token must start with ad1.")
        }
        val rest = token.substring(TOKEN_PREFIX.length)
        val parts = rest.split('.')
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            throw RelayInviteFormatException("Invite token is malformed.")
        }
        val payloadBytes = try {
            B64Codec.decodeUrl(parts[0])
        } catch (e: IllegalArgumentException) {
            throw RelayInviteFormatException("Invite token payload is not valid base64url.")
        }
        // The signature segment must at least be well-formed base64url (do not verify it).
        try {
            B64Codec.decodeUrl(parts[1])
        } catch (e: IllegalArgumentException) {
            throw RelayInviteFormatException("Invite token signature is not valid base64url.")
        }
        val json = try {
            MiniJson.parse(String(payloadBytes, StandardCharsets.UTF_8))
        } catch (e: IllegalArgumentException) {
            throw RelayInviteFormatException("Invite token payload is not valid JSON.")
        }
        val obj = json as? Map<*, *> ?: throw RelayInviteFormatException("Invite token payload is not a JSON object.")
        val room = (obj["room"] as? String)?.takeIf { it.isNotEmpty() }
            ?: throw RelayInviteFormatException("Invite token has no room.")
        val identity = (obj["id"] as? String)?.takeIf { it.isNotEmpty() }
            ?: throw RelayInviteFormatException("Invite token has no identity.")
        return RelayTokenPayload(
            room = room,
            identity = identity,
            canPublish = jsonBool(obj["pub"]),
            canSubscribe = jsonBool(obj["sub"]),
            issuedAt = jsonSeconds(obj["iat"]),
            expiresAt = jsonSeconds(obj["exp"]),
        )
    }

    private fun jsonBool(v: Any?): Boolean = when (v) {
        is Boolean -> v
        is Number -> v.toLong() != 0L
        is String -> v.equals("true", ignoreCase = true) || v == "1"
        else -> false
    }

    private fun jsonSeconds(v: Any?): Long? = when (v) {
        is Number -> v.toLong()
        is String -> v.trim().toLongOrNull()
        else -> null
    }
}

/** Standard and URL-safe base64 codec (API 24-safe: java.util.Base64 needs API 26). */
object B64Codec {
    private const val URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private const val STD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encodeUrlNoPad(data: ByteArray): String = encode(data, URL_ALPHABET)
    fun encodeStd(data: ByteArray): String = encode(data, STD_ALPHABET)

    private fun encode(data: ByteArray, alphabet: String): String {
        val sb = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i + 2 < data.size) {
            val n = ((data[i].toInt() and 0xFF) shl 16) or
                ((data[i + 1].toInt() and 0xFF) shl 8) or
                (data[i + 2].toInt() and 0xFF)
            sb.append(alphabet[(n ushr 18) and 63])
            sb.append(alphabet[(n ushr 12) and 63])
            sb.append(alphabet[(n ushr 6) and 63])
            sb.append(alphabet[n and 63])
            i += 3
        }
        val rem = data.size - i
        if (rem == 1) {
            val n = (data[i].toInt() and 0xFF) shl 16
            sb.append(alphabet[(n ushr 18) and 63])
            sb.append(alphabet[(n ushr 12) and 63])
            if (alphabet === STD_ALPHABET) sb.append("==")
        } else if (rem == 2) {
            val n = ((data[i].toInt() and 0xFF) shl 16) or ((data[i + 1].toInt() and 0xFF) shl 8)
            sb.append(alphabet[(n ushr 18) and 63])
            sb.append(alphabet[(n ushr 12) and 63])
            sb.append(alphabet[(n ushr 6) and 63])
            if (alphabet === STD_ALPHABET) sb.append('=')
        }
        return sb.toString()
    }

    /** URL-safe base64 without padding; '=' is rejected. */
    fun decodeUrl(s: String): ByteArray {
        val clean = s.trim()
        if (clean.any { it == '=' }) throw IllegalArgumentException("unexpected padding")
        return decode(clean, URL_ALPHABET)
    }

    /** Standard base64; padding is accepted (and optional when the length is unambiguous). */
    fun decodeStd(s: String): ByteArray {
        val clean = s.trim()
        var end = clean.length
        var pad = 0
        while (end > 0 && clean[end - 1] == '=') {
            end--
            pad++
        }
        if (pad > 2) throw IllegalArgumentException("too much padding")
        val body = clean.substring(0, end)
        if (body.any { it == '=' }) throw IllegalArgumentException("misplaced padding")
        if (pad > 0 && clean.length % 4 != 0) throw IllegalArgumentException("bad padded length")
        return decode(body, STD_ALPHABET)
    }

    private fun decode(s: String, alphabet: String): ByteArray {
        if (s.isEmpty()) return ByteArray(0)
        if (s.length % 4 == 1) throw IllegalArgumentException("invalid base64 length")
        val out = ByteArray(s.length * 3 / 4)
        var si = 0
        var oi = 0
        val full = s.length / 4 * 4
        while (si < full) {
            val n = (valOf(s[si], alphabet) shl 18) or
                (valOf(s[si + 1], alphabet) shl 12) or
                (valOf(s[si + 2], alphabet) shl 6) or
                valOf(s[si + 3], alphabet)
            out[oi++] = (n ushr 16).toByte()
            out[oi++] = (n ushr 8).toByte()
            out[oi++] = n.toByte()
            si += 4
        }
        val rem = s.length - si
        if (rem == 2) {
            val a = valOf(s[si], alphabet)
            val b = valOf(s[si + 1], alphabet)
            out[oi++] = ((a shl 2) or (b ushr 4)).toByte()
        } else if (rem == 3) {
            val a = valOf(s[si], alphabet)
            val b = valOf(s[si + 1], alphabet)
            val c = valOf(s[si + 2], alphabet)
            out[oi++] = ((a shl 2) or (b ushr 4)).toByte()
            out[oi++] = (((b and 15) shl 4) or (c ushr 2)).toByte()
        }
        if (oi != out.size) {
            // rem == 0 always fills exactly; rem 2/3 fill 1/2 bytes which matches s.length*3/4 only
            // when the length is a multiple of 4 or the short group is exact. Guard anyway.
            return out.copyOf(oi)
        }
        return out
    }

    private fun valOf(c: Char, alphabet: String): Int {
        val v = alphabet.indexOf(c)
        if (v < 0) throw IllegalArgumentException("invalid base64 character")
        return v
    }
}

/**
 * Minimal strict JSON parser for the flat invite / token-payload objects. Supports objects,
 * arrays, strings (with \\u escapes), integers/decimals, booleans and null. Rejects trailing
 * garbage and deeply nested input.
 */
internal object MiniJson {
    private const val MAX_DEPTH = 16

    fun parse(text: String): Any? {
        val p = Parser(text)
        val value = p.value(0)
        p.skipWs()
        if (!p.atEnd()) throw IllegalArgumentException("trailing data in JSON")
        return value
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun atEnd(): Boolean = i >= s.length
        fun skipWs() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw IllegalArgumentException("JSON nested too deeply")
            skipWs()
            if (i >= s.length) throw IllegalArgumentException("unexpected end of JSON")
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else throw IllegalArgumentException("unexpected JSON token")
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            if (!s.startsWith(word, i)) throw IllegalArgumentException("invalid JSON literal")
            i += word.length
            return result
        }

        private fun obj(depth: Int): Map<String, Any?> {
            i++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (i < s.length && s[i] == '}') {
                i++
                return map
            }
            while (true) {
                skipWs()
                if (i >= s.length || s[i] != '"') throw IllegalArgumentException("expected JSON key")
                val key = str()
                skipWs()
                if (i >= s.length || s[i] != ':') throw IllegalArgumentException("expected ':'")
                i++
                map[key] = value(depth + 1)
                skipWs()
                if (i >= s.length) throw IllegalArgumentException("unterminated JSON object")
                when (s[i]) {
                    ',' -> i++
                    '}' -> {
                        i++
                        return map
                    }
                    else -> throw IllegalArgumentException("expected ',' or '}'")
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            i++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (i < s.length && s[i] == ']') {
                i++
                return list
            }
            while (true) {
                list.add(value(depth + 1))
                skipWs()
                if (i >= s.length) throw IllegalArgumentException("unterminated JSON array")
                when (s[i]) {
                    ',' -> i++
                    ']' -> {
                        i++
                        return list
                    }
                    else -> throw IllegalArgumentException("expected ',' or ']'")
                }
            }
        }

        private fun str(): String {
            i++ // '"'
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) throw IllegalArgumentException("unterminated JSON string")
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (i >= s.length) throw IllegalArgumentException("bad JSON escape")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw IllegalArgumentException("bad unicode escape")
                                val code = s.substring(i, i + 4).toIntOrNull(16)
                                    ?: throw IllegalArgumentException("bad unicode escape")
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> throw IllegalArgumentException("bad JSON escape")
                        }
                    }
                    c.code < 0x20 -> throw IllegalArgumentException("control character in JSON string")
                    else -> sb.append(c)
                }
            }
        }

        private fun num(): Any {
            val start = i
            if (s[i] == '-') i++
            if (i >= s.length) throw IllegalArgumentException("bad JSON number")
            if (s[i] == '0') {
                i++
            } else if (s[i] in '1'..'9') {
                while (i < s.length && s[i] in '0'..'9') i++
            } else {
                throw IllegalArgumentException("bad JSON number")
            }
            var isFloat = false
            if (i < s.length && s[i] == '.') {
                isFloat = true
                i++
                val d = i
                while (i < s.length && s[i] in '0'..'9') i++
                if (i == d) throw IllegalArgumentException("bad JSON number")
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                isFloat = true
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                val d = i
                while (i < s.length && s[i] in '0'..'9') i++
                if (i == d) throw IllegalArgumentException("bad JSON number")
            }
            val text = s.substring(start, i)
            return if (isFloat) {
                text.toDoubleOrNull() ?: throw IllegalArgumentException("bad JSON number")
            } else {
                text.toLongOrNull() ?: text.toDoubleOrNull() ?: throw IllegalArgumentException("bad JSON number")
            }
        }
    }
}
