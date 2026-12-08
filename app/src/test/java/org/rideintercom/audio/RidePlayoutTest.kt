package org.rideintercom.audio

import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.rideintercom.link.RIDE_SAMPLES
import org.rideintercom.link.RideEncoder

class RidePlayoutTest {
    private fun encoded(vararg sequences: Int): Map<Int, ByteArray> {
        val encoder = RideEncoder()
        return sequences.associateWith { sequence ->
            val pcm = ShortArray(RIDE_SAMPLES) { (8_000 * sin(it * 0.17 + sequence)).toInt().toShort() }
            encoder.encode(sequence, pcm)
        }
    }

    @Test fun delaysThenDecodesReorderedRealOpusInSequenceWhileCaptureIsIdle() {
        val frames = encoded(10, 11, 12)
        val ordered = RidePlayout()
        val reordered = RidePlayout()
        for ((index, serial) in listOf(10, 11, 12).withIndex())
            ordered.offer("rider", frames.getValue(serial), index * 10L)
        for ((index, serial) in listOf(11, 10, 12).withIndex())
            reordered.offer("rider", frames.getValue(serial), index * 10L)
        assertNull(reordered.render(39))
        for (now in listOf(40L, 60L, 80L)) {
            val actual = reordered.render(now)
            assertNotNull(actual)
            assertArrayEquals(ordered.render(now), actual)
        }
        assertEquals(PlayoutMetrics(), reordered.metrics())
    }

    @Test fun lossUsesLimitedConcealmentAndLatePacketsNeverPlay() {
        val frames = encoded(10, 11, 12)
        val playout = RidePlayout()
        playout.offer("rider", frames.getValue(10), 0)
        playout.offer("rider", frames.getValue(12), 25)
        assertNotNull(playout.render(40))
        assertNotNull(playout.render(60))
        playout.offer("rider", frames.getValue(11), 65)
        assertNotNull(playout.render(80))
        assertNotNull(playout.render(100))
        assertNotNull(playout.render(120))
        assertNull(playout.render(140))
        assertEquals(1L, playout.metrics().late)
        assertEquals(3L, playout.metrics().concealed)
    }

    @Test fun lastRouteTeardownAndExpiredFramesCannotReplayOnReconnect() {
        val frames = encoded(10, 11, 12)
        val playout = RidePlayout()
        playout.offer("rider", frames.getValue(10), 0)
        playout.clear()
        assertNull(playout.render(60))
        playout.offer("rider", frames.getValue(11), 80, expiresAt = 100)
        assertNull(playout.render(120))
        playout.offer("rider", frames.getValue(12), 140)
        assertNotNull(playout.render(180))
        assertEquals(1L, playout.metrics().late)
    }

    @Test fun afterOverflowPlaysOldestRetainedFrameInsteadOfConcealingDiscardedFrames() {
        val frames = encoded(*(10..16).toList().toIntArray())
        val playout = RidePlayout()
        playout.offer("rider", frames.getValue(10), 0)
        assertNotNull(playout.render(40))
        for (sequence in 11..16) playout.offer("rider", frames.getValue(sequence), 50)
        val reference = RidePlayout()
        reference.offer("rider", frames.getValue(12), 0)
        assertArrayEquals(reference.render(60), playout.render(60))
        assertEquals(1L, playout.metrics().dropped)
        assertEquals(0L, playout.metrics().concealed)
    }
}
