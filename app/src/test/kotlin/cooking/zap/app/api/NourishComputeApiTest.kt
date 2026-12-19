package cooking.zap.app.api

import cooking.zap.app.nostr.FakeNip98Signer
import cooking.zap.app.nostr.Nip98
import cooking.zap.app.nostr.Nip98HeaderCache
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.nostr.SignerRejectedException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

/**
 * `POST /api/nourish`, issue #343. The server takes the caller from a NIP-98
 * signature since frontend `3ece3896` (2026-10-08) and answers 401 without one.
 * Contract: `src/routes/api/nourish/+server.ts` and `membershipCheck.ts` at `56a2aadf`.
 */
class NourishComputeApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: ZapCookingApi
    private lateinit var signer: FakeNip98Signer
    private lateinit var baseUrl: String

    private val request = NourishComputeRequest(
        eventId = "11".repeat(32),
        title = "Crème brûlée 🍮",
        ingredients = listOf("4 egg yolks", "½ cup sugar"),
        tags = listOf("zapcooking", "dessert"),
        servings = "4",
        recipePubkey = "cd".repeat(32),
        recipeDTag = "https://example.com/creme-brulee",
        contentHash = "22".repeat(32),
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString().trimEnd('/')
        signer = FakeNip98Signer()
        api = ZapCookingApi(baseUrl = baseUrl, client = OkHttpClient(), nip98Cache = Nip98HeaderCache())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun signsTheExactBytesSent_andSendsNoPubkey() = runBlocking {
        server.enqueue(json(200, SCORED))
        api.computeNourish(request, signer)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/nourish", recorded.path)

        val bytes = recorded.body.readByteArray()
        val auth = authEvent(recorded.getHeader("Authorization"))
        assertEquals(27235, auth["kind"]!!.jsonPrimitive.content.toInt())
        assertEquals(signer.pubkeyHex, auth["pubkey"]!!.jsonPrimitive.content)
        assertEquals(Nip98.sha256Hex(bytes), tag(auth, "payload"))
        assertEquals("$baseUrl/api/nourish", tag(auth, "u"))
        assertEquals("POST", tag(auth, "method"))
        assertEquals(1, signer.signCount)

        val body = Json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
        assertFalse("the signature says who is asking", body.containsKey("pubkey"))
        // What the server needs to score the recipe and publish the score.
        assertEquals(
            setOf("eventId", "title", "ingredients", "tags", "servings", "recipePubkey", "recipeDTag", "contentHash"),
            body.keys,
        )
        assertEquals(request.recipePubkey, body["recipePubkey"]!!.jsonPrimitive.content)
        assertEquals(request.recipeDTag, body["recipeDTag"]!!.jsonPrimitive.content)
        assertEquals(request.contentHash, body["contentHash"]!!.jsonPrimitive.content)
    }

    @Test
    fun success_readsTheScoreFromTheAnswer() = runBlocking {
        server.enqueue(json(200, SCORED))
        val result = api.computeNourish(request, signer) as NourishComputeResult.Success
        assertEquals(7, result.score.overall)
        assertEquals(listOf("Add greens"), result.score.improvements)
    }

    @Test
    fun freshSignatureRejected_saysItWasNotSigned_andSendsOnce() = runBlocking {
        server.enqueue(json(401, AUTH_REQUIRED))
        assertEquals(
            NourishComputeResult.Error(ZapCookingApi.NOURISH_NOT_SIGNED_MESSAGE),
            api.computeNourish(request, signer),
        )
        assertEquals(1, server.requestCount)
    }

    @Test
    fun reusedSignatureRejected_signsAgainOnce() = runBlocking {
        server.enqueue(json(500, """{"success":false,"error":"boom"}"""))
        server.enqueue(json(401, AUTH_REQUIRED))
        server.enqueue(json(200, SCORED))

        assertEquals(NourishComputeResult.Error("boom"), api.computeNourish(request, signer))
        assertTrue(api.computeNourish(request, signer) is NourishComputeResult.Success)

        val first = server.takeRequest().getHeader("Authorization")
        assertEquals(first, server.takeRequest().getHeader("Authorization"))
        assertNotEquals(first, server.takeRequest().getHeader("Authorization"))
        assertEquals(2, signer.signCount)
    }

    @Test
    fun notAMember_isMembersOnly() = runBlocking {
        server.enqueue(json(403, """{"success":false,"error":"Premium membership required for Nourish"}"""))
        assertEquals(NourishComputeResult.MembersOnly, api.computeNourish(request, signer))
    }

    @Test
    fun signerDeclines_sendsNothing_andIsNotANetworkError() = runBlocking {
        for (failure in listOf(SignerRejectedException("no"), SignerCancelledException("closed"))) {
            signer.failure = failure
            assertEquals(
                NourishComputeResult.Error(ZapCookingApi.NOURISH_NOT_SIGNED_MESSAGE),
                api.computeNourish(request, signer),
            )
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun connectionDrops_isANetworkError() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals(
            NourishComputeResult.Error("Network error — please try again."),
            api.computeNourish(request, signer),
        )
    }

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun authEvent(header: String?): JsonObject {
        assertTrue("the request must be signed, was: $header", header.orEmpty().startsWith("Nostr "))
        val decoded = Base64.getDecoder().decode(header!!.removePrefix("Nostr "))
        return Json.parseToJsonElement(String(decoded, Charsets.UTF_8)).jsonObject
    }

    private fun tag(event: JsonObject, name: String): String? =
        event["tags"]!!.jsonArray.map { it.jsonArray }
            .firstOrNull { it.first().jsonPrimitive.content == name }
            ?.get(1)?.jsonPrimitive?.content

    private companion object {
        const val AUTH_REQUIRED = """{"success":false,"error":"Authentication required"}"""
        const val SCORED =
            """{"success":true,"scores":{"overall":{"score":7,"label":"Strong"},"gut":{"score":5}},"improvements":["Add greens"]}"""
    }
}
