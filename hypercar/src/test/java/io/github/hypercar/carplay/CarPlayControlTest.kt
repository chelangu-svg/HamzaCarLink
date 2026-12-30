package io.github.hypercar.carplay

import io.github.hypercar.session.StartupReadiness
import io.github.hypercar.wired.WiredUsbController
import io.github.hypercar.wired.WiredUsbController.Stage
import io.github.hypercar.wired.WiredUsbController.WiredState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayControlTest {
    @Test fun `waiting for the car can be stopped, a finished stop cannot`() {
        assertTrue(CarPlayControl.wiredStatus(WiredState(stage = Stage.WAITING_CAR)).active)
        assertFalse(CarPlayControl.wiredStatus(WiredState()).active)
        assertEquals(4, CarPlayControl.wiredStatus(WiredState(running = true, stage = Stage.STREAMING)).step)
    }

    @Test fun `a half finished stop keeps the disconnect button`() {
        val stuck = CarPlayControl.wiredStatus(WiredState(stage = Stage.FAILED, mustStop = true, error = "x"))
        assertTrue(stuck.active && stuck.problem)
        assertFalse(CarPlayControl.wiredStatus(WiredState(stage = Stage.FAILED, error = "x")).active)
    }

    @Test fun `start failures say what to do and whether to disconnect first`() {
        assertEquals(false, WiredUsbController.startError(4, "").second)
        assertTrue(WiredUsbController.startError(1, "Permission denied").first.contains("Root"))
        assertEquals(true, WiredUsbController.startError(1, "").second)
    }

    @Test fun `unsupported usb is reported as untouched`() {
        for (code in 4..6) assertFalse(WiredUsbController.startError(code, "").second)
        assertTrue(WiredUsbController.startError(6, "").first.contains("没有做任何改动"))
    }

    @Test fun `the port the car announces is tried first`() {
        assertEquals(listOf(5000, 7000), WiredUsbController.airPlayPorts(0))
        assertEquals(listOf(7000, 5000), WiredUsbController.airPlayPorts(7000))
        assertEquals(listOf(7100, 5000, 7000), WiredUsbController.airPlayPorts(7100))
    }

    @Test fun `the keep alive service ends only with the session`() {
        assertFalse(WiredState(busy = true, stage = Stage.STARTING).ended)
        assertFalse(WiredState(stage = Stage.WAITING_CAR).ended)
        assertFalse(WiredState(running = true, stage = Stage.STREAMING).ended)
        assertTrue(WiredState(stage = Stage.FAILED, mustStop = true).ended)
        assertTrue(WiredState().ended)
    }

    @Test fun `usb, iap2 and the kernel module agree on who the phone is`() {
        val serial = WiredUsbController.USB_SERIAL
        val module = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
            .map { java.io.File(it, "carplay-usb/kmod/carplay_gadget.c") }.first { it.exists() }.readText()
        assertTrue("serial_str = \"$serial\"" in module)
        val mac = "AC:12:34:56:78:9A"
        for (body in listOf(io.github.hypercar.iap2.Iap2Messages.carPlayAvailability(mac, true, serial),
            io.github.hypercar.iap2.Iap2Messages.deviceTransportIdentifier(mac, serial))) {
            val text = String(body, Charsets.ISO_8859_1)
            assertTrue(serial in text && mac in text)
        }
    }

    @Test fun `timeout says which side did not answer`() {
        val reason = io.github.hypercar.wired.WiredUsbController::timeoutReason
        assertTrue(reason(true) != reason(false))
    }

    @Test fun `bundled components are deployed before starting, otherwise installed ones are used`() {
        val cmd = io.github.hypercar.wired.WiredComponents.startCommand(java.io.File("/x/wired"), "A=1")
        assertTrue(cmd.indexOf("deploy.sh") in 0 until cmd.indexOf("A=1 sh /data/local/tmp/m4-start.sh"))
        assertFalse(io.github.hypercar.wired.WiredComponents.startCommand(null, "A=1").contains("deploy.sh"))
    }

    @Test fun `overlay is only needed for automatic connection`() {
        val r = StartupReadiness("carwith", bluetoothEnabled = true, wifiEnabled = true, locationEnabled = true, overlayAllowed = false)
        assertEquals(emptyList<CarPlayControl.Need>(), CarPlayControl.needs(r, false))
        assertEquals(listOf(CarPlayControl.Need.OVERLAY), CarPlayControl.needs(r, true))
    }

    @Test fun `protocol steps are told in plain words`() {
        for (step in listOf("等待车机开启 CarPlay", "静默加入车机热点", "Rust 核心层协商 AirPlay 会话")) {
            val (text, _) = CarPlayControl.plainStep(step)
            assertFalse(text!!.contains("iAP2") || text.contains("AirPlay") || text.contains("Rust"))
        }
    }
}
