package org.rideintercom.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothMeshTest {
    @Test fun authenticPathRejectsCyclesAndStopsAtFourHops() {
        val riders = List(6) { newId() }
        val path = riders.take(4)
        assertEquals(riders.take(5), extendMeshPath(path, riders[4]))
        assertNull(extendMeshPath(riders.take(5), riders[5]))
        assertNull(extendMeshPath(path, riders[1]))
        assertNull(extendMeshPath(listOf(riders[0], riders[0]), riders[1]))
    }

    @Test fun threeBluetoothBranchesCanUseAllSixteenRoomSeats() {
        val branches = (1..3).associate { index -> "link-$index" to List(5) { newId() } }
        val allocated = allocateMeshSeats(branches, emptySet(), emptyMap())
        assertEquals(branches, allocated)
        assertEquals(MAX_RIDE_PARTICIPANTS - 1, allocated.values.flatten().toSet().size)

        val subtree = allocated.getValue("link-1")
        val downstream = mapOf("relay" to subtree.subList(1, 4), "leaf" to subtree.subList(4, 5))
        val childGrants = splitMeshSeats(downstream, subtree.drop(1).toSet())
        assertEquals(downstream, childGrants)
        val lastHop = mapOf("deep-leaf" to listOf(subtree[3]))
        assertEquals(lastHop, splitMeshSeats(lastHop, childGrants.getValue("relay").toSet() - subtree[1]))
    }

    @Test fun meshAndInternetShareSeatsWithoutDoubleAdmission() {
        val internet = List(14) { newId() }.toSet()
        val standby = internet.first()
        val newNear = newId()
        val rejected = newId()
        val previous = mapOf("branch-a" to listOf(standby))
        val requests = linkedMapOf("branch-b" to listOf(standby, rejected),
            "branch-a" to listOf(standby, newNear, rejected))
        val grants = allocateMeshSeats(requests, internet, previous)
        assertEquals(mapOf("branch-a" to listOf(standby, newNear)), grants)
        val occupants = grants.values.flatten().toSet() + internet
        assertEquals(15, occupants.size)
        assertFalse(rejected in occupants)
        assertTrue(allocateMeshSeats(emptyMap(), internet, grants).isEmpty())
    }

    @Test fun rosterRejectsDuplicateMalformedAndOversizedControlFrames() {
        val riders = List(16) { newId() }
        assertEquals(riders, decodeMeshRoster(encodeMeshRoster(riders)))
        assertEquals(emptyList<String>(), decodeMeshRoster(encodeMeshRoster(emptyList())))
        assertNull(decodeMeshRoster(encodeMeshRoster(riders + newId())))
        assertNull(decodeMeshRoster(encodeMeshRoster(listOf(riders.first(), riders.first()))))
        assertNull(decodeMeshRoster(byteArrayOf(MESH_ROSTER_TAG, 1)))
    }
}
