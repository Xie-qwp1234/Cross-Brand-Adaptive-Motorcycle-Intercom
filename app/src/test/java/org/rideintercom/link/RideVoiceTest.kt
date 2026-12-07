package org.rideintercom.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import kotlin.math.sin

class RideVoiceTest {
    @Test fun gatewayUsesOnePathPerRiderAndPrefersRecentBluetooth() {
        val routes = listOf(
            RideRoute("net-a", "rider-a", RidePath.INTERNET, 1_000),
            RideRoute("bt-a", "rider-a", RidePath.BLUETOOTH, null),
            RideRoute("net-b", "rider-b", RidePath.INTERNET, 1_000),
        )
        assertEquals(listOf("net-a", "net-b"), preferredRideRoutes(routes, true, 1_000))
        val recovered = routes.map { if (it.id == "bt-a") it.copy(lastFrame = 2_000) else it }
        assertEquals(listOf("bt-a", "net-b"), preferredRideRoutes(recovered, true, 2_000))
        assertEquals(listOf("net-a", "net-b"), preferredRideRoutes(recovered, true, 3_000))
        assertEquals(listOf("bt-a"), preferredRideRoutes(routes, false, 1_000))
    }

    @Test fun eachReceiverHearsOnlyOtherRiders() {
        val mic = ShortArray(RIDE_SAMPLES) { 500 }
        val near = ShortArray(RIDE_SAMPLES) { 1_200 }
        val far = ShortArray(RIDE_SAMPLES) { -400 }
        val peerFrames = mapOf("near" to near, "far" to far)
        assertArrayEquals(ShortArray(RIDE_SAMPLES) { 100 }, RideVoice.mixMinus(mic, peerFrames, "near"))
        assertArrayEquals(ShortArray(RIDE_SAMPLES) { 1_700 }, RideVoice.mixMinus(mic, peerFrames, "far"))
        assertArrayEquals(ShortArray(RIDE_SAMPLES) { 800 }, RideVoice.mix(peerFrames.values))
        val fifteenGuests = List(MAX_RIDE_PARTICIPANTS - 1) { ShortArray(RIDE_SAMPLES) { 2_300 } }
        val total = RideVoice.sum(fifteenGuests)
        assertArrayEquals(ShortArray(RIDE_SAMPLES) { 32_700 },
            RideVoice.mixMinus(mic, total, fifteenGuests.first()))
    }

    @Test fun encryptedOpusFrameRoundTripsAndBufferDropsOldPackets() {
        val invite = Invitation.create()
        val host = newId()
        val guest = newId()
        val incoming = RideLinkCipher(invite.bluetoothKey(host, guest))
        val outgoing = RideLinkCipher(invite.bluetoothKey(host, guest))
        val wrongDirection = RideLinkCipher(invite.bluetoothKey(guest, host))
        val encoder = RideEncoder()
        val voiced = ShortArray(RIDE_SAMPLES) { (8_000 * sin(it * 0.23)).toInt().toShort() }
        val first = encoder.encode(1, voiced)
        val sealed = outgoing.process(Cipher.ENCRYPT_MODE, first)
        assertThrows(AEADBadTagException::class.java) { wrongDirection.process(Cipher.DECRYPT_MODE, sealed) }
        assertArrayEquals(first, incoming.process(Cipher.DECRYPT_MODE, sealed))
        val buffer = RideReceiveBuffer()
        buffer.put(first)
        buffer.put(first)
        for (sequence in listOf(3, 4, 5)) {
            val packet = encoder.encode(sequence, voiced)
            val ciphertext = outgoing.process(Cipher.ENCRYPT_MODE, packet)
            buffer.put(incoming.process(Cipher.DECRYPT_MODE, ciphertext))
        }
        assertEquals(4L, buffer.received)
        assertEquals(1L, buffer.skipped)
        repeat(3) { assertTrue(checkNotNull(buffer.poll()).any { sample -> sample != 0.toShort() }) }
        assertNull(buffer.poll())
        assertThrows(AEADBadTagException::class.java) { incoming.process(Cipher.DECRYPT_MODE, sealed) }
    }

    @Test fun hybridInternetSignalingDoesNotJoinLegacyVoiceRooms() {
        val invite = Invitation.create()
        assertTrue(idPattern.matches(invite.rideSignalingRoom()))
        assertTrue(invite.room != invite.rideSignalingRoom())
        assertEquals(invite.rideSignalingRoom(), Invitation.parse(invite.code()).rideSignalingRoom())
    }
}
