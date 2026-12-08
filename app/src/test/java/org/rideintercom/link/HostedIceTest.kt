package org.rideintercom.link

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedIceTest {
    @Test fun readsHostedStunAndTurnFromJoin() {
        val rows = JSONArray(
            """[
                {"urls":["stun:voice.example.org:3478"]},
                {"urls":["turn:voice.example.org:3478?transport=udp","turns:voice.example.org:5349"],
                 "username":"1800000000:peer","credential":"temporary"}
            ]""".trimIndent(),
        )
        val parsed = HostedIceServer.parse(rows)
        assertEquals(2, parsed.size)
        assertEquals("stun:voice.example.org:3478", parsed.first().urls.single())
        assertEquals("1800000000:peer", parsed.last().user)
        assertEquals("temporary", parsed.last().credential)
    }

    @Test fun ignoresNonIceUrlsAndMissingTurnCredentials() {
        assertTrue(HostedIceServer.parse(JSONArray(
            """[
                {"urls":["https://voice.example.org"]},
                {"urls":["turn:voice.example.org"]},
                {"urls":["stun:user@voice.example.org"]},
                {"urls":["stun:voice.example.org?transport=tcp"]}
            ]""".trimIndent(),
        )).isEmpty())
        assertTrue(HostedIceServer.parse(null).isEmpty())
    }
}
