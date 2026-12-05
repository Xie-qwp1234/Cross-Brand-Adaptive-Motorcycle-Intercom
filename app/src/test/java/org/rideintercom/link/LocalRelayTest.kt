package org.rideintercom.link

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class LocalRelayTest {
    @Test fun phoneRelayForwardsEncryptedMessagesAndLimitsMembership() = runBlocking {
        val relay = LocalRelay(port = 0)
        val clients = mutableListOf<Client>()
        val invitation = Invitation.create()
        try {
            relay.start()
            withTimeout(5_000) { relay.ready.await() }
            val address = URI("ws://127.0.0.1:${relay.port}")
            repeat(5) {
                val client = Client(address)
                clients.add(client)
                assertTrue(client.connectBlocking(5, TimeUnit.SECONDS))
                client.send(JSONObject().put("type", "join").put("room", invitation.room)
                    .put("id", client.id).toString())
            }
            clients.take(4).forEach { assertEquals("joined", it.next().optString("type")) }
            assertEquals("room_full", clients.last().next().optString("code"))

            val frame = invitation.cipher().seal(clients[0].id, clients[1].id,
                JSONObject().put("kind", "hello"))
            clients[0].send(frame.json().toString())
            val delivered = SignalFrame.parse(clients[1].next())!!
            assertEquals("hello", invitation.cipher().open(delivered, clients[1].id)?.optString("kind"))

            clients[1].closeBlocking()
            val left = clients[2].next()
            assertEquals("left", left.optString("type"))
            assertEquals(clients[1].id, left.optString("id"))
        } finally {
            clients.forEach { it.close() }
            relay.stop(1_000)
        }
    }

    private class Client(address: URI) : WebSocketClient(address) {
        val id = newId()
        private val inbox = LinkedBlockingQueue<JSONObject>()
        override fun onOpen(handshake: ServerHandshake) = Unit
        override fun onMessage(message: String) { inbox.add(JSONObject(message)) }
        override fun onClose(code: Int, reason: String, remote: Boolean) = Unit
        override fun onError(ex: Exception) = Unit
        fun next(): JSONObject = checkNotNull(inbox.poll(5, TimeUnit.SECONDS)) { "No relay frame received" }
    }
}
