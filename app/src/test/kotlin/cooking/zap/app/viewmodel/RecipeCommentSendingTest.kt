package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.PublishResult
import cooking.zap.app.relay.QueuedEvent
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.PostProgress
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a reply to a recipe sends (#291). All events are made up. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecipeCommentSendingTest {
    private val cook = "c".repeat(64)
    private val ann = "a".repeat(64)
    private val relay = "wss://relay.example.com"

    private fun event(by: String, kind: Int, content: String, tags: List<List<String>>) =
        NostrEvent.createUnsigned(by, kind, content, tags, 100).withSignature("0".repeat(128))

    private fun recipe(dTag: String = "pasta", content: String = "## Ingredients\n- pasta\n\n## Directions\n1. Boil.") =
        event(cook, 30023, content, listOf(listOf("d", dTag), listOf("title", "Pasta"), listOf("t", "zapcooking")))

    private fun sent(recipe: NostrEvent, dTag: String = "pasta") = listOf(
        listOf("A", "30023:$cook:$dTag", relay), listOf("K", "30023"), listOf("P", cook, relay),
        listOf("a", "30023:$cook:$dTag", relay), listOf("k", "30023"), listOf("p", cook, relay),
        listOf("e", recipe.id, relay, cook),
    )

    private fun comment(parent: NostrEvent) = event(
        ann, Nip22.KIND_COMMENT, "nice", buildDraftReplyTags(parent, relay, recipeComments = true).second,
    )

    @Test fun `a reply to a recipe is a comment with the website's tags`() {
        for (dTag in listOf("pasta", "https://example.com/pasta?a=b")) {
            val recipe = recipe(dTag)
            assertEquals(Nip22.KIND_COMMENT to sent(recipe, dTag), buildDraftReplyTags(recipe, relay, recipeComments = true))
        }
    }

    @Test fun `a reply to a comment keeps the recipe and names the comment`() {
        val parent = comment(recipe())
        val (kind, tags) = buildDraftReplyTags(parent, relay, recipeComments = true)
        assertEquals(Nip22.KIND_COMMENT, kind)
        assertEquals(sent(recipe()).take(3), tags.take(3))
        assertEquals(listOf(listOf("e", parent.id, relay, ann), listOf("k", "1111"), listOf("p", ann, relay)), tags.drop(3))
    }

    @Test fun `replies to other posts and articles don't change, nor any reply while the switch is off`() {
        val note = event(cook, 1, "hi", emptyList())
        val article = recipe(content = "Just an article about pasta.")
        for (parent in listOf(note, article)) {
            assertEquals(1, buildDraftReplyTags(parent, relay, recipeComments = true).first)
            assertEquals(buildDraftReplyTags(parent, relay, recipeComments = false), buildDraftReplyTags(parent, relay, recipeComments = true))
        }
        assertEquals(1, buildDraftReplyTags(recipe(), relay, recipeComments = false).first)
    }

    @Test fun `a saved comment goes to the same recipe, also when the recipe isn't on the phone`() {
        val recipe = recipe("https://example.com/pasta?a=b")
        val (kind, tags) = buildDraftReplyTags(recipe, relay, recipeComments = true)
        val wrapper = event(ann, Nip37.KIND_DRAFT, "", Nip37.buildDraftTags("draft-1", kind))
        val draft = Nip37.parseDraft(wrapper, Nip37.serializeDraftContent(ann, kind, "nice", tags))!!
        val back = Nip37.extractReplyTargetContext(draft)!!
        assertEquals(recipe.id, back.eventId)
        assertEquals(kind to tags, buildDraftReplyTags(back.stubEvent, back.replyRelayHint, recipeComments = true))
    }

    @Test fun `a comment under an article isn't one under a recipe`() {
        val recipe = recipe()
        val parent = comment(recipe)
        val tags = buildDraftReplyTags(parent, relay, recipeComments = true).second
        assertTrue(isUnderRecipe(parent, tags) { _, _, _ -> recipe })
        assertFalse(isUnderRecipe(parent, tags) { _, _, _ -> recipe(content = "Just an article about pasta.") })
        assertTrue("not on the phone", isUnderRecipe(parent, tags) { _, _, _ -> null })
    }

    @Test fun `a comment counts as sent only once a relay takes it`() = runTest(UnconfinedTestDispatcher()) {
        val repo = EventRepository()
        val results = MutableSharedFlow<PublishResult>(extraBufferCapacity = 8)
        val event = comment(recipe())
        val steps = mutableListOf<String>()
        val progress = object : PostProgress {
            override suspend fun kept() = Unit
            override suspend fun sending(event: NostrEvent) { steps += "sending" }
            override fun sent() { steps += "sent" }
            override fun notSent() { steps += "not sent" }
        }
        fun queued(allWaiting: Boolean) = object : QueuedEvent {
            override fun withdraw(): Boolean { steps += "taken back"; return allWaiting }
            override fun done() { steps += "done" }
        }
        suspend fun send(allWaiting: Boolean = true, reached: () -> Int): Int {
            steps.clear()
            return sendRecipeComment(event, repo, results, reached, { 0 }, { _, _ -> }, progress, queued(allWaiting))
        }

        assertEquals(0, send(allWaiting = false) { results.tryEmit(PublishResult(relay, event.id, false, "no")); 2 })
        assertEquals("it may still be confirmed", listOf("sending", "taken back", "sent", "done"), steps)
        assertEquals(0, send { 0 })
        assertEquals(listOf("sending", "taken back", "not sent", "done"), steps)
        assertNull(repo.getEvent(event.id))

        // Answered while it's still being sent.
        assertEquals(2, send { results.tryEmit(PublishResult(relay, event.id, true, "")); 2 })
        assertEquals("nothing taken back", listOf("sending", "sent", "done"), steps)
        assertNotNull(repo.getEvent(event.id))
    }

    @Test fun `a comment that a relay got just before it was taken back waits for the answer`() = runTest(UnconfinedTestDispatcher()) {
        val repo = EventRepository()
        val results = MutableSharedFlow<PublishResult>(extraBufferCapacity = 8)
        val event = comment(recipe())
        val queued = object : QueuedEvent {
            override fun withdraw(): Boolean { results.tryEmit(PublishResult(relay, event.id, true, "")); return false }
            override fun done() = Unit
        }
        assertEquals(1, sendRecipeComment(event, repo, results, { 0 }, { 0 }, { _, _ -> }, queued = queued))
        assertNotNull(repo.getEvent(event.id))
    }

    @Test fun `trying again sends the same comment, unless the words or the place changed`() {
        val recipe = recipe()
        val tags = buildDraftReplyTags(recipe, relay, recipeComments = true).second
        val unsent = UnsentComment(event(ann, 1111, "nice", tags), tags)
        val otherHint = buildDraftReplyTags(recipe, "wss://other.example.com", recipeComments = true).second
        assertTrue(unsent.isSame(ann, "nice", tags))
        assertTrue(unsent.isSame(ann, "nice", otherHint))
        assertFalse(unsent.isSame(ann, "very nice", tags))
        assertFalse(unsent.isSame(cook, "nice", tags))
        assertFalse(unsent.isSame(ann, "nice", buildDraftReplyTags(recipe("soup"), relay, recipeComments = true).second))
    }
}
