package org.rideintercom

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class SessionMode {
    PEER_MESH, RIDE_HOST, RIDE_JOIN, PROBE, INTERNET, LOCAL_JOIN, HOTSPOT_HOST, DIRECT_HOST, DIRECT_JOIN;

    val rideRoom: Boolean get() = this == PEER_MESH || this == RIDE_HOST || this == RIDE_JOIN
}

data class PeerQuality(
    val id: String,
    val connection: String,
    val roundTripMs: Double? = null,
    val jitterMs: Double? = null,
    val lossPercent: Double? = null,
    val receivedPackets: Long? = null,
    val path: String? = null,
    val displayName: String? = null,
)

data class DirectDevice(val name: String, val address: String)

data class IntercomState(
    val active: Boolean = false,
    val mode: SessionMode? = null,
    val message: String = "待機",
    val route: String = "—",
    val microphone: String = "—",
    val speaker: String = "—",
    val microphoneLevel: Int? = null,
    val sampledSeconds: Long = 0,
    val effects: String = "—",
    val muted: Boolean = false,
    val peers: List<PeerQuality> = emptyList(),
    val localDetails: String? = null,
    val internetStatus: String? = null,
    val bluetoothStatus: String? = null,
    val directDevices: List<DirectDevice> = emptyList(),
    val rideInternetAvailable: Boolean = false,
    val invitation: String? = null,
    val localPeerId: String? = null,
    val displayName: String = "",
    val localPeerCount: Int = 0,
    val signalingPath: String? = null,
)

object SessionStatus {
    private val mutable = MutableStateFlow(IntercomState())
    val state = mutable.asStateFlow()
    fun set(state: IntercomState) { mutable.value = state }
    fun update(transform: (IntercomState) -> IntercomState) { mutable.update(transform) }
}
