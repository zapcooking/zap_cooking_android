package cooking.zap.app.api

import cooking.zap.app.report.ReportSaved
import cooking.zap.app.report.SiteReport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** What our server is sent for a report, and which of its answers count as "sent". */
class ReportApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: ZapCookingApi

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        api = ZapCookingApi(server.url("/").toString().trimEnd('/'), OkHttpClient())
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `sends the post, its author, the reason, the note and the app, and nothing else`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        val saved = api.sendReport(SiteReport("cd".repeat(32), "ef".repeat(32), "spam", "ads"))

        assertEquals(ReportSaved.STORED, saved)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/reads/moderation/report", request.path)
        assertNull(request.getHeader("Authorization"))
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(
            mapOf(
                "pubkey" to "cd".repeat(32),
                "eventId" to "ef".repeat(32),
                "reason" to "spam",
                "details" to "ads",
                "app" to "android",
            ),
            body.mapValues { it.value.jsonPrimitive.content },
        )
    }

    @Test
    fun `a report of a person has no post`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        api.sendReport(SiteReport("cd".repeat(32), null, "harassment", null))
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(setOf("pubkey", "reason", "app"), body.keys)
    }

    @Test
    fun `only ok true is stored`() {
        assertEquals(ReportSaved.STORED, ZapCookingApi.mapReportResponse(200, """{"ok":true}"""))
        for ((code, body) in listOf(
            200 to """{"ok":false}""", 200 to "{}", 200 to "<html>", 200 to "",
            400 to """{"error":"bad_request"}""", 503 to """{"ok":false,"error":"not_stored"}""",
            500 to """{"ok":true}""",
        )) {
            assertEquals("$code $body", ReportSaved.NOT_STORED, ZapCookingApi.mapReportResponse(code, body))
        }
        assertEquals(ReportSaved.TOO_MANY, ZapCookingApi.mapReportResponse(429, """{"error":"rate_limited"}"""))
    }

    @Test
    fun `no connection is not stored`() = runBlocking {
        server.shutdown()
        assertEquals(ReportSaved.NOT_STORED, api.sendReport(SiteReport("cd".repeat(32), null, "spam", null)))
    }
}
