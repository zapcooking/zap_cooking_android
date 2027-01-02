package cooking.zap.app.bites

import cooking.zap.app.bites.BiteUpload.Failure
import cooking.zap.app.bites.BiteUpload.Problem
import cooking.zap.app.media.Mp4Cleaner
import cooking.zap.app.media.latin
import cooking.zap.app.media.mediaFixture
import cooking.zap.app.nostr.Blossom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Getting a Bite's video ready and sending it. The servers run in the test: nothing leaves this computer. */
class BiteUploadTest {
    @get:Rule val temp = TemporaryFolder()
    private val look = BiteUpload.Look(12.34, 720, 1280)
    private val video = BiteUpload.Ready("clip".toByteArray(), "video/mp4", look)
    private val hash = Blossom.sha256Hex(video.bytes)
    private val client = OkHttpClient()
    private val servers = mutableListOf<MockWebServer>()

    @After fun down() = servers.forEach { it.shutdown() }

    private fun file(bytes: ByteArray): File = temp.newFile().also { it.writeBytes(bytes) }
    private fun prepare(file: File, seen: BiteUpload.Look? = look) = runBlocking { BiteUpload.prepare(file) { seen } }

    // Getting it ready

    private val gps = "40.6892"

    /** The promise: what leaves the phone doesn't say where it was filmed. */
    @Test fun `what a server receives has no location, and the file on the phone stays as it is`() {
        val before = mediaFixture("gps-track.mov")
        // Where it was filmed, once for the whole film and again along the way.
        assertTrue(before.latin().split(gps).size > 2)
        val file = file(before)
        val ready = prepare(file)
        assertEquals("video/quicktime", ready.mime)

        val server = server(MockResponse().setBody("""{"url":"https://v.example/a.mov"}"""))
        send(ready, server)
        val received = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readByteArray()

        assertArrayEquals("it's the cleaned one", before.copyOf().also { Mp4Cleaner.clean(it) }, received)
        assertFalse(gps in received.latin())
        assertFalse(received.contentEquals(before))
        // Cleaning it again finds nothing more.
        assertArrayEquals(received, received.copyOf().also { Mp4Cleaner.clean(it) })
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun `an ordinary MP4 is ready`() {
        val ready = prepare(file(mediaFixture("plain.mp4")))
        assertEquals("video/mp4", ready.mime)
        assertEquals(look, ready.look)
    }

    private fun problem(what: () -> Unit): Problem = assertThrows(BiteUpload.Unusable::class.java) { what() }.problem

    @Test fun `a video that can't be used is refused, with the reason`() {
        val good = file(mediaFixture("plain.mp4"))
        assertEquals(Problem.MISSING, problem { prepare(File(temp.root, "gone.mp4")) })
        // A WebM, whatever its name.
        assertEquals(Problem.TYPE, problem { prepare(file(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(60))) })
        assertEquals(Problem.TYPE, problem { prepare(file(ByteArray(0))) })
        assertEquals(Problem.UNREADABLE, problem { prepare(good, seen = null) })
        assertEquals(Problem.UNREADABLE, problem { prepare(good, seen = BiteUpload.Look(0.0)) })
        assertEquals(Problem.UNREADABLE, problem { prepare(good, seen = BiteUpload.Look(Double.NaN)) })
        assertEquals(Problem.LENGTH, problem { prepare(good, seen = BiteUpload.Look(75.0)) })
        // Its place can't be found, so it can't be taken out.
        assertEquals(Problem.LOCATION, problem { prepare(file(mediaFixture("plain.mp4").copyOf(200))) })
        // Takes no room: only its end is written.
        val large = file(ByteArray(0))
        RandomAccessFile(large, "rw").use { it.setLength(BiteUpload.MOST_BYTES + 1) }
        assertEquals(Problem.SIZE, problem { prepare(large) })
    }

    // What the server says

    private fun stored(answer: String) = BiteUpload.stored(video, hash, answer)

    @Test fun `the hash is only kept when the server serves the same file`() {
        val same = stored("""{"url":"https://v.example/a.mp4","sha256":"${hash.uppercase()}","size":4,"type":"video/mp4"}""")
        assertEquals(BiteDraft.Video("https://v.example/a.mp4", "video/mp4", 4, 12.34, 720, 1280, hash), same)
        val changed = stored("""{"url":"https://v.example/a.mp4","sha256":"${"b".repeat(64)}","size":9}""")
        assertNull(changed.hash)
        assertEquals(9L, changed.size)
        val silent = stored("""{"url":"https://v.example/a.mov"}""")
        assertNull(silent.hash)
        assertEquals(4L, silent.size)
        assertEquals("video/quicktime", silent.mime)
        assertEquals("video/mp4", stored("""{"url":"https://v.example/a","type":"text/html","size":0}""").mime)
    }

    @Test fun `an answer without a safe address isn't used`() {
        val answers = listOf(
            "", "[]", "{}", """{"url":"http://v.example/a.mp4"}""", """{"url":"https://v.example/a.mp4 x"}""", """{"url":"https://"}""", """{"url":7}""",
        )
        for (answer in answers) assertThrows(answer, Failure.BadAnswer::class.java) { stored(answer) }
    }

    // Sending it

    private fun server(vararg answers: MockResponse) = MockWebServer().also { server ->
        answers.forEach(server::enqueue)
        server.start()
        servers += server
    }

    private fun MockWebServer.address() = url("").toString()

    private fun send(video: BiteUpload.Ready, vararg to: MockWebServer, onProgress: (Double) -> Unit = {}) = runBlocking {
        BiteUpload.send(video, to.map { it.address() }, "Nostr x", client, isSafe = { true }, onProgress = onProgress)
    }

    @Test fun `the next server is tried when one refuses or says nothing useful`() {
        val full = server(MockResponse().setResponseCode(507))
        val odd = server(MockResponse().setBody("hello"))
        val good = server(MockResponse().setBody("""{"url":"https://good.example/a.mp4"}"""))
        val last = server()
        val parts = CopyOnWriteArrayList<Double>()
        assertEquals("https://good.example/a.mp4", send(video, full, odd, good, last) { parts += it }.url)
        assertEquals(listOf(1, 1, 1, 0), listOf(full, odd, good, last).map { it.requestCount })
        for (server in listOf(full, odd, good)) {
            val asked = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("PUT", asked.method)
            assertEquals("not /media, which makes another file of it", "/upload", asked.path)
            assertEquals("Nostr x", asked.getHeader("Authorization"))
            assertEquals("video/mp4", asked.getHeader("Content-Type"))
            assertEquals("clip", asked.body.readUtf8())
        }
        assertEquals(1.0, parts.last(), 0.0)
    }

    @Test fun `never to one without https`() {
        val plain = server(MockResponse().setBody("""{"url":"https://good.example/a.mp4"}"""))
        assertThrows(Failure.NoServer::class.java) {
            runBlocking { BiteUpload.send(video, listOf(plain.address()), "Nostr x", client) {} }
        }
        assertEquals(0, plain.requestCount)
    }

    @Test fun `it fails when no server takes it`() {
        val refused = assertThrows(Failure.Refused::class.java) { send(video, server(MockResponse().setResponseCode(413))) }
        assertEquals(413, refused.code)
        assertThrows(Failure.NoServer::class.java) { send(video) }
    }

    @Test fun `only an answer is the server's fault`() {
        assertTrue(listOf(Failure.Refused(413), Failure.BadAnswer(), Failure.NoServer()).all { it.isTheServers })
        assertFalse(Failure.Stalled().isTheServers)
    }

    @Test fun `cancelled isn't the next server's turn`() = runBlocking {
        val slow = server(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val good = server(MockResponse().setBody("""{"url":"https://good.example/a.mp4"}"""))
        val work = async(Dispatchers.Default) {
            BiteUpload.send(video, listOf(slow.address(), good.address()), "Nostr x", client, isSafe = { true }) {}
        }
        withContext(Dispatchers.IO) { slow.takeRequest(5, TimeUnit.SECONDS) }
        work.cancel()
        try {
            work.await()
            fail("it went on")
        } catch (_: CancellationException) {
        }
        assertEquals(0, good.requestCount)
    }

    // Taking long

    @Test fun `it only stalls when nothing moves, and the server gets longer to answer`() {
        val parts = mutableListOf<Double>()
        val watch = BiteUploadWatch { parts += it }
        fun wait(seconds: Int) = repeat(seconds) { watch.tick() }
        wait(29)
        assertFalse(watch.isStalled)
        for (sent in 1L..3L) {
            watch.moved(sent, 4)
            wait(29)
            assertFalse(watch.isStalled)
        }
        wait(1)
        assertTrue(watch.isStalled)
        watch.moved(4, 4)
        wait(119)
        assertFalse(watch.isStalled)
        wait(1)
        assertTrue(watch.isStalled)
        assertEquals(listOf(0.25, 0.5, 0.75, 1.0), parts)
    }

    @Test fun `a still that takes long is left out`() = runBlocking {
        assertEquals("https://v.example/a.jpg", BiteUpload.within(60_000) { "https://v.example/a.jpg" })
        assertNull(BiteUpload.within(60_000) { null })
        assertNull(BiteUpload.within(60_000) { error("made up") })
        // Goes on after it's cancelled, as a signer app may.
        assertNull(BiteUpload.within(50) { withContext(NonCancellable) { delay(1_000) }; "late" })
    }
}
