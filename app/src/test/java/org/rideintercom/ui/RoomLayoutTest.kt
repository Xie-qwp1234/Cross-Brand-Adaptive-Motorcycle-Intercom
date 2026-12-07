package org.rideintercom.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomLayoutTest {
    @Test
    fun compactWindowsAndLargerTextStackRoomActions() {
        assertFalse(roomActionsInRow(320f, 1f))
        assertFalse(roomActionsInRow(596f, 1.5f))
        assertTrue(roomActionsInRow(420f, 1f))
        assertTrue(roomActionsInRow(596f, 1.3f))
    }
}
