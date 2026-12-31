package dev.caraalink.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicateStartTest {
    @Test fun theLateAttachEventAfterATapIsIgnored() =
        assertTrue(DuplicateStart.shouldIgnore(sessionAlive = true, sameAccessory = true, detached = false, sessionAgeMs = 1_260))

    @Test fun realReconnectsStillStart() {
        assertFalse(DuplicateStart.shouldIgnore(sessionAlive = false, sameAccessory = true, detached = false, sessionAgeMs = 1_000))
        assertFalse(DuplicateStart.shouldIgnore(sessionAlive = true, sameAccessory = false, detached = false, sessionAgeMs = 1_000))
        assertFalse(DuplicateStart.shouldIgnore(sessionAlive = true, sameAccessory = true, detached = true, sessionAgeMs = 1_000))
        assertFalse(DuplicateStart.shouldIgnore(sessionAlive = true, sameAccessory = true, detached = false, sessionAgeMs = DuplicateStart.WINDOW_MS))
    }
}
