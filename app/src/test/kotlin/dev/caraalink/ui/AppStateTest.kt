package dev.caraalink.ui

import dev.caraalink.connection.CarLink
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionSnapshot
import dev.caraalink.connection.WirelessPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStateTest {

    @Test
    fun homeCardFollowsTheConnection() {
        val idle = homeUi(ConnectionSnapshot())
        assertEquals("未连接", idle.title)
        assertFalse(idle.active)

        val negotiating = homeUi(ConnectionSnapshot(link = CarLink.CABLE, phase = ConnectionPhase.ATTACHED))
        assertEquals(2, negotiating.step)
        assertTrue(negotiating.active)

        val waiting = ConnectionSnapshot(link = CarLink.CABLE, phase = ConnectionPhase.STREAMING, sourceStatus = "等待 CarWith")
        assertEquals(3, homeUi(waiting).step)
        assertEquals("等待 CarWith", homeUi(waiting).detail)
        assertEquals(HomeUi.STEPS, homeUi(waiting.copy(sourceStatus = "测试画面传输中")).step)
    }

    @Test
    fun homeCardShowsProblems() {
        val lost = homeUi(ConnectionSnapshot(phase = ConnectionPhase.ERROR, lastError = "read failed"))
        assertTrue(lost.problem)
        assertFalse("断开后要能重新开始", lost.active)
        assertTrue(homeUi(ConnectionSnapshot(link = CarLink.CABLE, phase = ConnectionPhase.ERROR)).active)
        assertTrue(homeUi(ConnectionSnapshot(wireless = WirelessPhase.WIFI_OFF)).problem)
        assertTrue(homeUi(ConnectionSnapshot(link = CarLink.WIRELESS, wireless = WirelessPhase.RECONNECTING)).active)
    }

    @Test
    fun autoConnectOnlyWhenIdle() {
        val idle = ConnectionSnapshot()
        assertTrue(shouldAutoConnect(idle, hasRememberedCar = true))
        assertTrue(shouldAutoConnect(idle.copy(wireless = WirelessPhase.NOT_FOUND), true))
        assertFalse(shouldAutoConnect(idle, hasRememberedCar = false))
        assertFalse(shouldAutoConnect(idle.copy(link = CarLink.CABLE), true))
        assertFalse(shouldAutoConnect(idle.copy(link = CarLink.WIRELESS, wireless = WirelessPhase.SEARCHING), true))
        assertFalse(shouldAutoConnect(idle.copy(wireless = WirelessPhase.CONNECTING), true))
    }

    @Test
    fun onlyARepeatedPlugInEventLeavesTheRunningCableSessionAlone() {
        val cable = ConnectionSnapshot(link = CarLink.CABLE)
        assertTrue(isRepeatedAttach(redelivered = true, cable))
        assertFalse(isRepeatedAttach(redelivered = false, cable))
        assertFalse(isRepeatedAttach(redelivered = true, ConnectionSnapshot()))
    }

    @Test
    fun autoConnectNeverBesideACableSession() {
        val cableAfterRetry = ConnectionSnapshot(phase = dev.caraalink.connection.ConnectionPhase.STREAMING)
        assertFalse(shouldAutoConnect(cableAfterRetry, hasRememberedCar = true))
    }

    @Test
    fun retriesTheCarTheServiceWasLookingFor() {
        val picked = dev.caraalink.wireless.RememberedCar("Car B", "02:bb:bb:bb:bb:bb")
        val remembered = dev.caraalink.wireless.RememberedCar("Car A", "02:aa:aa:aa:aa:aa")
        assertEquals(picked, carToRetry(ConnectionSnapshot(target = picked), remembered))
        assertEquals(remembered, carToRetry(ConnectionSnapshot(), remembered))
    }
}
