package org.rideintercom.link

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

private const val ORIGIN_BYTES = 22
private const val MESH_HEADER_BYTES = ORIGIN_BYTES + 2
internal const val PEER_MESH_PACKET_BYTES = MESH_HEADER_BYTES + RIDE_PACKET_BYTES
internal const val PEER_MESH_HOPS = MAX_RIDE_PARTICIPANTS - 1
private const val PRESENCE_TIMEOUT_MS = 3_500L
private const val RIDER_TIMEOUT_MS = 6_000L

internal data class MeshPacket(
    val origin: String,
    val hops: Int,
    val crossedInternet: Boolean,
    val presence: Boolean,
    val payload: ByteArray,
) {
    val sequence: Int get() = ByteBuffer.wrap(payload).int

    fun wire(): ByteArray = ByteBuffer.allocate(PEER_MESH_PACKET_BYTES)
        .put(origin.toByteArray(StandardCharsets.US_ASCII)).put(hops.toByte())
        .put((if (presence) 1 else if (crossedInternet) 2 else 0).toByte()).put(payload).array()

    companion object {
        fun read(bytes: ByteArray): MeshPacket? {
            if (bytes.size != PEER_MESH_PACKET_BYTES) return null
            val origin = bytes.copyOfRange(0, ORIGIN_BYTES).toString(StandardCharsets.US_ASCII)
            val hops = bytes[ORIGIN_BYTES].toInt()
            val flags = bytes[ORIGIN_BYTES + 1].toInt()
            if (!idPattern.matches(origin) || hops !in 1..PEER_MESH_HOPS || flags !in 0..2) return null
            return MeshPacket(origin, hops, flags == 2, flags == 1, bytes.copyOfRange(MESH_HEADER_BYTES, bytes.size))
        }

        fun presence(origin: String, sequence: Int) = MeshPacket(
            origin, PEER_MESH_HOPS, false, true,
            ByteBuffer.allocate(RIDE_PACKET_BYTES).putInt(sequence).array(),
        )
    }
}

internal data class MeshNeighbor(val link: String, val rider: String, val path: RidePath)
internal data class MeshForward(val neighbor: MeshNeighbor, val packet: MeshPacket)

/**
 * Every handset has the same forwarding rules. RFCOMM presence never crosses the internet.
 * An Opus frame is decoded at its destination and is forwarded without re-encoding at a relay.
 */
internal class PeerMeshRouter(private val self: String) {
    private class Origin(var seenAt: Long) {
        var presenceAt: Long? = null
        var presenceSequence: Int? = null
        var radioVoiceAt: Long? = null
        var radioSequence: Int? = null
        var voiceSequence: Int? = null
    }

    private val origins = mutableMapOf<String, Origin>()
    val riders: Set<String> get() = origins.keys

    fun hasSeat(rider: String, neighbors: Collection<MeshNeighbor>): Boolean {
        val occupied = origins.keys + neighbors.map { it.rider }
        return rider != self && (rider in occupied || occupied.size < MAX_RIDE_PARTICIPANTS - 1)
    }

    fun expire(now: Long) {
        origins.entries.removeAll { (_, origin) -> now - origin.seenAt > RIDER_TIMEOUT_MS }
    }

    /** Returns null for duplicates, frames on an unauthorized path, and over-capacity sources. */
    fun receive(
        packet: MeshPacket, from: MeshNeighbor, neighbors: Collection<MeshNeighbor>, now: Long,
    ): List<MeshForward>? {
        if (!hasSeat(packet.origin, neighbors) ||
            (from.path == RidePath.INTERNET && !packet.crossedInternet)) return null
        val origin = origins.getOrPut(packet.origin) { Origin(now) }
        val sequence = packet.sequence
        if (packet.presence) {
            if (!newer(sequence, origin.presenceSequence)) return null
            origin.presenceSequence = sequence
            origin.presenceAt = now
        } else {
            if (!packet.crossedInternet && newer(sequence, origin.radioSequence)) {
                origin.radioSequence = sequence
                origin.radioVoiceAt = now
            }
            // Prefer radio if it is still delivering current Opus samples, not just beacons.
            if (packet.crossedInternet && origin.radioVoiceAt?.let { now - it <= 250 } == true) return null
            if (!newer(sequence, origin.voiceSequence)) return null
            origin.voiceSequence = sequence
        }
        origin.seenAt = now
        if (packet.hops <= 1) return emptyList()
        return routes(packet.copy(hops = packet.hops - 1), from.link, neighbors, now)
    }

    fun originate(packet: MeshPacket, neighbors: Collection<MeshNeighbor>, now: Long): List<MeshForward> =
        routes(packet, null, neighbors, now)

    private fun routes(
        packet: MeshPacket, incoming: String?, neighbors: Collection<MeshNeighbor>, now: Long,
    ): List<MeshForward> = neighbors.mapNotNull { neighbor ->
        if (neighbor.link == incoming || neighbor.rider == packet.origin) return@mapNotNull null
        if (neighbor.path == RidePath.BLUETOOTH) return@mapNotNull MeshForward(neighbor, packet)
        if (packet.presence || packet.crossedInternet || radioReachable(neighbor.rider, now)) return@mapNotNull null
        MeshForward(neighbor, packet.copy(crossedInternet = true))
    }

    fun radioReachable(rider: String, now: Long): Boolean =
        origins[rider]?.presenceAt?.let { now - it <= PRESENCE_TIMEOUT_MS } == true

    private fun newer(value: Int, last: Int?): Boolean = last == null || value - last > 0
}
