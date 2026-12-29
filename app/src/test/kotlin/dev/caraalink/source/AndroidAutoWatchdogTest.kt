package dev.caraalink.source

import dev.caraalink.source.CarScreen
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidAutoWatchdogTest {

    @Test
    fun releasedOrClosedNeverReopensByItself() {
        assertFalse(AndroidAutoSource.mayAutoOpenAa(released = true, screen = CarScreen.STARTING))
        assertFalse(AndroidAutoSource.mayAutoOpenAa(released = false, screen = CarScreen.CLOSED))
        assertTrue(AndroidAutoSource.mayAutoOpenAa(released = false, screen = CarScreen.STARTING))
    }

    @Test
    fun aStillScreenThatAnswersIsNotStalled() {
        assertFalse(AndroidAutoSource.aaStalled(silentMs = 5_000, videoStaleMs = 60_000, silentLimitMs = 10_000))
        assertTrue(AndroidAutoSource.aaStalled(silentMs = 10_001, videoStaleMs = 10_001, silentLimitMs = 10_000))
        // The clock redraws every minute, so no frame for longer is a frozen picture.
        assertTrue(AndroidAutoSource.aaStalled(silentMs = 0, videoStaleMs = 90_001, silentLimitMs = 10_000))
    }

    @Test
    fun serverCountsAsLostAfterThirtySecondsWithoutAConnection() {
        assertFalse(AndroidAutoSource.lostServer(connectionActive = false, inactiveForMs = 29_999))
        assertTrue(AndroidAutoSource.lostServer(connectionActive = false, inactiveForMs = 30_000))
        assertFalse(AndroidAutoSource.lostServer(connectionActive = true, inactiveForMs = 60_000))
    }
}
