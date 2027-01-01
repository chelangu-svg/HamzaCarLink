package dev.caraalink.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CarSoundTest {
    @Test fun `an unready car reports an empty name`() {
        assertEquals("CAR-1", CarSound.bluetoothName("""{"address":"","name":"CAR-1","pin":"0000"}"""))
        assertEquals(null, CarSound.bluetoothName("""{"address":"","name":"","pin":""}"""))
        assertEquals(null, CarSound.bluetoothName("?"))
    }

    @Test fun `three spaced attempts and none after it has connected`() {
        var now = 0L
        val a = CarSound.Attempts { now }
        assertTrue(a.next())
        assertFalse(a.next())
        repeat(2) { now += CarSound.RETRY_SECONDS; assertTrue(a.next()) }
        now += 100
        assertFalse(a.next())
        assertFalse(CarSound.Attempts { now }.apply { connected = true }.next())
    }
}
