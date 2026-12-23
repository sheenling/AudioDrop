/*
 *    Test fixtures for the relay tests: real ECDSA P-256 certificates generated once with
 *    keytool (CA1 and CA2 with BasicConstraints CA:TRUE; a server cert for CA1 with dNSName /
 *    wildcard / IPv4 / IPv6 SANs and an expired server cert for CA1). Test-only keys with no
 *    relation to any real server.
 */

package io.github.mkckr0.audio_share_app.service

import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

internal object RelayTestCerts {
    /** Self-signed test CA #1 (standard base64 of DER), validity 2026-2036. */
    const val CA1_B64 =
        "MIIBazCCARKgAwIBAgIIcxO54xnSkIUwCgYIKoZIzj0EAwIwIjEgMB4GA1UEAxMXQXVkaW9Ecm9wIFJlbGF5IFRlc3QgQ0Ew" +
        "HhcNMjYxMjIzMDc1NTU1WhcNMzYxMjIwMDc1NTU1WjAiMSAwHgYDVQQDExdBdWRpb0Ryb3AgUmVsYXkgVGVzdCBDQTBZMBMG" +
        "ByqGSM49AgEGCCqGSM49AwEHA0IABEZbatEKOGfKFsxMVXT6EhVUbSP2Ruqm4qZhzqA5uzPGAl6GdkNZQMYPyAWbr4syUw5s" +
        "WBx0XjXk+iPod9vLHUKjMjAwMB0GA1UdDgQWBBSuduJfehBfDlj/k4DIvU0gE09uDTAPBgNVHRMBAf8EBTADAQH/MAoGCCqG" +
        "SM49BAMCA0cAMEQCIF8eDLcpHRjWMO4B7+ktWF+g6b8pfbu03Xj5sr+DPcdoAiBlcceIEM1xY6D6EUZTqwDBEueR28y7LOsn" +
        "Tde4GXoO6g=="

    /** Self-signed test CA #2 (CA:TRUE), unrelated to CA1. */
    const val CA2_B64 =
        "MIIBWTCB/6ADAgECAgkAzKM4a9rP+/gwCgYIKoZIzj0EAwIwGDEWMBQGA1UEAxMNT3RoZXIgVGVzdCBDQTAeFw0yNjEyMjMw" +
        "NzU1NTlaFw0zNjEyMjAwNzU1NTlaMBgxFjAUBgNVBAMTDU90aGVyIFRlc3QgQ0EwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNC" +
        "AAQGrlmg6WNAS7W1PeAPHOYfQMKRAY34EJJpNuptz9Jd7hHaAyJE0M6pHkmnytmHkNl0V7XtwGY2G69zy/Gbj2FJozIwMDAd" +
        "BgNVHQ4EFgQUTLUcvJ0+2zDyUmMpo7EjVrwHCykwDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNJADBGAiEAxjNI4xDN" +
        "dFngAsWbtmsuizU4LJ07T4VOUU+OqcY7SfMCIQDwXbcQkAna91guv92s8tb119HwORtgazaSIO6Syl0EGQ=="

    /** Server leaf for CA1: SAN dNSName relay.example.com, *.wild.example.com, IP 192.0.2.10, 2001:db8::10. */
    val SERVER_PEM: String = listOf(
        "-----BEGIN CERTIFICATE-----",
        "MIIBxDCCAWmgAwIBAgIJAMKI8nc6QuN4MAoGCCqGSM49BAMCMCIxIDAeBgNVBAMT",
        "F0F1ZGlvRHJvcCBSZWxheSBUZXN0IENBMB4XDTI2MTIyMzA3NTU1N1oXDTI3MTIy",
        "MzA3NTU1N1owHDEaMBgGA1UEAxMRcmVsYXkuZXhhbXBsZS5jb20wWTATBgcqhkjO",
        "PQIBBggqhkjOPQMBBwNCAAT0XZ3uNWxLpSrpjIScUkJj99UOyLLF/kNNwiX9Tbzh",
        "OYUgtAGyJU013HNqwafxwqk27Sl95lsTw3N0KIWUEIY1o4GNMIGKMB0GA1UdDgQW",
        "BBS2sZJdnzemwnpHn7rU2i17dmzvozBIBgNVHREEQTA/ghFyZWxheS5leGFtcGxl",
        "LmNvbYISKi53aWxkLmV4YW1wbGUuY29thwTAAAIKhxAgAQ24AAAAAAAAAAAAAAAQ",
        "MB8GA1UdIwQYMBaAFK524l96EF8OWP+TgMi9TSATT24NMAoGCCqGSM49BAMCA0kA",
        "MEYCIQDMLq9mIXoGO5OBVySM+k4AutxNIjG98sjvq1zYyQ2GRAIhAO+b2G3BLyIJ",
        "lV2V7LOxiU5mnRlA8vKgTHNzTYzqX/mU",
        "-----END CERTIFICATE-----",
    ).joinToString("\n")

    /** Expired server leaf for CA1 (valid 2019-12-31 .. 2020-01-30), SAN relay.example.com, 192.0.2.10. */
    val SERVER_EXPIRED_PEM: String = listOf(
        "-----BEGIN CERTIFICATE-----",
        "MIIBmzCCAUCgAwIBAgIIHgJlosDQDCMwCgYIKoZIzj0EAwIwIjEgMB4GA1UEAxMX",
        "QXVkaW9Ecm9wIFJlbGF5IFRlc3QgQ0EwHhcNMTkxMjMxMTYwMDAwWhcNMjAwMTMw",
        "MTYwMDAwWjAcMRowGAYDVQQDExFyZWxheS5leGFtcGxlLmNvbTBZMBMGByqGSM49",
        "AgEGCCqGSM49AwEHA0IABOkCkQITMhxQrIxr4NpTwln8nvtMh8cPiX8/DgovdTzG",
        "H0cl197aORrr3B293ckFmtgOm5ZgPK90nnFOCZkMqIyjZjBkMB0GA1UdDgQWBBSH",
        "vwPytVu45plMtWbnBdA46D5AlDAiBgNVHREEGzAZghFyZWxheS5leGFtcGxlLmNv",
        "bYcEwAACCjAfBgNVHSMEGDAWgBSuduJfehBfDlj/k4DIvU0gE09uDTAKBggqhkjO",
        "PQQDAgNJADBGAiEAoYXCa7O8JrmkhwDa5FCliOw4v8fjhm+SERDEjdw0O2UCIQCg",
        "LchmjlOack56dnF6jteIRVRdcLpa9kPAcn8IvM2b1Q==",
        "-----END CERTIFICATE-----",
    ).joinToString("\n")

    fun certFromPem(pem: String): X509Certificate {
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(pem.toByteArray(Charsets.US_ASCII))) as X509Certificate
    }

    fun certFromDer(der: ByteArray): X509Certificate {
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }

    fun b64Url(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    fun b64Std(data: ByteArray): String = Base64.getEncoder().encodeToString(data)

    /** Builds `ad1.<b64url(payload json)>.<b64url(fake signature)>` (HMAC is not verified client-side). */
    fun token(
        room: String = "room-1",
        id: String = "alice",
        pub: Boolean = true,
        sub: Boolean = true,
        iat: Long = 1_700_000_000L,
        exp: Long? = 1_700_036_000L,
    ): String {
        val payload = buildString {
            append("{\"room\":\"").append(room).append("\",\"id\":\"").append(id)
            append("\",\"pub\":").append(pub).append(",\"sub\":").append(sub)
            append(",\"iat\":").append(iat)
            if (exp != null) append(",\"exp\":").append(exp)
            append('}')
        }
        val sig = b64Url("not-a-real-signature".toByteArray())
        return "ad1." + b64Url(payload.toByteArray(Charsets.UTF_8)) + "." + sig
    }

    fun inviteJson(
        host: String = "relay.example.com",
        port: Int = 443,
        caB64: String = CA1_B64,
        token: String = token(),
        version: Int = 1,
    ): String = "{\"v\":$version,\"host\":\"$host\",\"port\":$port,\"ca\":\"$caB64\",\"token\":\"$token\"}"

    fun inviteCode(
        host: String = "relay.example.com",
        port: Int = 443,
        caB64: String = CA1_B64,
        token: String = token(),
        version: Int = 1,
    ): String = "AD1." + b64Url(inviteJson(host, port, caB64, token, version).toByteArray(Charsets.UTF_8))
}
