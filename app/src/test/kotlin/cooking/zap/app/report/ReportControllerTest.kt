package cooking.zap.app.report

import cooking.zap.app.nostr.FakeNip98Signer
import cooking.zap.app.nostr.Nip56
import cooking.zap.app.nostr.Nip56.ReportCategory
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.report.ReportController.Problem
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.PantryPosts
import cooking.zap.app.viewmodel.FakeSharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReportControllerTest {
    private val me = "ab".repeat(32)
    private val other = "cd".repeat(32)
    private val post = ReportTarget(other, eventId = "ef".repeat(32))

    private var account: String? = me
    private var signer: NostrSigner? = FakeNip98Signer(me)
    private var answer: suspend () -> ReportSaved = { ReportSaved.STORED }
    private val order = mutableListOf<String>()
    private val saved = mutableListOf<SiteReport>()
    private val published = mutableListOf<Pair<NostrEvent, ReportTarget.Group?>>()
    private val blocked = mutableListOf<String>()
    private val removed = mutableListOf<ReportTarget>()
    private val reported = ReportedPosts(FakeSharedPreferences())

    private val pantry = PantryPosts()

    private val reporter = ReportController(
        scope = TestScope(UnconfinedTestDispatcher()),
        reported = reported,
        account = { account },
        signer = { signer },
        save = { order += "save"; saved += it; answer() },
        publish = { event, group -> order += "publish"; published += event to group },
        removeFromScreens = { removed += it },
        isBlocked = { it in blocked },
        block = { blocked += it },
        staysInPantry = pantry::holds,
    )

    private val state get() = reporter.state.value

    private fun report(target: ReportTarget, category: ReportCategory, note: String = "") {
        reporter.open(target)
        reporter.choose(category)
        reporter.writeNote(note)
        reporter.send()
    }

    @Test
    fun `nothing is chosen at first, and nothing is sent without a reason`() {
        reporter.open(post)
        assertNull(state!!.category)
        reporter.send()
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `spam goes to us first, then out once, and is hidden here`() {
        report(post, ReportCategory.SPAM, "  ads ")
        assertEquals(listOf(SiteReport(other, post.eventId, "spam", "ads")), saved)
        assertEquals(listOf("save", "publish"), order)
        val (event, group) = published.single()
        assertNull(group)
        assertEquals(Nip56.KIND_REPORT, event.kind)
        assertEquals(me, event.pubkey)
        assertEquals("[Spam] ads", event.content)
        assertEquals(listOf(listOf("p", other, "spam"), listOf("e", post.eventId, "spam")), event.tags)
        assertTrue(state!!.sent)
        assertTrue(reported.isHidden(post.eventId!!))
        assertEquals(listOf(post), removed)
    }

    @Test
    fun `child safety and illegal content are never published, whether or not they were stored`() {
        for (group in listOf(null, ReportTarget.Group("g", "wss://group.example", listOf(other)))) {
            for (category in listOf(ReportCategory.CHILD_SAFETY, ReportCategory.ILLEGAL)) {
                for (result in ReportSaved.entries) {
                    answer = { result }
                    report(post.copy(group = group), category)
                    assertFalse(state!!.isPublic)
                    reporter.close()
                }
            }
        }
        assertEquals(12, saved.size)
        assertTrue(published.isEmpty())
        assertEquals(0, (signer as FakeNip98Signer).signCount)
    }

    @Test
    fun `when it isn't stored nothing is published or hidden, and trying again publishes once`() {
        answer = { ReportSaved.NOT_STORED }
        report(post, ReportCategory.SPAM, "ads")
        assertEquals(Problem.NOT_SENT, state!!.problem)
        assertEquals(ReportCategory.SPAM, state!!.category)
        assertEquals("ads", state!!.note)
        assertFalse(state!!.sending)
        assertTrue(published.isEmpty())
        assertFalse(reported.isHidden(post.eventId!!))

        answer = { ReportSaved.STORED }
        reporter.send()
        assertTrue(state!!.sent)
        assertEquals(1, published.size)
        reporter.send()
        assertEquals(2, saved.size)
    }

    @Test
    fun `a failure while saving is told like any other`() {
        answer = { error("no network") }
        report(post, ReportCategory.OTHER)
        assertEquals(Problem.NOT_SENT, state!!.problem)
    }

    @Test
    fun `over the limit it says so and keeps the note`() {
        answer = { ReportSaved.TOO_MANY }
        report(post, ReportCategory.HARASSMENT, "rude")
        assertEquals(Problem.TOO_MANY, state!!.problem)
        assertEquals("rude", state!!.note)
        assertTrue(published.isEmpty())
    }

    @Test
    fun `it is sent once ours is stored, even if the public one fails`() {
        (signer as FakeNip98Signer).failure = IllegalStateException("refused")
        report(post, ReportCategory.SPAM)
        assertTrue(state!!.sent)
        assertNull(state!!.problem)
        assertTrue(published.isEmpty())
    }

    @Test
    fun `an account that can't sign reports to us only`() {
        signer = null
        for (category in ReportCategory.entries) {
            report(post, category)
            assertFalse(state!!.isPublic)
            assertTrue(state!!.sent)
            reporter.close()
        }
        assertEquals(ReportCategory.entries.size, saved.size)
        assertTrue(published.isEmpty())
    }

    @Test
    fun `a signer left over from another account isn't used`() {
        signer = FakeNip98Signer("12".repeat(32))
        report(post, ReportCategory.SPAM)
        assertFalse(state!!.isPublic)
        assertTrue(published.isEmpty())
    }

    @Test
    fun `a private reply is never named in a public report`() {
        report(post.copy(isPrivate = true), ReportCategory.HARASSMENT)
        assertEquals(1, saved.size)
        assertTrue(published.isEmpty())
    }

    @Test
    fun `an unsigned post is only reported to us, even when nothing marks it as private`() {
        val unsigned = NostrEvent.createUnsigned(other, 1, "made-up words", emptyList())
        report(ReportTarget.of(unsigned), ReportCategory.SPAM)
        assertEquals(unsigned.id, saved.single().eventId)
        assertFalse(state!!.isPublic)
        assertTrue(state!!.sent)
        assertTrue(published.isEmpty())
        assertEquals(0, (signer as FakeNip98Signer).signCount)

        reporter.close()
        report(ReportTarget.of(unsigned.withSignature("0".repeat(128))), ReportCategory.SPAM)
        assertEquals(1, published.size)
    }

    /** A post, a photo, an article or recipe, and a video, as each screen's menu reports them. */
    @Test
    fun `ZC-SEC-129 a post only seen in the Pantry is only reported to us, from every screen`() {
        for (kind in listOf(1, 20, 30023, 22)) {
            val event = NostrEvent.createUnsigned(other, kind, "made-up words", listOf(listOf("d", "x"))).withSignature("0".repeat(128))
            pantry.arrived(event, RelayConfig.MEMBERS_RELAY)
            report(ReportTarget.of(event), ReportCategory.SPAM)
            assertEquals(event.id, saved.last().eventId)
            assertFalse("the window says so too", state!!.isPublic)
            assertTrue(state!!.sent)
            assertTrue(published.isEmpty())
            assertEquals(0, (signer as FakeNip98Signer).signCount)
            reporter.close()

            // Once it came from another relay, it's public like any other.
            pantry.arrived(event, "wss://relay.example.com")
            report(ReportTarget.of(event), ReportCategory.SPAM)
            assertEquals(event.id, published.single().first.tags.single { it[0] == "e" }[1])
            reporter.close()
            published.clear()
            signer = FakeNip98Signer(me)
        }
    }

    @Test
    fun `a chat message's report still goes to its room, which is in the Pantry`() {
        val message = NostrEvent.createUnsigned(other, 9, "made-up words", listOf(listOf("h", "g"))).withSignature("0".repeat(128))
        pantry.arrived(message, RelayConfig.MEMBERS_RELAY)
        val group = ReportTarget.Group("g", RelayConfig.MEMBERS_RELAY, listOf("34".repeat(32)))
        report(ReportTarget(other, message.id, group = group), ReportCategory.SPAM)
        assertEquals(group, published.single().second)
    }

    @Test
    fun `a spam report from a group also goes to its admins and relay`() {
        val group = ReportTarget.Group("g", "wss://group.example", listOf("34".repeat(32)))
        report(post.copy(group = group), ReportCategory.SPAM)
        assertEquals(1, saved.size)
        val (event, to) = published.single()
        assertEquals(group, to)
        assertTrue(listOf("h", "g") in event.tags)
        assertTrue(listOf("p", "34".repeat(32)) in event.tags)
        for (admin in Nip56.PANTRY_MOD_ADMINS) assertTrue(listOf("p", admin) in event.tags)
    }

    @Test
    fun `a person has no post to hide`() {
        report(ReportTarget(other), ReportCategory.HARASSMENT)
        assertNull(saved.single().eventId)
        assertEquals(listOf(listOf("p", other, "other")), published.single().first.tags)
        assertTrue(reported.hidden.value.isEmpty())
        assertTrue(removed.isEmpty())
    }

    @Test
    fun `a recipe's address stays on the phone`() {
        val recipe = ReportTarget(other, "ef".repeat(32), address = "30023:$other:secret-soup")
        report(recipe, ReportCategory.SPAM)
        assertFalse(saved.toString().contains("secret-soup"))
        assertFalse(published.single().first.toJson().contains("secret-soup"))
        assertTrue(reported.isHidden(recipe.address!!))
    }

    @Test
    fun `your own posts can't be reported`() {
        reporter.open(ReportTarget(me, "ef".repeat(32)))
        assertNull(state)
    }

    @Test
    fun `it can't be closed, changed or sent twice while it's sending`() {
        val gate = CompletableDeferred<ReportSaved>()
        answer = { gate.await() }
        report(post, ReportCategory.SPAM)
        reporter.close()
        reporter.choose(ReportCategory.ILLEGAL)
        reporter.open(ReportTarget("99".repeat(32)))
        reporter.send()
        assertEquals(1, saved.size)
        assertTrue(state!!.sending)
        gate.complete(ReportSaved.STORED)
        assertEquals(ReportCategory.SPAM, state!!.category)
        assertEquals(post, state!!.target)
        assertEquals(1, published.size)
    }

    @Test
    fun `after switching accounts nothing is done as the new one`() {
        reporter.open(post)
        reporter.choose(ReportCategory.SPAM)
        account = "12".repeat(32)
        reporter.send()
        assertNull(state)
        assertTrue(saved.isEmpty())

        account = me
        val gate = CompletableDeferred<ReportSaved>()
        answer = { gate.await() }
        report(post, ReportCategory.SPAM)
        account = "12".repeat(32)
        signer = FakeNip98Signer("12".repeat(32))
        gate.complete(ReportSaved.STORED)
        assertTrue(published.isEmpty())
        reporter.blockPerson()
        assertTrue(blocked.isEmpty())
        assertNull(state)
    }

    @Test
    fun `blocking is a separate choice, only after it's sent`() {
        reporter.open(post)
        reporter.blockPerson()
        assertTrue(blocked.isEmpty())
        reporter.choose(ReportCategory.CHILD_SAFETY)
        reporter.send()
        assertTrue(blocked.isEmpty())
        assertTrue(state!!.canBlock)
        reporter.blockPerson()
        assertEquals(listOf(other), blocked)
        assertTrue(state!!.blocked)

        reporter.close()
        report(post, ReportCategory.SPAM)
        assertNotNull(state)
        assertFalse(state!!.canBlock)
    }

    @Test
    fun `a note is cut where the server cuts it`() {
        report(post, ReportCategory.OTHER, "a".repeat(600))
        assertEquals(500, saved.single().note!!.length)
    }
}
