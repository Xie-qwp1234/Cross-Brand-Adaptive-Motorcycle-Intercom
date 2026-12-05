package org.rideintercom.link

import java.net.URI

enum class TransportKind { NATIVE_HEADSET, WIFI_DIRECT, HOTSPOT, LOCAL_LAN, WIFI_AWARE, INTERNET, EXPERIMENTAL_MESH }

data class Endpoint(val kind: TransportKind, val address: String) {
    val local: Boolean get() = kind != TransportKind.INTERNET

    init {
        val uri = URI(address)
        require(uri.host != null && uri.userInfo == null && uri.fragment == null) { "訊號端點格式錯誤" }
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

/** Failed joins try the next bearer. The count starts over after a stable session. */
internal fun retryStep(failures: Int, endpointCount: Int): Pair<Int, Long> {
    val rounds = (failures / endpointCount).coerceIn(0, 4)
    return failures % endpointCount to (750L shl rounds)
}
