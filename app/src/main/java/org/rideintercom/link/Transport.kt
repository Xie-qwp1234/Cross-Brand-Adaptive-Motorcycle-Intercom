package org.rideintercom.link

import java.net.URI
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ServerHandshake

enum class TransportKind { NATIVE_HEADSET, WIFI_DIRECT, HOTSPOT, LOCAL_LAN, WIFI_AWARE, INTERNET, EXPERIMENTAL_MESH }

data class Endpoint(val kind: TransportKind, val address: String) {
    val local: Boolean get() = kind != TransportKind.INTERNET

    init {
        val uri = URI(address)
        require(uri.host != null && uri.userInfo == null && uri.fragment == null && (uri.port == -1 || uri.port in 1..65535)) { "訊號端點格式錯誤" }
        if (local) {
            val octets = uri.host.split('.').mapNotNull(String::toIntOrNull)
            val privateAddress = octets.size == 4 && octets.all { it in 0..255 } &&
                (octets[0] == 10 || octets[0] == 127 ||
                    (octets[0] == 172 && octets[1] in 16..31) ||
                    (octets[0] == 192 && octets[1] == 168) ||
                    (octets[0] == 169 && octets[1] == 254))
            require(kind in localKinds && uri.scheme == "ws" && privateAddress &&
                uri.host == octets.joinToString(".")) { "離線端點須使用 ws:// 與私有 IPv4" }
        } else {
            require(uri.scheme == "wss") { "網際網路訊號端點須使用 wss://" }
        }
    }

    companion object {
        private val localKinds = setOf(TransportKind.WIFI_DIRECT, TransportKind.HOTSPOT, TransportKind.LOCAL_LAN)
    }
}

sealed interface TransportEvent {
    data object Open : TransportEvent
    data class Message(val text: String) : TransportEvent
    data class Closed(val reason: String) : TransportEvent
}

/** Bearer adapter for a phone WebRTC session. The media connection stays separate from signaling. */
interface Transport : AutoCloseable {
    val endpoint: Endpoint
    fun connect(onEvent: (TransportEvent) -> Unit)
    fun send(message: String): Boolean
}

internal class WebSocketTransport(
    override val endpoint: Endpoint,
    private val client: okhttp3.OkHttpClient,
) : Transport {
    init { require(!endpoint.local) }

    private var socket: okhttp3.WebSocket? = null

    override fun connect(onEvent: (TransportEvent) -> Unit) {
        socket = client.newWebSocket(okhttp3.Request.Builder().url(endpoint.address).build(),
            object : okhttp3.WebSocketListener() {
                override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) =
                    onEvent(TransportEvent.Open)

                override fun onMessage(webSocket: okhttp3.WebSocket, text: String) =
                    onEvent(TransportEvent.Message(text))

                override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                    onEvent(TransportEvent.Closed("訊號連線關閉（$code）"))
                }

                override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
                    onEvent(TransportEvent.Closed("無法維持訊號連線"))
                }
            })
    }

    override fun send(message: String): Boolean = socket?.send(message) == true

    override fun close() {
        socket?.cancel()
        socket = null
    }
}

/** Deliberate cleartext exception. The service supplies a direct-link-bound socket. */
internal class LocalWebSocketTransport(
    override val endpoint: Endpoint,
    private val socketProvider: () -> Socket,
) : Transport {
    init { require(endpoint.local) }

    private var socket: Socket? = null
    private var client: WebSocketClient? = null
    private val finished = AtomicBoolean()

    override fun connect(onEvent: (TransportEvent) -> Unit) {
        fun failed(message: String) {
            if (finished.compareAndSet(false, true)) onEvent(TransportEvent.Closed(message))
        }
        try {
            val route = socketProvider()
            socket = route
            val websocket = object : WebSocketClient(URI(endpoint.address), Draft_6455(emptyList(), MAX_WIRE_BYTES),
                emptyMap(), 5_000) {
                override fun onOpen(handshake: ServerHandshake) = onEvent(TransportEvent.Open)
                override fun onMessage(message: String) = onEvent(TransportEvent.Message(message))
                override fun onClose(code: Int, reason: String, remote: Boolean) = failed("離線訊號已關閉")
                override fun onError(ex: Exception) = failed("離線訊號連線失敗")
            }
            client = websocket
            websocket.setSocket(route)
            websocket.connectionLostTimeout = 15
            websocket.connect()
        } catch (_: Exception) {
            failed("離線訊號端點沒有可用的直連路由")
            close()
        }
    }

    override fun send(message: String): Boolean {
        val active = client?.takeIf { it.isOpen } ?: return false
        return runCatching { active.send(message) }.isSuccess
    }

    override fun close() {
        finished.set(true)
        runCatching { client?.close() }
        runCatching { socket?.close() }
        client = null
        socket = null
    }
}

/** Failed joins try the next bearer. The count starts over after a stable session. */
internal fun retryStep(failures: Int, endpointCount: Int): Pair<Int, Long> {
    val rounds = (failures / endpointCount).coerceIn(0, 4)
    return failures % endpointCount to (750L shl rounds)
}
