package cooking.zap.app.repo

import cooking.zap.app.api.ZapCookingApi
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The member badge: who gets the chef hat, and what a missing answer must not do. */
@OptIn(ExperimentalCoroutinesApi::class)
class MemberBadgeRepositoryTest {

    private val ann = "a".repeat(64)
    private val bob = "b".repeat(64)

    private var time = 0L
    private val asked = mutableListOf<String>()

    private fun TestScope.repo(ask: suspend (String) -> MemberBadgeAnswer?) =
        MemberBadgeRepository(
            scope = TestScope(UnconfinedTestDispatcher(testScheduler)),
            now = { time },
        ) { asked += it; ask(it) }

    // --- Who gets a badge -------------------------------------------------

    @Test
    fun `a member gets the orange and white hat`() = runTest {
        val repo = repo { MemberBadgeAnswer(active = true, tier = "cook_plus") }
        repo.look(ann)
        assertEquals(mapOf(ann to MemberBadge("Cook+", 0xFFEC4700, 0xFFFFFFFF)), repo.badges.value)
    }

    @Test
    fun `a Founder gets the gold and brown hat`() = runTest {
        val repo = repo { MemberBadgeAnswer(active = true, tier = "founders") }
        repo.look(ann)
        assertEquals(MemberBadge("Founders Club", 0xFFF5B800, 0xFF33201A), repo.badges.value[ann])
    }

    @Test
    fun `other tiers have the website's labels and colors`() {
        assertEquals(MemberBadge("Pro Kitchen", 0xFF8B5CF6, 0xFFFFFFFF), memberBadgeFor("pro_kitchen"))
        assertEquals(MemberBadge("Lifetime", 0xFFEC4700, 0xFFFFFFFF), memberBadgeFor("lifetime"))
        assertEquals("Member", memberBadgeFor("member").label)
        assertEquals("Member", memberBadgeFor(null).label)
        assertEquals(MemberBadge("Test Kitchen", 0xFFEC4700, 0xFFFFFFFF), memberBadgeFor("test_kitchen"))
    }

    @Test
    fun `expired members and people who never joined get no badge`() = runTest {
        val repo = repo {
            MemberBadgeAnswer(active = false, tier = if (it == ann) "cook_plus" else "member")
        }
        repo.look(ann)
        repo.look(bob)
        assertEquals(listOf(ann, bob), asked)
        assertTrue(repo.badges.value.isEmpty())
    }

    @Test
    fun `a badge goes away once the membership has ended`() = runTest {
        var active = true
        val repo = repo { MemberBadgeAnswer(active, "cook_plus") }
        repo.look(ann)
        active = false
        time += MemberBadgeRepository.MEMBER_MS
        repo.look(ann)
        assertNull(repo.badges.value[ann])
    }

    // --- No answer is not "not a member" ----------------------------------

    @Test
    fun `left out of the answer shows nothing and is asked again soon`() = runTest {
        var answer: MemberBadgeAnswer? = null
        val repo = repo { answer }
        repo.look(ann)
        assertNull(repo.badges.value[ann])

        answer = MemberBadgeAnswer(active = true, tier = "member")
        time += MemberBadgeRepository.NO_ANSWER_MS
        repo.look(ann)
        assertEquals("Member", repo.badges.value[ann]?.label)
    }

    @Test
    fun `a failed lookup shows nothing and is asked again soon`() = runTest {
        var fail = true
        val repo = repo { if (fail) throw IOException("offline") else MemberBadgeAnswer(true, "member") }
        repo.look(ann)
        assertNull(repo.badges.value[ann])

        fail = false
        time += MemberBadgeRepository.NO_ANSWER_MS
        repo.look(ann)
        assertEquals("Member", repo.badges.value[ann]?.label)
    }

    @Test
    fun `no answer later on doesn't take a member's badge away`() = runTest {
        var next: () -> MemberBadgeAnswer? = { MemberBadgeAnswer(true, "founders") }
        val repo = repo { next() }
        repo.look(ann)
        for (gone in listOf<() -> MemberBadgeAnswer?>({ null }, { throw IOException("offline") })) {
            next = gone
            time += MemberBadgeRepository.MEMBER_MS
            repo.look(ann)
            assertEquals("Founders Club", repo.badges.value[ann]?.label)
        }
        assertEquals(3, asked.size)
    }

    // --- Two profiles, and few requests -----------------------------------

    @Test
    fun `a late answer lands on its own profile, not the one opened after it`() = runTest {
        val answers = mapOf(
            ann to CompletableDeferred<MemberBadgeAnswer>(),
            bob to CompletableDeferred<MemberBadgeAnswer>(),
        )
        val repo = repo { answers.getValue(it).await() }
        repo.look(ann)
        repo.look(bob)

        answers.getValue(bob).complete(MemberBadgeAnswer(active = false, tier = "member"))
        answers.getValue(ann).complete(MemberBadgeAnswer(active = true, tier = "founders"))
        assertEquals(setOf(ann), repo.badges.value.keys)
    }

    @Test
    fun `asks once while waiting, and not again until the answer is old`() = runTest {
        val first = CompletableDeferred<MemberBadgeAnswer>()
        val repo = repo { first.await() }
        repo.look(ann)
        repo.look(ann.uppercase())
        assertEquals(listOf(ann), asked)

        first.complete(MemberBadgeAnswer(true, "member"))
        time += MemberBadgeRepository.MEMBER_MS - 1
        repo.look(ann)
        assertEquals(1, asked.size)
        time += 1
        repo.look(ann)
        assertEquals(2, asked.size)
    }

    @Test
    fun `not a member is asked again after a minute, so a new member isn't kept waiting`() = runTest {
        val repo = repo { MemberBadgeAnswer(active = false, tier = "member") }
        repo.look(ann)
        time += MemberBadgeRepository.NOT_A_MEMBER_MS - 1
        repo.look(ann)
        assertEquals(1, asked.size)
        time += 1
        repo.look(ann)
        assertEquals(2, asked.size)
    }

    @Test
    fun `never asks about something that isn't a public key`() = runTest {
        val repo = repo { MemberBadgeAnswer(true, "member") }
        repo.look("")
        repo.look("npub1abc")
        assertTrue(asked.isEmpty())
    }

    // --- The website's answer ---------------------------------------------

    @Test
    fun `reads the website's answer, and tells left out from not a member`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val api = ZapCookingApi(
                baseUrl = server.url("/").toString().removeSuffix("/"),
                client = OkHttpClient(),
            )
            server.enqueue(
                MockResponse().setBody(
                    """{"$ann":{"active":true,"state":"active","tier":"founders","expiresAt":"2036-12-24T00:00:00.000Z"}}"""
                )
            )
            assertEquals(MemberBadgeAnswer(true, "founders"), api.getMemberBadgeAnswer(ann.uppercase()))
            assertEquals("/api/membership?pubkeys=$ann", server.takeRequest().path)

            server.enqueue(MockResponse().setBody("""{"$ann":{"active":false,"state":"inactive","tier":"member"}}"""))
            assertEquals(false, api.getMemberBadgeAnswer(ann)?.active)

            server.enqueue(MockResponse().setBody("{}").setHeader("X-Membership-Unresolved", ann))
            assertNull(api.getMemberBadgeAnswer(ann))

            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"membership lookup unavailable"}"""))
            assertTrue(runCatching { api.getMemberBadgeAnswer(ann) }.isFailure)
        } finally {
            server.shutdown()
        }
    }
}
