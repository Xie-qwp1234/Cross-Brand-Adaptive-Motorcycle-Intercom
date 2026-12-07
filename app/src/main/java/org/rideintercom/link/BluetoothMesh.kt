package org.rideintercom.link

import java.nio.charset.StandardCharsets

internal const val MAX_BLUETOOTH_HOPS = 4
internal const val MESH_CONTROL_BYTES = 1 + MAX_RIDE_PARTICIPANTS * 22
internal const val MESH_VOICE_TAG: Byte = 1
internal const val MESH_ROSTER_TAG: Byte = 2

/** The authenticated path is ordered from the room host to the inviting handset. */
internal fun extendMeshPath(parent: List<String>, self: String): List<String>? {
    if (parent.isEmpty() || parent.size > MAX_BLUETOOTH_HOPS || self in parent ||
        parent.distinct().size != parent.size || parent.any { !idPattern.matches(it) }) return null
    return parent + self
}

internal fun encodeMeshRoster(riders: List<String>): ByteArray =
    byteArrayOf(MESH_ROSTER_TAG) + riders.joinToString("").toByteArray(StandardCharsets.US_ASCII)

internal fun decodeMeshRoster(frame: ByteArray): List<String>? {
    if (frame.isEmpty() || frame[0] != MESH_ROSTER_TAG || frame.size > MESH_CONTROL_BYTES ||
        (frame.size - 1) % 22 != 0) return null
    val riders = frame.copyOfRange(1, frame.size).toString(StandardCharsets.US_ASCII).chunked(22)
    return riders.takeIf { it.all(idPattern::matches) && it.distinct().size == it.size }
}

/**
 * Each ordered request starts with the next router and then lists its descendants.
 * A seat may be shared with that rider's dormant internet connection.
 */
internal fun allocateMeshSeats(
    requests: Map<String, List<String>>,
    internetRiders: Set<String>,
    previous: Map<String, List<String>>,
): Map<String, List<String>> {
    val occupied = internetRiders.toMutableSet()
    val claimed = mutableSetOf<String>()
    val grants = linkedMapOf<String, MutableList<String>>()

    // Keep rooted routes stable before admitting brand-new requests. A child needs its own seat first.
    fun offer(branch: String, rider: String) {
        if (rider in claimed || (rider !in occupied && occupied.size >= MAX_RIDE_PARTICIPANTS - 1)) return
        grants.getOrPut(branch) { mutableListOf() }.add(rider)
        claimed.add(rider)
        occupied.add(rider)
    }

    for ((branch, request) in requests) {
        val child = request.firstOrNull() ?: continue
        if (child in previous[branch].orEmpty()) offer(branch, child)
    }
    for ((branch, request) in requests) {
        if (branch in grants) {
            for (rider in previous[branch].orEmpty()) {
                if (rider in request) offer(branch, rider)
            }
        }
    }
    for ((branch, request) in requests) {
        val child = request.firstOrNull() ?: continue
        if (branch !in grants) offer(branch, child)
        if (branch in grants) for (rider in request.drop(1)) offer(branch, rider)
    }
    return grants
}

/** A forwarder may grant a downstream branch only seats announced by its own parent. */
internal fun splitMeshSeats(requests: Map<String, List<String>>, parentGrant: Set<String>): Map<String, List<String>> {
    val available = parentGrant.toMutableSet()
    return buildMap {
        for ((branch, request) in requests) {
            val child = request.firstOrNull() ?: continue
            if (child !in available) continue
            put(branch, request.filter { available.remove(it) })
        }
    }
}
