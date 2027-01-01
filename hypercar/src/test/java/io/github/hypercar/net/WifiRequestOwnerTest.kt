package io.github.hypercar.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiRequestOwnerTest {
    private fun line(pkg: String = "io.github.hamzacarlink.app", uid: Int = 10321, ssid: String = "CAR-TEST", caps: String = "NOT_RESTRICTED&TRUSTED") =
        "WifiNetworkFactory: mActiveSpecificNetworkRequest NetworkRequest [ REQUEST id=9, [ Transports: WIFI Capabilities: $caps" +
            " Specifier: <WifiNetworkSpecifier [, SSID Match pattern=PatternMatcher{LITERAL: $ssid}, BSSID Match pattern=any]>" +
            " RequestorUid: $uid RequestorPkg: $pkg UnderlyingNetworks: Null] ]"

    @Test fun `our own request is recognised by this app's package name`() {
        assertTrue(WifiRequestOwner.matches(line(), 10321, "CAR-TEST"))
        assertTrue(WifiRequestOwner.matches(line().replace(" UnderlyingNetworks: Null", ""), 10321, "CAR-TEST"))
    }

    @Test fun `somebody else's request is never approved and the reason is named`() {
        assertEquals("package", WifiRequestOwner.mismatch(line(pkg = "io.github.hypercar"), 10321, "CAR-TEST"))
        assertEquals("package", WifiRequestOwner.mismatch(line(pkg = "io.github.hamzacarlink.app2"), 10321, "CAR-TEST"))
        assertEquals("uid", WifiRequestOwner.mismatch(line(uid = 103210), 10321, "CAR-TEST"))
        assertEquals("ssid", WifiRequestOwner.mismatch(line(ssid = "OTHER"), 10321, "CAR-TEST"))
        assertEquals("capabilities", WifiRequestOwner.mismatch(line(caps = "INTERNET&TRUSTED"), 10321, "CAR-TEST"))
        assertFalse(WifiRequestOwner.matches(line(), 1000, "CAR-TEST"))
        assertNull(WifiRequestOwner.mismatch("WifiNetworkFactory: mUserSelectedNetwork null", 10321, "CAR-TEST"))
    }
}
