package org.rideintercom.link

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaTimingTest {
    @Test fun serialWindowHandlesWrapAndReorderingAndRejectsDuplicatesAndHalfRange() {
        val window = SerialWindow()
        assertTrue(window.accept(-2))
        assertTrue(window.accept(0))
        assertTrue(window.accept(-1))
        assertFalse(window.accept(-1))
        assertFalse(window.accept(Int.MIN_VALUE))
        assertTrue(window.accept(64))
        assertFalse(window.accept(0))
        assertTrue(window.accept(63))
        assertFalse(window.accept(63))

        val signed = SerialWindow()
        assertTrue(signed.accept(Int.MAX_VALUE))
        assertTrue(signed.accept(Int.MIN_VALUE))
        assertFalse(signed.accept(Int.MAX_VALUE))
    }

    @Test fun mediaInboxDropsOverflowAndExpiredItemsBeforeSerialProcessing() = runBlocking {
        var now = 10L
        val inbox = MediaInbox<Int>(3, 60) { now }
        try {
            repeat(5) { inbox.offer(it) }
            assertEquals(2L, inbox.overflow.get())
            assertEquals(2, withTimeout(1_000) { inbox.receive() }?.value)
            now = 71L
            inbox.offer(5)
            assertEquals(5, withTimeout(1_000) { inbox.receive() }?.value)
            assertEquals(2L, inbox.late.get())
        } finally {
            inbox.cancel()
        }
    }

    @Test fun scheduledTickRecoversAfterOfflineStartupWithoutUserInputOrDuplicateCall() {
        val retry = InternetRetry()
        var attempts = 0
        var online = false
        var connected = false
        fun tick(now: Long) = retry.tick(now, enabled = true, active = connected) {
            attempts++
            if (online) {
                connected = true
                retry.connected()
            } else retry.failed(now)
        }
        for (now in listOf(0L, 500L, 1_000L, 2_000L)) tick(now)
        assertEquals(2, attempts)
        assertFalse(connected)
        online = true
        tick(3_000)
        assertTrue(connected)
        tick(4_000)
        assertEquals(3, attempts)
    }
}
