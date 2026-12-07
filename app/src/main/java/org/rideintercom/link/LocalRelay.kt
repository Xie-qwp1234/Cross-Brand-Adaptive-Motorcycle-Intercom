package org.rideintercom.link

import kotlinx.coroutines.CompletableDeferred
import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.net.InetSocketAddress

internal class LocalRelay(port: Int = RELAY_PORT) : WebSocketServer(
    InetSocketAddress(port), 1, listOf(Draft_6455(emptyList(), MAX_WIRE_BYTES)),
) {
    val ready = CompletableDeferred<Unit>()
    private data class Member(val room: String, val id: String)
    private val members = mutableMapOf<WebSocket, Member>()
    private val clients = mutableSetOf<WebSocket>()

    init {
        isReuseAddr = true
        connectionLostTimeout = 20
    }

    override fun onStart() { ready.complete(Unit) }

    @Synchronized
    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        val local = conn.localSocketAddress?.address
        val remote = conn.remoteSocketAddress?.address
        when {
            local == null || remote == null || !verifiedLocalRelayPeer(local, remote) -> conn.close(1008, "local links only")
            clients.size >= 24 -> conn.close(1008, "server full")
            else -> clients.add(conn)
        }
    }

    @Synchronized
    override fun onMessage(conn: WebSocket, message: String) {
        if (conn !in clients) return
        if (message.length > MAX_WIRE_BYTES) {
            conn.close(1009, "message too large")
            return
        }
        val json = runCatching { JSONObject(message) }.getOrNull() ?: return
        when (json.optString("type")) {
            "join" -> {
                if (conn in members) return
                val room = json.optString("room")
                val id = json.optString("id")
                val roomMembers = members.values.filter { it.room == room }
                when {
                    !idPattern.matches(room) || !idPattern.matches(id) -> conn.close(1008, "invalid join")
                    roomMembers.any { it.id == id } -> conn.close(1008, "duplicate id")
                    roomMembers.size >= MAX_PARTICIPANTS -> {
                        send(conn, JSONObject().put("type", "error").put("code", "room_full"))
                    }
                    else -> {
                        members[conn] = Member(room, id)
                        send(conn, JSONObject().put("type", "joined"))
                    }
                }
            }
            "signal" -> {
                val member = members[conn] ?: return
                val frame = SignalFrame.parse(json) ?: return
                if (frame.sender != member.id) return
                members.forEach { (socket, destination) ->
                    if (socket !== conn && destination.room == member.room &&
                        (frame.recipient == "*" || frame.recipient == destination.id)) send(socket, frame.json())
                }
            }
        }
    }

    @Synchronized
    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
        clients.remove(conn)
        val left = members.remove(conn) ?: return
        val event = JSONObject().put("type", "left").put("id", left.id)
        members.forEach { (socket, member) -> if (member.room == left.room) send(socket, event) }
    }

    private fun send(socket: WebSocket, message: JSONObject) {
        if (socket.isOpen) runCatching { socket.send(message.toString()) }
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        if (conn == null) ready.completeExceptionally(ex) else conn.close()
    }
}
