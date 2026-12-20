package cooking.zap.app.relay

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DownloadLimitTest {
    private val server = MockWebServer()
    private val plain = OkHttpClient()
    private val limited = plain.withDownloadLimit()
    private val mb = 1024 * 1024

    @Before fun start() = server.start()
    @After fun stop() = server.shutdown()

    private fun bytes(size: Int) = ByteArray(size) { (it * 31).toByte() }
    private fun OkHttpClient.get() = newCall(Request.Builder().url(server.url("/photo.jpg")).build()).execute()

    @Test fun `a mislabelled large file with no size header is stopped near the limit`() {
        server.enqueue(
            MockResponse().setHeader("Content-Type", "image/jpeg")
                .setChunkedBody(Buffer().write(bytes(60 * mb)), 64 * 1024)
        )
        limited.get().use { response ->
            assertEquals(-1L, response.body!!.contentLength())
            val held = Buffer()
            assertThrows(DownloadTooLargeException::class.java) { held.writeAll(response.body!!.source()) }
            assertTrue("held ${held.size}", held.size <= MAX_IMAGE_DOWNLOAD_BYTES)
            assertTrue("held ${held.size}", held.size > MAX_IMAGE_DOWNLOAD_BYTES - mb)
        }
    }

    @Test fun `a large file that states its size is refused before its body is read`() {
        server.enqueue(MockResponse().setHeader("Content-Length", 250_295_962L))
        assertThrows(DownloadTooLargeException::class.java) { limited.get() }
    }

    @Test fun `a normal large photo still loads`() {
        val photo = bytes(25 * mb)
        server.enqueue(MockResponse().setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(photo)))
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(photo), 64 * 1024))
        repeat(2) { limited.get().use { assertArrayEquals(photo, it.body!!.bytes()) } }
    }

    @Test fun `a file of exactly the limit loads and one byte more does not`() {
        val small = plain.withDownloadLimit(1000)
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(bytes(1000)), 100))
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(bytes(1001)), 100))
        small.get().use { assertEquals(1000, it.body!!.bytes().size) }
        small.get().use { r -> assertThrows(DownloadTooLargeException::class.java) { r.body!!.bytes() } }
    }

    @Test fun `the client it came from stays unlimited`() {
        server.enqueue(MockResponse().setBody(Buffer().write(bytes(33 * mb))))
        plain.get().use { assertEquals(33 * mb, it.body!!.bytes().size) }
    }
}
