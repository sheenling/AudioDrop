package io.github.mkckr0.audio_share_app.service

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket

/**
 * The downlink source-port guard in NetClient must see the sender's port through Ktor's address
 * type. Ktor 3 wraps java.net.InetSocketAddress in its own class, so a `is java.net.InetSocketAddress`
 * test matches nothing and would silently drop every audio datagram.
 */
class KtorDatagramAddressTest {

    @Test
    fun downlinkSourcePortIsVisibleOnKtorAddress() = runBlocking {
        val selector = SelectorManager(Dispatchers.IO)
        try {
            val bound = aSocket(selector).udp().bind(InetSocketAddress("127.0.0.1", 0))
            val localPort = (bound.localAddress as InetSocketAddress).port
            assertTrue("bound port must not be 0", localPort > 0)

            val sender = DatagramSocket(0)
            try {
                val payload = byteArrayOf(1, 2, 3, 4)
                sender.send(
                    DatagramPacket(
                        payload,
                        payload.size,
                        java.net.InetAddress.getByName("127.0.0.1"),
                        localPort,
                    )
                )

                val datagram: Datagram = withTimeout(5_000) { bound.receive() }
                val from = datagram.address
                assertTrue("Ktor must wrap the JVM address, was ${from.javaClass}", from is InetSocketAddress)
                assertEquals(sender.localPort, (from as InetSocketAddress).port)
            } finally {
                sender.close()
                bound.close()
            }
        } finally {
            selector.close()
        }
    }
}
