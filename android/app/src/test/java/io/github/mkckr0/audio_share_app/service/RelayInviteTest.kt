package io.github.mkckr0.audio_share_app.service

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.util.Base64

class RelayInviteTest {

    @Test
    fun parsesValidInviteAndDecodesTokenForDisplay() {
        val token = RelayTestCerts.token(room = "living-room", id = "phone-7", pub = true, sub = true, iat = 1_700_000_000L, exp = 1_715_000_000L)
        val code = RelayTestCerts.inviteCode(host = "relay.example.com", port = 8443, token = token)
        val invite = RelayInviteParser.parse(code)

        assertEquals(1, invite.version)
        assertEquals("relay.example.com", invite.host)
        assertEquals(8443, invite.port)
        assertEquals(token, invite.token)
        assertEquals("living-room", invite.room)
        assertEquals("phone-7", invite.identity)
        assertTrue(invite.tokenPayload.canPublish)
        assertTrue(invite.tokenPayload.canSubscribe)
        assertEquals(1_700_000_000L, invite.tokenPayload.issuedAt)
        assertEquals(1_715_000_000L, invite.tokenPayload.expiresAt)

        val caDer = Base64.getDecoder().decode(RelayTestCerts.CA1_B64)
        assertArrayEquals(caDer, invite.caDer)
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(caDer).joinToString("") { "%02x".format(it) }
        assertEquals(expectedSha, invite.caSha256)
        assertEquals(8, invite.caFingerprintShort().split(' ').size)
        assertEquals(23, invite.caFingerprintShort().length) // 8 groups of 2 hex + 7 spaces
    }

    @Test
    fun tokenWithoutExpiryOrWithFalseRoles() {
        val token = RelayTestCerts.token(room = "r", id = "i", pub = false, sub = true, exp = null)
        val p = RelayInviteParser.parseTokenPayload(token)
        assertFalse(p.canPublish)
        assertTrue(p.canSubscribe)
        assertNull(p.expiresAt)
        assertEquals("r", p.room)
        assertEquals("i", p.identity)
    }

    @Test
    fun whitespaceInsidePastedCodeIsIgnored() {
        val code = RelayTestCerts.inviteCode()
        val pretty = code.chunked(40).joinToString("\r\n ")
        val invite = RelayInviteParser.parse(pretty)
        assertEquals("relay.example.com", invite.host)
        assertEquals(443, invite.port)
    }

    @Test
    fun hostIsNormalised() {
        val invite = RelayInviteParser.parse(RelayTestCerts.inviteCode(host = "Relay.Example.COM."))
        assertEquals("relay.example.com", invite.host)
        val v6 = RelayInviteParser.parse(RelayTestCerts.inviteCode(host = "[2001:DB8::10]"))
        assertEquals("2001:db8::10", v6.host)
        val v4 = RelayInviteParser.parse(RelayTestCerts.inviteCode(host = "192.0.2.10"))
        assertEquals("192.0.2.10", v4.host)
    }

    @Test
    fun malformedCodesAreRejectedWithMessages() {
        assertParseFails("") // empty
        assertParseFails("hello")
        assertParseFails("AD2." + RelayTestCerts.b64Url(RelayTestCerts.inviteJson().toByteArray()))
        assertParseFails("AD1.")
        assertParseFails("AD1.!!!not-base64!!!")
        // Valid base64url but not JSON
        assertParseFails("AD1." + RelayTestCerts.b64Url("not json".toByteArray()))
        // JSON array instead of object
        assertParseFails("AD1." + RelayTestCerts.b64Url("[1,2,3]".toByteArray()))
        // Wrong version
        assertParseFails(RelayTestCerts.inviteCode(version = 2))
        // Bad ports
        assertParseFails("AD1." + RelayTestCerts.b64Url(RelayTestCerts.inviteJson(port = 0).toByteArray()))
        assertParseFails("AD1." + RelayTestCerts.b64Url(RelayTestCerts.inviteJson(port = 65536).toByteArray()))
        assertParseFails("AD1." + RelayTestCerts.b64Url(("{\"v\":1,\"host\":\"a.example\",\"port\":443.5,\"ca\":\"" + RelayTestCerts.CA1_B64 + "\",\"token\":\"" + RelayTestCerts.token() + "\"}").toByteArray()))
        // Bad hosts
        assertParseFails(RelayTestCerts.inviteCode(host = ""))
        assertParseFails(RelayTestCerts.inviteCode(host = "*.example.com"))
        assertParseFails(RelayTestCerts.inviteCode(host = "1.2.3.999"))
        assertParseFails(RelayTestCerts.inviteCode(host = "bad host"))
        assertParseFails(RelayTestCerts.inviteCode(host = "-bad.example.com"))
        // CA that is not a certificate
        assertParseFails(RelayTestCerts.inviteCode(caB64 = Base64.getEncoder().encodeToString("not a certificate".toByteArray())))
        assertParseFails(RelayTestCerts.inviteCode(caB64 = "@@@not base64@@@"))
        // Token problems
        assertParseFails(RelayTestCerts.inviteCode(token = "xx1.abc.def"))
        assertParseFails(RelayTestCerts.inviteCode(token = "ad1.onlyonepart"))
        assertParseFails(RelayTestCerts.inviteCode(token = "ad1." + RelayTestCerts.b64Url("{}".toByteArray()) + "." + RelayTestCerts.b64Url("sig".toByteArray())))
        assertParseFails(RelayTestCerts.inviteCode(token = "ad1." + RelayTestCerts.b64Url("not json".toByteArray()) + "." + RelayTestCerts.b64Url("sig".toByteArray())))
    }

    @Test
    fun base64CodecMatchesJdk() {
        val rnd = java.util.Random(7)
        for (len in 0..40) {
            val data = ByteArray(len).also { rnd.nextBytes(it) }
            assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(data), B64Codec.encodeUrlNoPad(data))
            assertArrayEquals(data, B64Codec.decodeUrl(B64Codec.encodeUrlNoPad(data)))
            val std = Base64.getEncoder().encodeToString(data)
            assertEquals(std, B64Codec.encodeStd(data))
            assertArrayEquals(data, B64Codec.decodeStd(std))
            // Padding is tolerated as optional for standard base64
            assertArrayEquals(data, B64Codec.decodeStd(B64Codec.encodeUrlNoPad(data).replace('-', '+').replace('_', '/')))
        }
        // URL variant must not carry '='
        try {
            B64Codec.decodeUrl("YQ==")
            fail("padding should be rejected in base64url")
        } catch (_: IllegalArgumentException) {
        }
        try {
            B64Codec.decodeStd("YQ===")
            fail("triple padding should be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            B64Codec.decodeUrl("a")
            fail("length 1 mod 4 is invalid")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun certFromInviteMatchesIdentityVerification() {
        // The CA embedded in the invite is the same certificate the SAN tests verify against.
        val invite = RelayInviteParser.parse(RelayTestCerts.inviteCode())
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(invite.caDer))
        assertTrue(cert is java.security.cert.X509Certificate)
    }

    private fun assertParseFails(code: String) {
        try {
            RelayInviteParser.parse(code)
            fail("expected parse failure for: ${code.take(60)}")
        } catch (e: RelayInviteFormatException) {
            assertTrue(e.message!!.isNotEmpty())
            // Error messages must never echo the CA material or a token value.
            assertFalse(e.message!!.contains(RelayTestCerts.CA1_B64.take(24)))
            assertFalse(e.message!!.contains("ad1.eyJ"))
        }
    }
}
