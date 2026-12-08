package org.rideintercom.link

import android.bluetooth.BluetoothClass.Device.Major
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerBluetoothCandidatesTest {
    @Test fun acceptsTabletsAndUnclassifiedDevicesButDoesNotAutomaticallyDialHeadsets() {
        assertTrue(mayBeBluetoothPeer(Major.PHONE))
        assertTrue(mayBeBluetoothPeer(Major.COMPUTER))
        assertTrue(mayBeBluetoothPeer(Major.UNCATEGORIZED))
        assertTrue(mayBeBluetoothPeer(null))
        assertFalse(mayBeBluetoothPeer(Major.AUDIO_VIDEO))
    }

    @Test fun prioritizesNewCandidatesAndSkipsBusyAndCoolingDownAddresses() {
        val candidates = listOf("first", "tablet", "busy", "cooldown")
        val retryAt = mapOf("first" to 500L, "cooldown" to 2_000L)
        assertEquals("tablet", nextBluetoothCandidate(candidates, setOf("busy"), retryAt, 1_000) { false })
        assertEquals("first", nextBluetoothCandidate(candidates, setOf("busy"), retryAt, 1_000) { it == "tablet" })
        assertNull(nextBluetoothCandidate(candidates, setOf("first", "tablet", "busy"), retryAt, 1_000) { false })
    }

    @Test fun authenticatedAddressRemainsEligibleAfterUnpairedDiscoveryExpires() {
        val known = setOf("previous-unpaired")
        val next = mapOf("previous-unpaired" to 62_000L)
        assertNull(nextBluetoothCandidate(emptyList(), emptySet(), next, 61_999, known) { false })
        assertEquals("previous-unpaired", nextBluetoothCandidate(listOf("new"), emptySet(), next, 62_000, known) { false })
        assertNull(nextBluetoothCandidate(emptyList(), known, next, 62_000, known) { false })
        assertEquals(1_250L, bluetoothRetryDelay(0, 250))
        assertEquals(2_250L, bluetoothRetryDelay(1, 250))
        assertEquals(16_250L, bluetoothRetryDelay(20, 250))
    }
}
