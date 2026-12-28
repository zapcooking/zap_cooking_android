package cooking.zap.app.bites

import cooking.zap.app.bites.FreshCooks.Answer
import cooking.zap.app.viewmodel.FakeSharedPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** The app's real question to the Fresh relay, against a made-up one. */
class FreshCooksTest {
    private val server = MockWebServer()
    private val prefs = FakeSharedPreferences()
    private var time = 1_800_000_000_000L
    private val hour = 60 * 60 * 1000L
    private val ana = "a1".repeat(32)
    private val ben = "b2".repeat(32)

    @Before fun up() = server.start()
    @After fun down() = server.shutdown()

    private fun open() = FreshCooks(prefs, FreshLookup(server.url("/trust").toString(), OkHttpClient())::ask) { time }
    private fun answer(vararg inFresh: String) =
        server.enqueue(MockResponse().setBody("""{"trusted":[${inFresh.joinToString { "\"$it\"" }}],"later":1}"""))
    private fun fail(code: Int) = server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":"no"}"""))
    private fun next() = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "nothing was asked" }
    private fun asked(): List<String> = Json.parseToJsonElement(next().body.readUtf8())
        .jsonObject.getValue("pubkeys").jsonArray.map { it.jsonPrimitive.content }

    @Test fun `only a clear answer counts, and the relay isn't told who asks`() = runBlocking {
        answer(ana)
        val cooks = open()
        cooks.check(listOf(ana, ben, ana))
        assertEquals(mapOf(ana to Answer.YES, ben to Answer.NO), cooks.answers.value)
        val request = next()
        assertEquals("POST /trust", "${request.method} ${request.path}")
        assertNull(request.getHeader("Authorization"))
        assertEquals("""{"pubkeys":["$ana","$ben"]}""", request.body.readUtf8())
    }

    @Test fun `busy, starting up, offline or a strange answer says nothing about anyone`() = runBlocking {
        val cooks = open()
        val failures = listOf(
            MockResponse().setResponseCode(429), MockResponse().setResponseCode(503),
            MockResponse().setBody("{}"), MockResponse().setBody("<html>"),
        )
        for (failure in failures) {
            server.enqueue(failure)
            cooks.check(listOf(ana))
            assertEquals("$failure", mapOf(ana to Answer.FAILED), cooks.answers.value)
        }
        val offline = FreshCooks(prefs, { throw java.io.IOException("offline") }) { time }
        offline.check(listOf(ana))
        assertEquals(mapOf(ana to Answer.FAILED), offline.answers.value)
        answer(ana)
        cooks.check(listOf(ana))
        assertEquals("a failure is never kept", mapOf(ana to Answer.YES), cooks.answers.value)
    }

    @Test fun `without an answer, a yes holds for a day and a no isn't used`() = runBlocking {
        answer(ana)
        open().check(listOf(ana, ben))
        time += 24 * hour - 1
        fail(503)
        open().run {
            check(listOf(ana, ben))
            assertEquals(mapOf(ana to Answer.YES, ben to Answer.FAILED), answers.value)
        }
        time += 1
        fail(429)
        open().run {
            check(listOf(ana))
            assertEquals(mapOf(ana to Answer.FAILED), answers.value)
        }
    }

    @Test fun `an answer is kept for an hour, also after a restart, and only new creators are asked about`() = runBlocking {
        answer(ana)
        open().check(listOf(ana))
        assertEquals(listOf(ana), asked())
        time += hour - 1
        answer(ben)
        val cooks = open()
        cooks.check(listOf(ana, ben))
        assertEquals(listOf(ben), asked())
        assertEquals(mapOf(ana to Answer.YES, ben to Answer.YES), cooks.answers.value)
        time += 1
        answer()
        cooks.check(listOf(ana, ben))
        assertEquals(listOf(ana), asked())
        assertEquals("she left Fresh", Answer.NO, cooks.answers.value[ana])
    }

    @Test fun `more than 250 creators are asked about in batches, and one failed batch doesn't undo the others`() = runBlocking {
        val many = (1..600).map { it.toString(16).padStart(64, '0') }
        answer(many[0])
        fail(429)
        answer(many[599])
        val cooks = open()
        cooks.check(many)
        assertEquals(listOf(250, 250, 100), List(3) { asked().size })
        val got = cooks.answers.value
        assertEquals(Answer.YES, got[many[0]])
        assertEquals(Answer.NO, got[many[1]])
        assertTrue(many.subList(250, 500).all { got[it] == Answer.FAILED })
        assertEquals(Answer.YES, got[many[599]])
    }

    @Test fun `one strange account doesn't spoil the question for the others`() = runBlocking {
        answer(ana)
        val cooks = open()
        cooks.check(listOf(ana.uppercase(), "x", ana))
        assertEquals(listOf(ana), asked())
        assertEquals(mapOf(ana.uppercase() to Answer.NO, "x" to Answer.NO, ana to Answer.YES), cooks.answers.value)
    }

    @Test fun `starting over keeps only what the past hour says`() = runBlocking {
        answer(ana)
        val cooks = open()
        cooks.check(listOf(ana))
        fail(503)
        cooks.check(listOf(ana, ben))
        cooks.startOver()
        assertEquals(mapOf(ana to Answer.YES), cooks.answers.value)
        time += hour
        cooks.startOver()
        assertFalse(ana in cooks.answers.value)
    }
}
