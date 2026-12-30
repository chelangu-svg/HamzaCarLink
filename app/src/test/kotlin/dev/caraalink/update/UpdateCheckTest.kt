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
        assertTrue(UpdateCheck.isNewer("v1.3.1", "1.3"))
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

    private fun release(name: String, digest: String, size: Long = 10) = UpdateCheck.parse(
        """{"tag_name":"v1.3","assets":[{"name":"SHA256SUMS","size":5,"digest":"sha256:$A64"},{"name":"$name","size":$size,"digest":"$digest","browser_download_url":"https://example.com/evil.apk"}]}""").apk

    @Test fun picksTheApkAndBuildsItsOwnDownloadAddress() {
        val apk = release("HamzaCarLink-1.3.apk", "sha256:$A64")!!
        assertEquals("https://github.com/${UpdateCheck.repo}/releases/download/v1.3/HamzaCarLink-1.3.apk", apk.url)
        assertEquals(10L, apk.size)
        assertEquals(A64, apk.sha256)
    }

    @Test fun anApkThatCannotBeCheckedIsNotOffered() {
        assertNull(release("HamzaCarLink-1.3.apk", ""))
        assertNull(release("HamzaCarLink-1.3.apk", "sha256:123"))
        assertNull(release("../x.apk", "sha256:$A64"))
        assertNull(release("HamzaCarLink-1.3.apk", "sha256:$A64", size = 0))
    }

    @Test fun signersMustMatchExactly() {
        assertTrue(Updater.sameSigner(setOf("a"), setOf("a")))
        assertFalse(Updater.sameSigner(setOf("a"), setOf("b")))
        assertFalse(Updater.sameSigner(setOf("a"), setOf("a", "b")))
        assertFalse(Updater.sameSigner(emptySet(), emptySet()))
    }

    @Test fun downloadIsAcceptedOnlyWhenSizeAndChecksumMatch() {
        val body = ByteArray(300_000) { (it * 7).toByte() }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        val server = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        Thread {
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                s.use {
                    val r = it.getInputStream().bufferedReader()
                    val found = r.readLine().contains("/a.apk")
                    while (r.readLine().isNotEmpty()) Unit
                    val out = it.getOutputStream()
                    out.write("HTTP/1.1 ${if (found) "200 OK" else "404 Not Found"}\r\nContent-Length: ${if (found) body.size else 0}\r\nConnection: close\r\n\r\n".toByteArray())
                    runCatching { if (found) out.write(body); out.flush() }
                }
            }
        }.apply { isDaemon = true; start() }
        val file = java.io.File.createTempFile("update", ".apk")
        fun get(size: Int, digest: String, path: String = "a.apk"): Pair<Throwable?, List<Int>> {
            val seen = mutableListOf<Int>()
            val e = runCatching { Updater.fetch(UpdateCheck.Apk("http://127.0.0.1:${server.localPort}/$path", size.toLong(), digest), file) { seen += it } }
            return e.exceptionOrNull() to seen
        }
        try {
            val (error, percents) = get(body.size, sha)
            assertNull(error)
            assertArrayEquals(body, file.readBytes())
            assertEquals(100, percents.last())
            assertTrue(get(body.size, A64).first is Updater.CorruptDownload)
            assertTrue(get(body.size - 1, sha).first is Updater.CorruptDownload)
            assertTrue(get(body.size + 1, sha).first is Updater.CorruptDownload)
            assertTrue(get(body.size, sha, "missing").first is java.io.IOException)
        } finally {
            server.close()
            file.delete()
        }
    }

    private companion object { val A64 = "a".repeat(64) }
}
