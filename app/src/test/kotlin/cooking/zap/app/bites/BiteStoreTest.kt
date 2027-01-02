package cooking.zap.app.bites

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSink
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TeeDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.upstream.ParsingLoadable
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** Runs the real store of the video library against a video server on this machine. */
class BiteStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private val server = MockWebServer()
    private val network = OkHttpDataSource.Factory(OkHttpClient())
    private val asked = CopyOnWriteArrayList<RecordedRequest>()
    private val folder get() = File(temp.root, "bites")

    /** What the server does instead of sending the whole clip, for the next requests. */
    private val instead = ArrayDeque<(ByteArray, Int) -> MockResponse>()

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked += request
                val clip = clip(request.path!!)
                val from = request.getHeader("Range")?.let { Regex("bytes=(\\d+)-.*").find(it)!!.groupValues[1].toInt() } ?: 0
                // As real servers do.
                if (from >= clip.size) return MockResponse().setResponseCode(416)
                return (instead.removeFirstOrNull() ?: ::rest)(clip, from)
            }
        }
        server.start()
    }

    @After fun stop() = server.shutdown()

    @Test fun `a clip that repeats is downloaded once`() {
        val store = store()
        repeat(5) { assertArrayEquals(clip("/a.mp4"), store.play("/a.mp4")) }
        assertEquals(1, asked.size)
    }

    @Test fun `going back to a clip doesn't download it again`() {
        val store = store()
        for (name in listOf("/a.mp4", "/b.mp4", "/a.mp4", "/b.mp4")) assertArrayEquals(clip(name), store.play(name))
        assertEquals(listOf("/a.mp4", "/b.mp4"), asked.map { it.path })
    }

    @Test fun `the store stays within its limit, and what was watched longest ago goes first`() {
        val store = store(limit = 3L * SIZE)
        val names = (1..8).map { "/$it.mp4" }
        for (name in names) {
            assertArrayEquals(clip(name), store.play(name))
            assertTrue("${stored()} bytes", stored() <= 3L * SIZE)
        }
        assertEquals(3L * SIZE, stored())
        asked.clear()
        for (name in names.takeLast(3)) store.play(name)
        assertEquals(0, asked.size)
        store.play(names.first())
        assertEquals(1, asked.size)
    }

    @Test fun `a clip larger than the limit still plays`() {
        val store = store(limit = SIZE / 2L)
        repeat(2) { assertArrayEquals(clip("/a.mp4"), store.play("/a.mp4")) }
        assertTrue(stored() <= SIZE / 2L)
    }

    @Test fun `a download cut off halfway isn't the clip, and only the rest is fetched`() {
        val store = store()
        instead += ::cutOff
        assertFails { store.play("/a.mp4") }
        repeat(2) { assertArrayEquals(clip("/a.mp4"), store.play("/a.mp4")) }
        assertEquals(2, asked.size)
        val from = asked[1].getHeader("Range")!!.removePrefix("bytes=").substringBefore('-').toInt()
        assertTrue("asked from $from", from in 1..SIZE / 2)
    }

    @Test fun `a cut off download that doesn't say how long it is isn't kept`() {
        val store = store()
        // The player asks for a whole file with flags, and for a piece of a stream without.
        for ((name, flags) in listOf("/a.mp4" to FILE, "/piece1.ts" to 0)) {
            instead += ::endsEarlyWithoutLength
            // Nothing tells the player that this isn't all of it.
            assertEquals(SIZE / 2, store.play(name, flags = flags).size)
            assertEquals(0L, stored())
            assertArrayEquals(clip(name), store.play(name, flags = flags))
            asked.clear()
            assertArrayEquals(clip(name), store.play(name, flags = flags))
            assertEquals("Once it does say how long it is, it's kept", 0, asked.size)
            folder.deleteRecursively()
        }
    }

    @Test fun `the rest of a clip that ends early isn't its end either`() {
        val store = store()
        instead += ::cutOff
        instead += ::endsEarlyWithoutLength
        assertFails { store.play("/a.mp4") }
        assertFails { store.play("/a.mp4") }
        repeat(2) { assertArrayEquals(clip("/a.mp4"), store.play("/a.mp4")) }
        assertEquals(3, asked.size)
    }

    @Test fun `a clip left halfway by the player is completed later`() {
        val store = store()
        store.play("/a.mp4", upTo = SIZE / 2)
        repeat(2) { assertArrayEquals(clip("/a.mp4"), store.play("/a.mp4")) }
        assertEquals(2, asked.size)
    }

    @Test fun `a clip plays when the store can't be made`() {
        val file = temp.newFile()
        val store = BiteStore(File(file, "bites"), LIMIT, network)
        repeat(2) { assertArrayEquals(clip("/a.mp4"), store.play("/a.mp4")) }
        assertEquals(2, asked.size)
    }

    @Test fun `a clip plays when the store can't be written to any more`() {
        val store = store()
        store.play("/a.mp4")
        folder.deleteRecursively()
        folder.writeText("a file where the folder should be")
        repeat(2) { assertArrayEquals(clip("/b.mp4"), store.play("/b.mp4")) }
        assertArrayEquals(clip("/a.mp4"), store.play("/a.mp4"))
    }

    @Test fun `a clip goes on when the phone is full halfway`() {
        val clip = clip("/a.mp4")
        val sink = object : DataSink {
            var written = 0
            var failures = 0
            override fun open(dataSpec: DataSpec) = Unit
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                if (written + length > SIZE / 2) {
                    failures++
                    throw IOException("No space left on device")
                }
                written += length
            }
            override fun close() = throw IOException("No space left on device")
        }
        val source = TeeDataSource(ByteArrayDataSource(clip), SpareSink(sink))
        assertArrayEquals(clip, source.readAll(spec("/a.mp4")))
        assertEquals("After a failure nothing more is written: there would be a gap", 1, sink.failures)
    }

    @Test fun `the phone may clear the store while the app runs`() {
        val store = store()
        store.play("/a.mp4")
        folder.deleteRecursively()
        repeat(2) { assertArrayEquals(clip("/a.mp4"), store.play("/a.mp4")) }
        assertEquals(2, asked.size)
    }

    @Test fun `a new start empties the store`() {
        store().play("/a.mp4")
        // The library refuses a second store in the same folder, so this one gets a copy.
        val next = File(temp.root, "next")
        folder.copyRecursively(next)
        assertEquals(SIZE.toLong(), stored(next))
        val store = BiteStore(next, LIMIT, network)
        assertEquals(0L, stored(next))
        assertArrayEquals(clip("/a.mp4"), store.play("/a.mp4"))
        assertEquals(2, asked.size)
    }

    @Test fun `a clip is stored again once the store works again`() {
        val store = store()
        store.play("/a.mp4")
        folder.deleteRecursively()
        folder.writeText("a file where the folder should be")
        repeat(2) { assertArrayEquals(clip("/a.mp4"), store.play("/a.mp4")) }
        assertTrue(folder.delete())
        asked.clear()
        repeat(4) { assertArrayEquals(clip("/a.mp4"), store.play("/a.mp4")) }
        assertEquals(1, asked.size)
    }

    @Test fun `a playlist is asked for again, its pieces aren't`() {
        val store = store()
        for (playlist in listOf("/live.m3u8", "/manifest?id=1")) {
            asked.clear()
            repeat(3) {
                // As the player loads one.
                val loaded = ParsingLoadable.load(store.createDataSource(), { _, body -> body.readBytes() }, uri(playlist), C.DATA_TYPE_MANIFEST)
                assertArrayEquals(clip(playlist), loaded)
                store.play("$playlist-piece1", flags = 0)
            }
            assertEquals(listOf(playlist, "$playlist-piece1", playlist, playlist), asked.map { it.path })
        }
    }

    private fun store(limit: Long = LIMIT) = BiteStore(folder, limit, network)

    private fun stored(folder: File = this.folder) = folder.walk().filter { it.extension == "exo" }.sumOf { it.length() }

    private fun spec(path: String, flags: Int = FILE) = DataSpec.Builder().setUri(uri(path)).setFlags(flags).build()

    private fun uri(path: String) = Uri.parse(server.url(path).toString())

    private fun BiteStore.play(path: String, upTo: Int = Int.MAX_VALUE, flags: Int = FILE) =
        createDataSource().readAll(spec(path, flags), upTo)

    private fun DataSource.readAll(spec: DataSpec, upTo: Int = Int.MAX_VALUE): ByteArray {
        val all = ByteArrayOutputStream()
        try {
            open(spec)
            val buffer = ByteArray(4_096)
            while (all.size() < upTo) {
                val count = read(buffer, 0, buffer.size)
                if (count == C.RESULT_END_OF_INPUT) break
                all.write(buffer, 0, count)
            }
        } finally {
            close()
        }
        return all.toByteArray()
    }

    private fun assertFails(play: () -> Unit) {
        val failed = try { play(); false } catch (_: IOException) { true }
        assertTrue("It should fail, so that the player tries again", failed)
    }

    private fun clip(path: String) = ByteArray(SIZE) { (it * 31 + path.hashCode() + it / 251).toByte() }

    private fun rest(clip: ByteArray, from: Int): MockResponse {
        val body = Buffer().write(clip, from, clip.size - from)
        return if (from == 0) MockResponse().setBody(body)
        else MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $from-${clip.size - 1}/${clip.size}").setBody(body)
    }

    private fun cutOff(clip: ByteArray, from: Int) =
        rest(clip, from).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)

    private fun endsEarlyWithoutLength(clip: ByteArray, from: Int): MockResponse =
        rest(clip, from).setBody(Buffer().write(clip, from, (clip.size - from) / 2)).removeHeader("Content-Length")
            .removeHeader("Content-Range").setHeader("Connection", "close").setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)

    private companion object {
        const val SIZE = 200_000
        const val LIMIT = 10L * SIZE

        /** What the player sets for an ordinary video file. */
        const val FILE = DataSpec.FLAG_DONT_CACHE_IF_LENGTH_UNKNOWN or DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION
    }
}
