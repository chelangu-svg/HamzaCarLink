package dev.caraalink.update

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UpdateCheckTest {
    @Test fun comparesVersionsByNumber() {
        assertTrue(UpdateCheck.isNewer("1.2", "1.1"))
        assertTrue(UpdateCheck.isNewer("1.10", "1.9"))
        assertTrue(UpdateCheck.isNewer("1.1.1", "1.1"))
        assertFalse(UpdateCheck.isNewer("1.1", "1.1"))
        assertFalse(UpdateCheck.isNewer("v1.1.0", "1.1"))
        assertFalse(UpdateCheck.isNewer("1.0", "1.1"))
    }

    @Test fun readsTheTagAndBuildsItsOwnPageAddress() {
        val r = UpdateCheck.parse("""{"tag_name":"v1.2","html_url":"https://example.com/x"}""")
        assertEquals("1.2", r.version)
        assertEquals("https://github.com/${UpdateCheck.repo}/releases/tag/v1.2", r.page)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAStrangeTag() { UpdateCheck.parse("""{"tag_name":"../../evil"}""") }
}
