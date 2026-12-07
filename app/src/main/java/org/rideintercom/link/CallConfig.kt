package org.rideintercom.link

import org.webrtc.PeerConnection

internal data class CallConfig(
    val invitation: Invitation,
    val endpoints: List<Endpoint>,
    val iceServers: List<PeerConnection.IceServer>,
    val hosted: Boolean = false,
) {
    init { require(endpoints.isNotEmpty()) }

    companion object {
        fun iceServers(stun: String, turn: String, username: String, credential: String):
            List<PeerConnection.IceServer> = buildList {
            if (stun.isNotBlank()) {
                require(stun.startsWith("stun:") || stun.startsWith("stuns:")) { "STUN URI 格式錯誤" }
                add(PeerConnection.IceServer.builder(stun.trim()).createIceServer())
            }
            if (turn.isNotBlank()) {
                require(turn.startsWith("turn:") || turn.startsWith("turns:")) { "TURN URI 格式錯誤" }
                require(username.isNotBlank() && credential.isNotBlank()) { "請提供 TURN 帳號與短效憑證" }
                add(PeerConnection.IceServer.builder(turn.trim()).setUsername(username)
                    .setPassword(credential).createIceServer())
            }
        }
    }
}
