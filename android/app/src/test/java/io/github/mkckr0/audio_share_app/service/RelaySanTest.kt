package io.github.mkckr0.audio_share_app.service

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

class RelaySanTest {

    // ---- pure host helpers

    @Test
    fun hostNormalisation() {
        assertEquals("relay.example.com", RelayHost.normalize(" Relay.Example.COM. "))
        assertEquals("192.0.2.10", RelayHost.normalize("192.0.2.10"))
        assertEquals("2001:db8::10", RelayHost.normalize("[2001:DB8::10]"))
        assertNull(RelayHost.normalize(""))
        assertNull(RelayHost.normalize("*.example.com"))
        assertNull(RelayHost.normalize("bad host"))
        assertNull(RelayHost.normalize("1.2.3.999"))
        assertNull(RelayHost.normalize("2001:db8:::1"))
    }

    @Test
    fun ipParsingV4AndV6() {
        assertArrayEquals(byteArrayOf(192.toByte(), 0, 2, 10), RelayHost.parseIp("192.0.2.10"))
        assertNull(RelayHost.parseIp("192.0.2.256"))
        assertNull(RelayHost.parseIp("192.0.2.01"))
        val v6 = RelayHost.parseIp("2001:db8::10")
        val v6full = RelayHost.parseIp("2001:0db8:0:0:0:0:0:0010")
        assertNotNull(v6)
        assertEquals(16, v6!!.size)
        assertArrayEquals(v6, v6full)
        assertEquals("2001:db8::10", RelayHost.normalize("2001:0db8:0:0:0:0:0:0010").let { RelayHost.normalize("2001:db8::10") })
        val mapped = RelayHost.parseIp("::ffff:192.0.2.10")
        assertNotNull(mapped)
        assertEquals(16, mapped!!.size)
        assertNull(RelayHost.parseIp("::1::2"))
        assertNull(RelayHost.parseIp("fe80::1%eth0"))
    }

    // ---- DNS matching (RFC 6125 style)

    @Test
    fun exactDnsNameIsCaseInsensitive() {
        assertTrue(RelaySan.dnsMatches("relay.example.com", "relay.example.com"))
        assertTrue(RelaySan.dnsMatches("relay.example.com", "RELAY.Example.COM"))
        assertTrue(RelaySan.dnsMatches("relay.example.com", "relay.example.com."))
        assertFalse(RelaySan.dnsMatches("relay.example.com", "other.example.com"))
        assertFalse(RelaySan.dnsMatches("relay.example.com", "sub.relay.example.com"))
        assertFalse(RelaySan.dnsMatches("relay.example.com", ""))
    }

    @Test
    fun wildcardMatchesExactlyOneLeftMostLabel() {
        assertTrue(RelaySan.dnsMatches("a.example.com", "*.example.com"))
        assertTrue(RelaySan.dnsMatches("a.example.com", "*.EXAMPLE.com"))
        assertFalse(RelaySan.dnsMatches("example.com", "*.example.com"))
        assertFalse(RelaySan.dnsMatches("a.b.example.com", "*.example.com"))
        assertFalse(RelaySan.dnsMatches("a.example.org", "*.example.com"))
        assertFalse(RelaySan.dnsMatches(".example.com", "*.example.com"))
    }

    @Test
    fun wildcardIsStrictAboutShapeAndPunycode() {
        // wildcard only as the complete left-most label
        assertFalse(RelaySan.dnsMatches("ab.example.com", "a*.example.com"))
        assertFalse(RelaySan.dnsMatches("a.b.example.com", "*.*.example.com"))
        assertFalse(RelaySan.dnsMatches("a.b.example.com", "*.b.*.com"))
        // suffix needs at least two labels
        assertFalse(RelaySan.dnsMatches("a.com", "*.com"))
        // no wildcard match for punycode (xn--) presented labels
        assertFalse(RelaySan.dnsMatches("xn--bcher-kva.example.com", "*.example.com"))
        // presented host containing a wildcard never matches
        assertFalse(RelaySan.dnsMatches("*.example.com", "*.example.com"))
    }

    // ---- IP and mixed SAN matching

    @Test
    fun ipLiteralsMatchByteWiseOnly() {
        val v4 = RelayHost.parseIp("192.0.2.10")!!
        val v6 = RelayHost.parseIp("2001:db8::10")!!
        assertTrue(RelaySan.matches("192.0.2.10", emptyList(), listOf(v4)))
        assertTrue(RelaySan.matches("192.0.2.10", listOf("relay.example.com"), listOf(v4)))
        assertFalse(RelaySan.matches("192.0.2.11", emptyList(), listOf(v4)))
        assertTrue(RelaySan.matches("2001:db8::10", emptyList(), listOf(v6)))
        assertTrue(RelaySan.matches("2001:0db8:0:0:0:0:0:10", emptyList(), listOf(v6)))
        assertFalse(RelaySan.matches("2001:db8::11", emptyList(), listOf(v6)))
        // A DNS host never matches an IP SAN, and a text DNS SAN never matches an IP host.
        assertFalse(RelaySan.matches("relay.example.com", emptyList(), listOf(v4)))
        assertFalse(RelaySan.matches("192.0.2.10", listOf("192.0.2.10"), emptyList()))
        // IPv4-mapped IPv6 is a different 16-byte address; strict byte compare rejects it.
        val mapped = RelayHost.parseIp("::ffff:192.0.2.10")!!
        assertFalse(RelaySan.matches("192.0.2.10", emptyList(), listOf(mapped)))
        assertFalse(RelaySan.matches("::ffff:192.0.2.10", emptyList(), listOf(v4)))
        // Wildcards never apply to IP literals.
        assertFalse(RelaySan.matches("192.0.2.10", listOf("*"), emptyList()))
        assertFalse(RelaySan.matches("192.0.2.10", listOf("192.0.2.10"), emptyList()))
    }

    // ---- real certificate (generated with keytool, embedded in RelayTestCerts)

    @Test
    fun realCertificateSanVerification() {
        val cert = RelayTestCerts.certFromPem(RelayTestCerts.SERVER_PEM)
        val (dns, ips) = RelaySan.extractSans(cert)
        assertTrue(dns.any { it == "relay.example.com" })
        assertTrue(dns.any { it == "*.wild.example.com" })
        assertTrue(ips.size >= 2)

        assertTrue(RelaySan.verify(cert, "relay.example.com"))
        assertTrue(RelaySan.verify(cert, "RELAY.Example.COM"))
        assertTrue(RelaySan.verify(cert, "sub.wild.example.com"))
        assertTrue(RelaySan.verify(cert, "192.0.2.10"))
        assertTrue(RelaySan.verify(cert, "2001:db8::10"))

        assertFalse(RelaySan.verify(cert, "wild.example.com"))
        assertFalse(RelaySan.verify(cert, "a.b.wild.example.com"))
        assertFalse(RelaySan.verify(cert, "other.example.com"))
        assertFalse(RelaySan.verify(cert, "192.0.2.11"))
        assertFalse(RelaySan.verify(cert, "2001:db8::11"))

        try {
            RelaySan.verifyOrThrow(cert, "other.example.com")
            fail("expected SAN mismatch")
        } catch (e: CertificateException) {
            assertTrue(e.message!!.contains("other.example.com"))
        }
    }

    @Test
    fun trustManagerAcceptsValidChainAndRejectsMismatches() {
        val server = RelayTestCerts.certFromPem(RelayTestCerts.SERVER_PEM)
        val expired = RelayTestCerts.certFromPem(RelayTestCerts.SERVER_EXPIRED_PEM)

        // Correct CA + matching host passes both chain validation and the explicit SAN check.
        trustManager(RelayTestCerts.CA1_B64, "relay.example.com").checkServerTrusted(arrayOf(server), "ECDHE_ECDSA")
        trustManager(RelayTestCerts.CA1_B64, "192.0.2.10").checkServerTrusted(arrayOf(server), "ECDHE_ECDSA")
        trustManager(RelayTestCerts.CA1_B64, "sub.wild.example.com").checkServerTrusted(arrayOf(server), "ECDHE_ECDSA")

        // Right CA, wrong host: rejected by the explicit SAN check.
        assertRejected { trustManager(RelayTestCerts.CA1_B64, "other.example.com").checkServerTrusted(arrayOf(server), "ECDHE_ECDSA") }
        assertRejected { trustManager(RelayTestCerts.CA1_B64, "192.0.2.11").checkServerTrusted(arrayOf(server), "ECDHE_ECDSA") }

        // Wrong CA (CA2 trusted, leaf signed by CA1): rejected by chain validation even for the right host.
        assertRejected { trustManager(RelayTestCerts.CA2_B64, "relay.example.com").checkServerTrusted(arrayOf(server), "ECDHE_ECDSA") }

        // Right CA, right host, expired certificate: rejected by chain validation.
        assertRejected { trustManager(RelayTestCerts.CA1_B64, "relay.example.com").checkServerTrusted(arrayOf(expired), "ECDHE_ECDSA") }

        // Empty chain is rejected.
        assertRejected { trustManager(RelayTestCerts.CA1_B64, "relay.example.com").checkServerTrusted(emptyArray(), "ECDHE_ECDSA") }

        // Client certificates are not supported at all.
        assertRejected {
            trustManager(RelayTestCerts.CA1_B64, "relay.example.com").checkClientTrusted(arrayOf(server), "ECDHE_ECDSA")
        }
    }

    @Test
    fun trustManagerDelegatesExtendedOverloadsBeforeSanCheck() {
        val server = RelayTestCerts.certFromPem(RelayTestCerts.SERVER_PEM)
        val delegate = RecordingExtendedDelegate()
        val tm = RelayTrustManager(delegate, "relay.example.com")
        tm.checkServerTrusted(arrayOf(server), "ECDHE_ECDSA", null as Socket?)
        assertEquals(1, delegate.socketCalls)
        assertEquals(0, delegate.engineCalls)
        assertEquals(0, delegate.plainCalls)
        tm.checkServerTrusted(arrayOf(server), "ECDHE_ECDSA", null as SSLEngine?)
        assertEquals(1, delegate.engineCalls)

        val wrongHost = RelayTrustManager(RecordingExtendedDelegate(), "other.example.com")
        assertRejected { wrongHost.checkServerTrusted(arrayOf(server), "ECDHE_ECDSA", null as Socket?) }

        // A non-extended delegate falls back to the 2-argument validation on the 3-argument overloads.
        val plain = PlainDelegate()
        val wrapped = RelayTrustManager(plain, "relay.example.com")
        wrapped.checkServerTrusted(arrayOf(server), "ECDHE_ECDSA", null as Socket?)
        wrapped.checkServerTrusted(arrayOf(server), "ECDHE_ECDSA", null as SSLEngine?)
        assertEquals(2, plain.calls)
    }

    // ---- helpers

    private fun trustManager(caB64: String, host: String): RelayTrustManager {
        val ca = RelayTestCerts.certFromDer(Base64.getDecoder().decode(caB64))
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        ks.setCertificateEntry("relay-ca", ca)
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        val base = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        return RelayTrustManager(base, host)
    }

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected CertificateException")
        } catch (_: CertificateException) {
            // expected
        }
    }

    private class RecordingExtendedDelegate : X509ExtendedTrustManager() {
        var plainCalls = 0
        var socketCalls = 0
        var engineCalls = 0
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = throw CertificateException()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = throw CertificateException()
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            plainCalls++
        }
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            socketCalls++
        }
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
            engineCalls++
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class PlainDelegate : X509TrustManager {
        var calls = 0
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException()
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            calls++
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
