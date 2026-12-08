package org.rideintercom.link

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerMeshRouterTest {
    @Test fun nearbyGroupContinuesOverBluetoothWhenTheFirstPhoneLeavesAndCanBridgeBack() {
        val mesh = SimulatedMesh("A", "B", "C", "D", "E")
        mesh.add("A", "B", RidePath.BLUETOOTH)
        mesh.add("B", "C", RidePath.BLUETOOTH)
        mesh.add("C", "D", RidePath.BLUETOOTH)
        mesh.add("D", "E", RidePath.BLUETOOTH)
        mesh.beacons(1_000)
        assertEquals(setOf("B", "C", "D", "E"), mesh.voice("A", 0, 1_300).keys)

        mesh.remove("A", "B", RidePath.BLUETOOTH)
        mesh.beacons(5_000)
        val offline = mesh.voice("E", 1, 5_300)
        assertEquals(setOf("B", "C", "D"), offline.keys)
        assertTrue(offline.values.none { it })

        // Only A and B have data service. C, D, and E stay Bluetooth-only.
        mesh.add("A", "B", RidePath.INTERNET)
        val toA = mesh.voice("E", 2, 5_610)
        assertEquals(mapOf("B" to false, "C" to false, "D" to false, "A" to true), toA)
        assertEquals(mapOf("B" to true, "C" to true, "D" to true, "E" to true),
            mesh.voice("A", 3, 5_920))

        // Any other online neighbor can replace the bridge without rehosting the room.
        mesh.remove("A", "B", RidePath.INTERNET)
        mesh.add("A", "D", RidePath.INTERNET)
        assertEquals(setOf("A", "B", "D", "E"), mesh.voice("C", 4, 6_230).keys)
    }

    @Test fun cyclesAndTwoOnlineBridgesDoNotReplayAudioOrReplaceBluetoothInsideTheGroup() {
        val mesh = SimulatedMesh("A", "B", "C", "D")
        mesh.add("B", "C", RidePath.BLUETOOTH)
        mesh.add("C", "D", RidePath.BLUETOOTH)
        mesh.add("D", "B", RidePath.BLUETOOTH)
        mesh.add("A", "B", RidePath.INTERNET)
        mesh.add("A", "D", RidePath.INTERNET)
        mesh.add("B", "D", RidePath.INTERNET)
        mesh.beacons(1_000)
        assertEquals(mapOf("A" to true, "B" to false, "D" to false), mesh.voice("C", 0, 1_500))
        assertEquals(mapOf("B" to true, "C" to true, "D" to true), mesh.voice("A", 0, 1_800))
        assertTrue(mesh.voice("A", 0, 1_850).isEmpty())
    }

    @Test fun staleRadioAudioAllowsWanFallbackEvenBeforeTheRiderExpires() {
        val self = newId()
        val remote = newId()
        val router = PeerMeshRouter(self)
        val radio = MeshNeighbor("radio", remote, RidePath.BLUETOOTH)
        val wan = MeshNeighbor("wan", remote, RidePath.INTERNET)
        val neighbors = listOf(radio, wan)
        val voice = voicePacket(remote, 0)
        assertTrue(router.receive(voice, radio, neighbors, 1_000) != null)
        val relayed = voicePacket(remote, 1).copy(crossedInternet = true)
        assertNull(router.receive(relayed, wan, neighbors, 1_150))
        assertTrue(router.receive(relayed, wan, neighbors, 1_300) != null)
        assertNull(router.receive(relayed, wan, neighbors, 1_310))
        assertNull(router.receive(voicePacket(self, 2), radio, neighbors, 1_400))
    }

    @Test fun expiryDoesNotForgetSerialsAndEveryQueueConsumesTheSameBudget() {
        val local = newId()
        val remote = newId()
        val router = PeerMeshRouter(local)
        val edge = MeshNeighbor("radio", remote, RidePath.BLUETOOTH)
        val packet = voicePacket(remote, 7)
        assertTrue(router.receive(packet, edge, listOf(edge), 0) != null)
        router.expire(7_000)
        assertTrue(router.riders.isEmpty())
        assertNull(router.receive(packet, edge, listOf(edge), 7_010))
        assertTrue(router.riders.isEmpty())
        val remaining = packet.afterQueue(40)?.afterQueue(50)
        assertEquals(50, remaining?.remainingMs)
        assertEquals(50, MeshPacket.read(checkNotNull(remaining).wire())?.remainingMs)
        assertNull(remaining.afterQueue(50))
    }

    @Test fun limitsSourcesAndValidatesPacketAndNamespace() {
        val router = PeerMeshRouter(newId())
        val riders = List(MAX_RIDE_PARTICIPANTS - 1) { newId() }
        val neighbors = riders.mapIndexed { i, rider -> MeshNeighbor("$i", rider, RidePath.BLUETOOTH) }
        assertFalse(router.hasSeat(newId(), neighbors))
        assertTrue(router.hasSeat(riders.first(), neighbors))
        val wire = MeshPacket.presence(riders.first(), 7).wire()
        assertEquals(7, MeshPacket.read(wire)?.sequence)
        assertNull(MeshPacket.read(wire.copyOf(wire.size - 1)))
        assertNull(MeshPacket.read(MeshPacket.presence(riders.first(), 7).copy(hops = 0).wire()))
        val invite = Invitation.create()
        assertNotEquals(invite.rideSignalingRoom(), invite.rideSignalingRoom(distributed = true))
    }

    @Test fun customNamesTraverseBluetoothAndOneInternetBridgeAndRefreshDuringTheCall() {
        val mesh = SimulatedMesh("A", "B", "C", "D", "E")
        mesh.add("A", "B", RidePath.BLUETOOTH)
        mesh.add("B", "C", RidePath.INTERNET)
        mesh.add("C", "D", RidePath.BLUETOOTH)
        mesh.add("C", "E", RidePath.INTERNET)
        mesh.profile("A", " 山路🏍️ ", 0, 1_000)
        assertEquals("山路🏍️", mesh.name("B", "A"))
        assertEquals("山路🏍️", mesh.name("D", "A"))
        assertFalse(mesh.radioReachable("D", "A", 1_100))
        assertNull(mesh.name("E", "A"))
        mesh.profile("A", "改名", 1, 2_000)
        mesh.profile("A", "舊名", 0, 2_100)
        assertEquals("改名", mesh.name("D", "A"))
        mesh.profile("A", "", 2, 3_000)
        assertNull(mesh.name("D", "A"))
        assertTrue(mesh.hasRider("D", "A"))
        mesh.expire(9_001)
        assertFalse(mesh.hasRider("D", "A"))
    }

    @Test fun profileWireKeepsUtf8WholeAndRejectsMalformedNames() {
        val rider = newId()
        val packet = MeshPacket.profile(rider, 7, "\u202E" + "騎".repeat(22))
        val decoded = checkNotNull(MeshPacket.read(packet.copy(crossedInternet = true).wire()))
        assertEquals("騎".repeat(21), decoded.profileName())
        assertTrue(decoded.presence && decoded.profile && decoded.crossedInternet)
        assertNull(MeshPacket.read(MeshPacket.presence(rider, 7).wire())?.profileName())
        decoded.payload[4] = 1
        decoded.payload[5] = 0xff.toByte()
        assertNull(decoded.profileName())
        decoded.payload[4] = 65
        assertNull(decoded.profileName())
    }

    companion object {
        private fun voicePacket(origin: String, sequence: Int) =
            MeshPacket(origin, PEER_MESH_HOPS, crossedInternet = false, presence = false,
                ByteBuffer.allocate(RIDE_PACKET_BYTES).putInt(sequence).array())
    }

    private class SimulatedMesh(vararg labels: String) {
        private data class Edge(val a: String, val b: String, val path: RidePath) {
            val link = "$a-$b-$path"
        }

        private val ids = labels.associateWith { newId() }
        private val routers = ids.mapValues { PeerMeshRouter(it.value) }
        private val edges = mutableListOf<Edge>()
        private var beacon = 0

        fun add(a: String, b: String, path: RidePath) { edges.add(Edge(a, b, path)) }
        fun remove(a: String, b: String, path: RidePath) { edges.remove(Edge(a, b, path)) }

        private fun adjacent(label: String) = edges.mapNotNull { edge ->
            val other = when (label) {
                edge.a -> edge.b
                edge.b -> edge.a
                else -> return@mapNotNull null
            }
            MeshNeighbor(edge.link, ids.getValue(other), edge.path)
        }

        fun beacons(now: Long) {
            for ((label, rider) in ids) transmit(label, MeshPacket.presence(rider, beacon), now)
            beacon++
        }

        fun profile(label: String, name: String, sequence: Int, now: Long) {
            transmit(label, MeshPacket.profile(ids.getValue(label), sequence, name), now)
        }

        fun name(observer: String, rider: String) = routers.getValue(observer).riderName(ids.getValue(rider))
        fun hasRider(observer: String, rider: String) = ids.getValue(rider) in routers.getValue(observer).riders
        fun radioReachable(observer: String, rider: String, now: Long) =
            routers.getValue(observer).radioReachable(ids.getValue(rider), now)
        fun expire(now: Long) = routers.values.forEach { it.expire(now) }

        fun voice(label: String, sequence: Int, now: Long): Map<String, Boolean> =
            transmit(label, voicePacket(ids.getValue(label), sequence), now)

        private fun transmit(from: String, packet: MeshPacket, now: Long): Map<String, Boolean> {
            val pending = ArrayDeque<Pair<String, MeshForward>>()
            fun queue(label: String, forwards: List<MeshForward>) { forwards.forEach { pending.addLast(label to it) } }
            queue(from, routers.getValue(from).originate(packet, adjacent(from), now))
            val delivered = linkedMapOf<String, Boolean>()
            var transmissions = 0
            while (pending.isNotEmpty()) {
                assertTrue("Flood exceeded its bounds", ++transmissions < 200)
                val (sender, forward) = pending.removeFirst()
                val label = ids.entries.single { it.value == forward.neighbor.rider }.key
                val incoming = forward.neighbor.copy(rider = ids.getValue(sender))
                val next = routers.getValue(label).receive(forward.packet, incoming, adjacent(label), now) ?: continue
                if (!packet.presence) assertNull("Duplicate playout", delivered.put(label, forward.packet.crossedInternet))
                queue(label, next)
            }
            return delivered
        }
    }
}
