package org.rideintercom.link

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

private const val ORIGIN_BYTES = 22
private const val MESH_HEADER_BYTES = ORIGIN_BYTES + 3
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
    val remainingMs: Int = PEER_MEDIA_BUDGET_MS,
    val profile: Boolean = false,
) {
    val sequence: Int get() = ByteBuffer.wrap(payload).int

    fun afterQueue(elapsedMs: Long): MeshPacket? =
        if (elapsedMs >= remainingMs) null else copy(remainingMs = remainingMs - elapsedMs.coerceAtLeast(0).toInt())

    fun wire(): ByteArray {
        val flags = when {
            profile -> if (crossedInternet) 4 else 3
            presence -> 1
            crossedInternet -> 2
            else -> 0
        }
        return ByteBuffer.allocate(PEER_MESH_PACKET_BYTES)
            .put(origin.toByteArray(StandardCharsets.US_ASCII)).put(hops.toByte())
            .put(flags.toByte()).put(remainingMs.toByte()).put(payload).array()
    }

    fun profileName(): String? {
        if (!profile) return null
        val length = payload[Int.SIZE_BYTES].toInt() and 255
        if (length > RIDER_NAME_MAX_BYTES || length > payload.size - Int.SIZE_BYTES - 1) return null
        val encoded = ByteBuffer.wrap(payload, Int.SIZE_BYTES + 1, length)
        return runCatching { normalizeRiderName(Charsets.UTF_8.newDecoder().decode(encoded).toString()) }.getOrNull()
    }

    companion object {
        fun read(bytes: ByteArray): MeshPacket? {
            if (bytes.size != PEER_MESH_PACKET_BYTES) return null
            val origin = bytes.copyOfRange(0, ORIGIN_BYTES).toString(StandardCharsets.US_ASCII)
            val hops = bytes[ORIGIN_BYTES].toInt()
            val flags = bytes[ORIGIN_BYTES + 1].toInt()
            val remaining = bytes[ORIGIN_BYTES + 2].toInt() and 255
            if (!idPattern.matches(origin) || hops !in 1..PEER_MESH_HOPS || flags !in 0..4 ||
                remaining !in 1..PEER_MEDIA_BUDGET_MS) return null
            return MeshPacket(origin, hops, flags == 2 || flags == 4, flags == 1 || flags >= 3,
                bytes.copyOfRange(MESH_HEADER_BYTES, bytes.size), remaining, profile = flags >= 3)
        }

        fun profile(origin: String, sequence: Int, name: String): MeshPacket {
            val encoded = normalizeRiderName(name).toByteArray(Charsets.UTF_8)
            val payload = ByteBuffer.allocate(RIDE_PACKET_BYTES)
                .putInt(sequence).put(encoded.size.toByte()).put(encoded).array()
            return MeshPacket(origin, PEER_MESH_HOPS, false, true, payload, profile = true)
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
 * Every handset has the same forwarding rules. Radio topology beacons never cross the internet.
 * An Opus frame is decoded at its destination and is forwarded without re-encoding at a relay.
 */
internal class PeerMeshRouter(private val self: String) {
    private class Origin(var seenAt: Long) {
        var presenceAt: Long? = null
        var radioVoiceAt: Long? = null
        var name: String? = null
    }

    private class History {
        var presenceSequence: Int? = null
        var profileSequence: Int? = null
        var radioProfileSequence: Int? = null
        var radioSequence: Int? = null
        val voice = SerialWindow()
    }

    private val origins = mutableMapOf<String, Origin>()
    private val recentSerials = LinkedHashMap<String, History>(128, 0.75f, true)
    val riders: Set<String> get() = origins.keys
    var duplicatesOrOld = 0L
        private set

    fun riderName(rider: String): String? = origins[rider]?.name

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
        val history = recentSerials.getOrPut(packet.origin, ::History)
        if (recentSerials.size > 128) recentSerials.remove(recentSerials.keys.first())
        val current = origins[packet.origin]
        val sequence = packet.sequence
        val freshRadio = !packet.crossedInternet && !packet.presence && serialNewer(sequence, history.radioSequence)
        val name = packet.profileName()
        if (packet.profile) {
            if (name == null) return null
            val fresh = serialNewer(sequence, history.profileSequence)
            val firstRadioCopy = !packet.crossedInternet &&
                serialNewer(sequence, history.radioProfileSequence)
            if (!fresh && (sequence != history.profileSequence || !firstRadioCopy || current == null)) return null
            history.profileSequence = sequence
            if (firstRadioCopy) history.radioProfileSequence = sequence
        } else if (packet.presence) {
            if (!serialNewer(sequence, history.presenceSequence)) return null
            history.presenceSequence = sequence
        } else {
            if (freshRadio) {
                history.radioSequence = sequence
                current?.radioVoiceAt = now
            }
            // Prefer radio if it is still delivering current Opus samples, not just beacons.
            if (packet.crossedInternet && current?.radioVoiceAt?.let { now - it <= 250 } == true) return null
            if (!history.voice.accept(sequence)) {
                duplicatesOrOld++
                return null
            }
        }
        val origin = origins.getOrPut(packet.origin) { Origin(now) }
        if (packet.presence && !packet.profile) origin.presenceAt = now
        if (name != null) origin.name = name.ifBlank { null }
        if (freshRadio) origin.radioVoiceAt = now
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
        if (packet.crossedInternet || (packet.presence && !packet.profile) ||
            (!packet.profile && radioReachable(neighbor.rider, now))) return@mapNotNull null
        MeshForward(neighbor, packet.copy(crossedInternet = true))
    }

    fun radioReachable(rider: String, now: Long): Boolean =
        origins[rider]?.presenceAt?.let { now - it <= PRESENCE_TIMEOUT_MS } == true

}
