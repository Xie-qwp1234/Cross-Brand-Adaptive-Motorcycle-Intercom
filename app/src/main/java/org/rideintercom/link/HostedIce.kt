package org.rideintercom.link

import java.net.URI
import org.json.JSONArray
import org.webrtc.PeerConnection

internal class HostedIceServer(val urls: List<String>, val user: String, val credential: String) {
    fun native(): PeerConnection.IceServer = PeerConnection.IceServer.builder(urls)
        .setUsername(user).setPassword(credential).createIceServer()

    companion object {
        fun parse(servers: JSONArray?): List<HostedIceServer> {
            if (servers == null || servers.length() !in 1..4) return emptyList()
            return (0 until servers.length()).mapNotNull { index ->
                val server = servers.optJSONObject(index) ?: return@mapNotNull null
                val raw = server.optJSONArray("urls") ?: return@mapNotNull null
                if (raw.length() !in 1..8) return@mapNotNull null
                val urls = (0 until raw.length()).map { raw.optString(it) }
                val schemes = urls.map { validIceScheme(it) ?: return@mapNotNull null }
                val user = server.optString("username")
                val password = server.optString("credential")
                val turn = schemes.all { it == "turn" || it == "turns" }
                val stun = schemes.all { it == "stun" || it == "stuns" }
                if (!(stun && user.isEmpty() && password.isEmpty()) &&
                    !(turn && user.length in 1..128 && password.length in 1..128)) return@mapNotNull null
                HostedIceServer(urls, user, password)
            }
        }

        private fun validIceScheme(value: String): String? {
            if (value.length !in 1..256) return null
            val scheme = value.substringBefore(':')
            if (scheme !in setOf("stun", "stuns", "turn", "turns")) return null
            val endpoint = runCatching { URI("https://" + value.substringAfter(':')) }.getOrNull()
                ?: return null
            if (endpoint.host == null || endpoint.userInfo != null ||
                endpoint.rawPath.isNotEmpty() || endpoint.rawFragment != null ||
                (endpoint.port != -1 && endpoint.port !in 1..65535)) return null
            if (endpoint.rawQuery != null && (scheme.startsWith("stun") ||
                endpoint.rawQuery !in listOf("transport=udp", "transport=tcp"))) return null
            return scheme
        }
    }
}
