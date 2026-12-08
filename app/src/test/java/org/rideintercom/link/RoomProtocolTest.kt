package org.rideintercom.link

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.rideintercom.PeerQuality

class RoomProtocolTest {
    @Test fun compactInvitationHas22CharactersAndStableIndependentDerivations() {
        val generated = Invitation.create()
        assertEquals(22, generated.code().length)
        assertEquals(generated.code(), Invitation.parse("  ${generated.code()}  ").code())

        val compact = Invitation.parse("AAECAwQFBgcICQoLDA0ODw")
        assertEquals("Ux_md2_qnlodS4CDZVaR_Q", compact.room)
        assertEquals("62be2fc8-da90-2b2c-0bcb-97d398434522", compact.unpairedService.toString())
        assertNotEquals(compact.unpairedService, generated.unpairedService)
        assertThrows(IllegalArgumentException::class.java) { Invitation.parse("AAECAwQFBgcICQoLDA0ODx") }
    }

    @Test fun legacyCodesKeepTheirOriginalRoomAndEncryption() {
        val room = "AAECAwQFBgcICQoLDA0ODw"
        val secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        val code = "$room.$secret"
        val invitation = Invitation.parse(code)
        assertEquals(66, invitation.code().length)
        assertEquals(code, invitation.code())
        assertEquals(room, invitation.room)
        assertNull(invitation.unpairedService)
        val from = newId()
        val to = newId()
        val previous = RoomCipher(room, java.util.Base64.getUrlDecoder().decode(secret))
        val frame = previous.seal(from, to, JSONObject().put("kind", "hello"))
        assertEquals("hello", invitation.cipher().open(frame, to)?.optString("kind"))
    }

    @Test fun roomKeyProtectsPayloadAndRoutingAndRejectsReplays() {
        val invitation = Invitation.create()
        val sender = invitation.cipher()
        val recipient = Invitation.parse(invitation.code()).cipher()
        val source = newId()
        val target = newId()
        val other = newId()
        val payload = JSONObject().put("kind", "offer").put("sdp", "private fingerprint")
        val frame = sender.seal(source, target, payload)

        assertNotEquals(frame.nonce, sender.seal(source, target, payload).nonce)
        assertFalse(frame.json().toString().contains("private fingerprint"))
        assertNull(recipient.open(frame.copy(recipient = other), other))
        assertNull(recipient.open(frame.copy(sender = other), target))
        assertNull(recipient.open(frame, other))
        assertNull(Invitation.create().cipher().open(frame, target))
        assertEquals("offer", recipient.open(SignalFrame.parse(frame.json())!!, target)?.optString("kind"))
        assertNull(recipient.open(frame, target))
    }

    @Test fun ignoresOwnBroadcastAndChecksWireBounds() {
        val key = Invitation.create().cipher()
        val source = newId()
        val frame = key.seal(source, "*", JSONObject().put("kind", "hello"))
        assertNull(key.open(frame, source))
        assertNull(SignalFrame.parse(frame.copy(nonce = "short").json()))
        assertNull(SignalFrame.parse(frame.copy(body = "x".repeat(MAX_WIRE_BYTES)).json()))
        assertEquals("hello", key.open(frame, newId())?.optString("kind"))
    }

    @Test fun enforcesBearerEndpointPolicy() {
        assertThrows(IllegalArgumentException::class.java) { Endpoint(TransportKind.INTERNET, "ws://example.org") }
        assertThrows(IllegalArgumentException::class.java) { Endpoint(TransportKind.LOCAL_LAN, "ws://8.8.8.8") }
        assertThrows(IllegalArgumentException::class.java) { Endpoint(TransportKind.LOCAL_LAN, "ws://10.example.org") }
        assertThrows(IllegalArgumentException::class.java) {
            Endpoint(TransportKind.NATIVE_HEADSET, "ws://192.168.1.5")
        }
        assertTrue(Endpoint(TransportKind.WIFI_DIRECT, "ws://192.168.1.2:8765").local)
        assertFalse(Endpoint(TransportKind.INTERNET, "wss://example.org/signal").local)
        assertTrue(localCandidate("candidate:1 1 udp 123 192.168.0.10 4000 typ host"))
        assertFalse(localCandidate("candidate:1 1 udp 123 192.168.0.10 4000 typ relay"))
        assertFalse(localCandidate("candidate:1 1 udp 123 8.8.8.8 4000 typ host"))
    }

    @Test fun computesIntervalQualityAndRotatesFallback() {
        assertEquals(10.0, intervalLoss(90L to 8L, 99L to 9L)!!, 0.001)
        assertEquals(0.0, intervalLoss(90L to 8L, 100L to 7L)!!, 0.001)
        assertNull(intervalLoss(90L to 8L, 2L to 0L))
        assertNull(intervalLoss(90L to 8L, 90L to 8L))
        assertEquals(1 to 750L, retryStep(1, 2))
        assertEquals(0 to 1500L, retryStep(2, 2))
        assertEquals(0 to 12000L, retryStep(24, 2))
        assertFalse(poorQuality(PeerQuality("peer", "CONNECTED")))
        assertTrue(poorQuality(PeerQuality("peer", "CONNECTED", jitterMs = 81.0)))
    }
}
