package cooking.zap.app.repo

import android.app.Application
import android.content.SharedPreferences
import cooking.zap.app.media.MediaNotCleanException
import cooking.zap.app.media.latin
import cooking.zap.app.media.mediaFixture
import cooking.zap.app.nostr.EncryptedMedia
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.viewmodel.FakeSharedPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What reaches the media server, whichever screen the photo or video came from. */
class BlossomRepositoryTest {
    private val files = HashMap<String, SharedPreferences>()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
    }
    private val server = MockWebServer()
    private val me = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }

    /** In the camera details of gps.jpg, and in the metadata of gps-track.mov. */
    private val location = Regex("GPSLat|40\\.6892")
    private val withLocation = listOf(
        Triple("gps.jpg", "image/jpeg", "image/jpeg"),
        Triple("gps-track.mov", "video/mp4", "video/quicktime"),
    )

    @Before fun up() {
        // Always takes the file, so the app never goes on to its public fallback server.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("""{"url":"https://media.example.com/file"}""")
        }
        server.start()
    }

    @After fun down() = server.shutdown()

    private fun uploads() = BlossomRepository(app).apply { saveBlossomServers(listOf(server.url("/").toString())) }

    @Test fun `a photo or video is sent without its location`() = runBlocking {
        for ((name, says, type) in withLocation) {
            assertTrue(name, location.containsMatchIn(mediaFixture(name).latin()))
            uploads().uploadMedia(mediaFixture(name), says, name.substringAfter('.'), me)
            val sent = server.takeRequest()
            assertFalse(name, location.containsMatchIn(sent.body.readByteArray().latin()))
            assertEquals(type, sent.getHeader("Content-Type"))
        }
    }

    @Test fun `a photo or video in a private message is encrypted without its location`() = runBlocking {
        for ((name, says, type) in withLocation) {
            val result = uploads().uploadEncryptedMedia(mediaFixture(name), says, me)
            val received = EncryptedMedia.decryptFile(server.takeRequest().body.readByteArray(), result.keyHex, result.nonceHex)
            assertEquals(name, result.originalSize, received.size.toLong())
            assertFalse(name, location.containsMatchIn(received.latin()))
            assertEquals(type, result.mimeType)
        }
    }

    @Test fun `a file that can't be cleaned isn't sent`() {
        val webm = byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte(), 1, 0, 0, 0)
        assertThrows(MediaNotCleanException::class.java) { runBlocking { uploads().uploadMedia(webm, "video/webm", "webm", me) } }
        assertThrows(MediaNotCleanException::class.java) { runBlocking { uploads().uploadEncryptedMedia(webm, "video/webm", me) } }
        assertEquals(0, server.requestCount)
    }
}
