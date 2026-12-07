package org.rideintercom.link

import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTransportPolicyTest {
    @Test fun cleartextIsLimitedToDirectPrivateSubnets() {
        fun ip(address: String) = InetAddress.getByName(address)
        assertTrue(samePrivateSubnet(ip("192.168.49.2"), ip("192.168.49.1"), 24))
        assertFalse(samePrivateSubnet(ip("192.168.49.2"), ip("192.168.50.1"), 24))
        assertFalse(samePrivateSubnet(ip("192.168.49.2"), ip("192.168.50.1"), 0))
        assertFalse(samePrivateSubnet(ip("8.8.8.2"), ip("8.8.8.1"), 24))
        assertTrue(verifiedLocalRelayPeer(ip("127.0.0.1"), ip("127.0.0.1")))
        assertFalse(verifiedLocalRelayPeer(ip("127.0.0.1"), ip("192.168.49.1")))
    }

    @Test fun directLocalAdapterConnectsToInAppRelayWithoutGlobalCleartextOptIn() = runBlocking {
        val relay = LocalRelay(0)
        relay.start()
        try {
            withTimeout(5_000) { relay.ready.await() }
            val endpoint = Endpoint(TransportKind.LOCAL_LAN, "ws://127.0.0.1:${relay.port}")
            LocalWebSocketTransport(endpoint) { Socket(Proxy.NO_PROXY) }.use { transport ->
                val events = LinkedBlockingQueue<TransportEvent>()
                transport.connect { events.add(it) }
                assertEquals(TransportEvent.Open, events.poll(5, TimeUnit.SECONDS))
                assertTrue(transport.send(JSONObject().put("type", "join").put("room", newId())
                    .put("id", newId()).toString()))
                val result = events.poll(5, TimeUnit.SECONDS) as TransportEvent.Message
                assertEquals("joined", JSONObject(result.text).getString("type"))
            }
        } finally {
            relay.stop(1_000)
        }
    }

    @Test fun internetCannotUseTheLocalCleartextAdapterOrWsEndpoint() {
        assertThrows(IllegalArgumentException::class.java) {
            Endpoint(TransportKind.INTERNET, "ws://relay.example.org/signal")
        }
        val tls = Endpoint(TransportKind.INTERNET, "wss://relay.example.org/signal")
        assertThrows(IllegalArgumentException::class.java) {
            LocalWebSocketTransport(tls) { error("must not open a socket") }
        }
    }
}
