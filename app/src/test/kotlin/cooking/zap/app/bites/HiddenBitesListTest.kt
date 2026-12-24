package cooking.zap.app.bites

import cooking.zap.app.api.ZapCookingApi
import cooking.zap.app.viewmodel.FakeSharedPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The app's real request for the hidden list, against a made-up website. */
class HiddenBitesListTest {
    private val server = MockWebServer()
    private val prefs = FakeSharedPreferences()
    private var time = 1_800_000_000_000L
    private val hour = 60 * 60 * 1000L

    @Before fun up() = server.start()
    @After fun down() = server.shutdown()

    private fun open(): HiddenBitesList {
        val api = ZapCookingApi(baseUrl = server.url("/").toString().trimEnd('/'), client = OkHttpClient())
        return HiddenBitesList(prefs, api::getHiddenBites) { time }
    }

    private fun answer(body: String, code: Int = 200) = server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    private fun list(vararg ids: String, version: Int = 1) =
        """{"version":$version,"pubkeys":["ana"],"addresses":[],"ids":[${ids.joinToString { "\"$it\"" }}],"later":1}"""

    @Test fun `the list is asked for without saying who asks`() = runBlocking {
        answer(list("one"))
        val hidden = open().apply { refresh() }.hidden.value
        assertEquals(HiddenBites(1, setOf("ana"), emptySet(), setOf("one")), hidden)
        val request = server.takeRequest()
        assertEquals("GET /api/bites/hidden", "${request.method} ${request.path}")
        assertNull(request.getHeader("Authorization"))
    }

    @Test fun `the last good copy holds through failures and a restart`() = runBlocking {
        answer(list("one"))
        open().refresh()
        val bad = listOf(
            "" to 500, "<html>" to 200, "{}" to 200,
            """{"version":1,"pubkeys":[],"addresses":[]}""" to 200,
            """{"version":1,"pubkeys":null,"addresses":[],"ids":[]}""" to 200,
            list("two", version = 2) to 200,
        )
        for ((body, code) in bad) {
            time += 2 * hour
            answer(body, code)
            val again = open()
            assertEquals("before asking", setOf("one"), again.hidden.value.ids)
            again.refresh()
            assertEquals("$code $body", setOf("one"), again.hidden.value.ids)
        }
        assertEquals(1 + bad.size, server.requestCount)
        assertEquals(setOf("one"), open().hidden.value.ids)
    }

    @Test fun `a good copy lasts an hour, and a failure is tried again at once`() = runBlocking {
        val list = open()
        answer("", 500)
        list.refresh()
        answer(list("one"))
        list.refresh()
        assertEquals(setOf("one"), list.hidden.value.ids)
        time += hour - 1
        list.refresh()
        open().refresh()
        assertEquals(2, server.requestCount)
        time += 1
        answer(list("two"))
        list.refresh()
        assertEquals("one was taken off the list", setOf("two"), list.hidden.value.ids)
    }

    @Test fun `a clock set back doesn't keep an old copy`() = runBlocking {
        answer(list("one"))
        open().refresh()
        time -= 48 * hour
        answer(list("two"))
        assertEquals(setOf("two"), open().apply { refresh() }.hidden.value.ids)
    }

    @Test fun `a saved copy that can't be read is asked for again`() = runBlocking {
        prefs.values["list"] = "{"
        prefs.values["fetched_at"] = time
        val list = open()
        assertTrue(list.hidden.value == HiddenBites.NONE)
        answer(list("one"))
        list.refresh()
        assertEquals(setOf("one"), list.hidden.value.ids)
    }
}
