package cooking.zap.app.repo

import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.KeptPost.State
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is kept of a post until a relay has it, and what the member is told. */
@OptIn(ExperimentalCoroutinesApi::class)
class KeptPostsTest {
    /** The phone's file, which outlives the app. */
    private class Phone : UnsentGroceryStore {
        val files = HashMap<String, String>()
        /** Files that can't be used now. */
        val broken = HashSet<String>()
        override fun read(author: String): String? = if (author in broken) error("not read") else files[author]
        override fun write(author: String, text: String?) {
            if (author in broken) error("not written")
            if (text == null) files.remove(author) else files[author] = text
        }
    }

    private val phone = Phone()
    private val ann = "a".repeat(64)
    private val bob = "b".repeat(64)
    private var events = 0

    private fun TestScope.app(show: String? = ann) = KeptPosts(phone, backgroundScope, 10_000, now = { 1_800_000_060_000 }, disk = StandardTestDispatcher(testScheduler)).also { it.show(show); runCurrent() }
    private fun event(text: String = "") = NostrEvent.createUnsigned(ann, 1, text, emptyList(), 1_800_000_000L + events++)

    @Test fun `a post is told about when no relay answers, until it is dismissed`() = runTest {
        val posts = app()
        val sent = posts.keep(ann, KeptPost(text = "Soup"))
        assertNull(posts.notice.value)
        sent.sending(event())
        sent.sent()
        advanceTimeBy(9_000)
        assertNull("too early", posts.notice.value)
        assertNull("still on its way", posts.forComposer(ann, null, null))
        advanceTimeBy(2_000)
        assertEquals(State.NOT_CONFIRMED, posts.notice.value?.state)

        // Not after a restart either, until the member closes it.
        val again = app()
        assertEquals(State.NOT_CONFIRMED, again.notice.value?.state)
        again.noticeSeen(ann, again.notice.value!!)
        runCurrent()
        assertNull(again.notice.value)
        val later = app()
        assertNull(later.notice.value)
        assertEquals("Soup", later.forComposer(ann, null, null)?.text)
    }

    @Test fun `an answer in time leaves nothing`() = runTest {
        val posts = app()
        val confirmed = ArrayList<Pair<String, Boolean>>()
        posts.onConfirmed = { _, post, now -> confirmed += post.text to now }
        val sent = posts.keep(ann, KeptPost(text = "Soup"))
        val event = event()
        sent.sending(event)
        sent.sent()
        posts.confirmed(event.id)
        posts.confirmed(event.id) // the second relay
        advanceTimeBy(60_000)
        assertNull(posts.notice.value)
        assertNull(posts.forComposer(ann, null, null))
        runCurrent()
        assertEquals(emptyMap<String, String>(), phone.files)
        assertEquals(listOf("Soup" to true), confirmed)
    }

    @Test fun `a late answer takes the text and the message away`() = runTest {
        val posts = app()
        val sent = posts.keep(ann, KeptPost(text = "Soup"))
        val event = event()
        sent.sending(event)
        sent.sent()
        advanceTimeBy(60_000)
        assertNotNull(posts.notice.value)
        posts.confirmed(event().id) // another post
        assertNotNull(posts.notice.value)
        posts.confirmed(event.id)
        assertNull(posts.notice.value)
        assertNull(posts.forComposer(ann, null, null))
    }

    @Test fun `also when the app was closed in between`() = runTest {
        val event = event()
        app().keep(ann, KeptPost(text = "Soup")).sending(event)
        // It may have gone out just before the app was closed.
        val posts = app()
        assertEquals(State.NOT_CONFIRMED, posts.notice.value?.state)
        var sentNow: Boolean? = null
        posts.onConfirmed = { _, _, now -> sentNow = now }
        posts.confirmed(event.id)
        assertNull(posts.notice.value)
        assertEquals(false, sentNow)
        runCurrent()
        assertEquals(emptyMap<String, String>(), phone.files)
    }

    @Test fun `closing the app before it was signed means it wasn't sent`() = runTest {
        app().keep(ann, KeptPost(text = "Soup", mentions = listOf("0,3,$bob"), draftId = "d1")).kept()
        val posts = app()
        assertEquals(State.NOT_SENT, posts.notice.value?.state)
        val kept = posts.forComposer(ann, null, null)!!
        assertEquals("Soup", kept.text)
        assertEquals(listOf("0,3,$bob"), kept.mentions)
        assertEquals("d1", kept.draftId)
    }

    @Test fun `a post no relay was given wasn't sent, and one that went out isn't called that`() = runTest {
        val posts = app()
        val none = posts.keep(ann, KeptPost(text = "One"))
        none.sending(event())
        none.notSent()
        assertEquals("One" to State.NOT_SENT, posts.notice.value?.let { it.text to it.state })
        posts.noticeSeen(ann, posts.notice.value!!)

        val out = posts.keep(ann, KeptPost(text = "Two"))
        out.sending(event())
        out.sent()
        out.notSent() // the work ended
        assertNull(posts.notice.value)
        advanceTimeBy(11_000)
        assertEquals("Two" to State.NOT_CONFIRMED, posts.notice.value?.let { it.text to it.state })
    }

    @Test fun `a new try takes the place of the old one, which can't change it`() = runTest {
        val posts = app()
        val first = posts.keep(ann, KeptPost(text = "Soup"))
        val old = event()
        first.sending(old)
        first.sent()
        advanceTimeBy(11_000)
        val kept = posts.forComposer(ann, null, null)!!

        val second = posts.keep(ann, KeptPost(text = "Soup, again"), replaces = kept.id)
        first.notSent()
        posts.confirmed(old.id)
        assertNull(posts.notice.value)
        second.notSent()
        assertEquals("Soup, again", posts.notice.value?.text)
        assertEquals("Soup, again", posts.forComposer(ann, null, null)?.text)
        posts.drop(ann, posts.notice.value!!.id)
        assertNull("only one was kept", posts.forComposer(ann, null, null))
    }

    /** Publishes [post] in place of the one the composer has, and no relay says it has it. */
    private suspend fun TestScope.unanswered(posts: KeptPosts, post: KeptPost, event: NostrEvent, replaces: String? = null) {
        posts.keep(ann, post, replaces).run { sending(event); sent() }
        advanceTimeBy(11_000)
    }

    @Test fun `the same words in the same place are the same post again`() = runTest {
        val (asked, other) = event("What did you cook?") to event("And you?")
        val hinted = asked.copy(tags = emptyList()).toJson().replace(",", ", ")
        val post = KeptPost(text = "Soup", replyTo = asked.toJson(), replyRelayHint = "wss://a.example.com", draftId = "1")
        val sent = event("Soup")
        for ((change, same) in listOf<Pair<KeptPost.() -> KeptPost, Boolean>>(
            Pair({ this }, true),
            Pair({ copy(replyTo = hinted, replyRelayHint = "", rootRelayHint = "wss://b.example.com", rootAuthor = bob, draftId = "2") }, true),
            Pair({ copy(text = "Soup!") }, false),
            Pair({ copy(replyTo = other.toJson()) }, false),
            Pair({ copy(replyTo = null) }, false),
            Pair({ copy(quoteTo = other.toJson()) }, false),
            Pair({ copy(media = "https://example.com/soup.jpg") }, false),
            Pair({ copy(mentions = listOf("0,4,$bob")) }, false),
            Pair({ copy(explicit = true) }, false),
            Pair({ copy(privateReply = true) }, false),
            Pair({ copy(poll = true, pollOptions = listOf("Leek", "Pea")) }, false),
        )) {
            phone.files.clear()
            unanswered(app(), post, sent)
            // Also after the app was closed.
            val posts = app()
            val kept = posts.notice.value!!
            val again = posts.keep(ann, post.change().copy(id = "again"), replaces = kept.id).again
            assertEquals(post.change().toString(), sent.id.takeIf { same }, again?.id)
        }
    }

    @Test fun `a post that no relay can have is signed anew`() = runTest {
        val posts = app()
        val first = posts.keep(ann, KeptPost(id = "1", text = "Soup"))
        first.sending(event("Soup"))
        first.notSent()
        assertNull(posts.keep(ann, KeptPost(id = "2", text = "Soup"), replaces = "1").again)
        assertNull("another post's words", posts.keep(ann, KeptPost(id = "3", text = "Soup")).again)
    }

    @Test fun `it's still the same post after a try that failed, or a change that was undone`() = runTest {
        val posts = app()
        val sent = event("Soup")
        unanswered(posts, KeptPost(id = "1", text = "Soup"), sent)
        val second = posts.keep(ann, KeptPost(id = "2", text = "Soup"), replaces = "1")
        second.sending(second.again!!)
        second.notSent()
        // Changed words that no relay got.
        val third = posts.keep(ann, KeptPost(id = "3", text = "Soup with dill"), replaces = "2")
        assertNull(third.again)
        third.sending(event("Soup with dill"))
        third.notSent()
        // Changed, and left.
        posts.takeBack(ann, "3") { KeptPost(text = "Stew") }
        posts.takeBack(ann, "3") { KeptPost(text = "Soup") }
        assertEquals(sent.id, posts.keep(ann, KeptPost(id = "4", text = "Soup"), replaces = "3").again?.id)
    }

    @Test fun `after a day it's a new post`() = runTest {
        var hours = 0
        val posts = KeptPosts(
            phone, backgroundScope, 10_000, now = { 1_800_000_000_000 + hours * 3_600_000L }, disk = StandardTestDispatcher(testScheduler),
        ).also { it.show(ann); runCurrent() }
        unanswered(posts, KeptPost(id = "1", text = "Soup"), event("Soup"))
        hours = 23
        assertNotNull(posts.keep(ann, KeptPost(id = "2", text = "Soup"), replaces = "1").again)
        hours = 25
        assertNull(posts.keep(ann, KeptPost(id = "3", text = "Soup"), replaces = "2").again)
    }

    @Test fun `one dated in the future, because the phone's clock was ahead, is a new post`() = runTest {
        // By how many minutes the clock was ahead when the post was signed.
        for ((ahead, same) in listOf(0 to true, 4 to true, 6 to false, 3 * 60 to false)) {
            phone.files.clear()
            val sent = event("Soup")
            val posts = KeptPosts(
                phone, backgroundScope, 10_000, now = { (sent.created_at - ahead * 60) * 1000 }, disk = StandardTestDispatcher(testScheduler),
            ).also { it.show(ann); runCurrent() }
            unanswered(posts, KeptPost(id = "1", text = "Soup"), sent)
            val again = posts.keep(ann, KeptPost(id = "2", text = "Soup"), replaces = "1").again
            assertEquals("$ahead minutes", sent.id.takeIf { same }, again?.id)
        }
    }

    @Test fun `a private reply isn't sent again as it was wrapped before`() = runTest {
        val posts = app()
        unanswered(posts, KeptPost(id = "1", text = "Soup", privateReply = true), event().copy(kind = 1059))
        assertEquals(State.NOT_CONFIRMED, posts.notice.value?.state)
        assertNull(posts.keep(ann, KeptPost(id = "2", text = "Soup", privateReply = true), replaces = "1").again)
    }

    @Test fun `text changed since isn't removed by an answer about the old text`() = runTest {
        for (changed in listOf(false, true)) {
            phone.files.clear()
            val posts = app()
            val sent = posts.keep(ann, KeptPost(text = "Soup"))
            val event = event()
            sent.sending(event)
            sent.sent()
            advanceTimeBy(11_000)
            val kept = posts.notice.value!!
            posts.noticeSeen(ann, kept)
            // The member opened it in the composer and left.
            posts.takeBack(ann, kept.id) { KeptPost(text = if (changed) "Soup with leeks" else "Soup") }
            posts.confirmed(event.id)
            assertEquals(if (changed) "Soup with leeks" else null, posts.forComposer(ann, null, null)?.text)
            assertNull(posts.notice.value)
        }
    }

    @Test fun `accounts are kept apart, and a removed one leaves nothing`() = runTest {
        val posts = app()
        val sent = posts.keep(ann, KeptPost(text = "Ann's"))
        posts.show(bob)
        runCurrent()
        sent.notSent()
        assertNull("Bob is signed in", posts.notice.value)
        assertNull(posts.forComposer(bob, null, null))
        posts.show(ann)
        assertEquals("Ann's", posts.notice.value?.text)

        posts.keep(bob, KeptPost(text = "Bob's"))
        val late = posts.keep(ann, KeptPost(text = "On its way"))
        posts.forget(ann)
        late.sending(event())
        late.notSent()
        assertNull(posts.notice.value)
        runCurrent()
        assertEquals(setOf(bob), phone.files.keys)
    }

    @Test fun `the composer gets the post that belongs there`() = runTest {
        val posts = app()
        val soup = event("soup")
        val stew = event("stew")
        posts.keep(ann, KeptPost(text = "New")).notSent()
        posts.keep(ann, KeptPost(text = "Answer", replyTo = soup.toJson())).notSent()
        posts.keep(ann, KeptPost(text = "Quote", quoteTo = soup.toJson())).notSent()
        posts.keep(ann, KeptPost(text = "On its way", replyTo = stew.toJson()))
        assertEquals("Answer", posts.forComposer(ann, soup.id, null)?.text)
        assertEquals("Quote", posts.forComposer(ann, null, soup.id)?.text)
        assertNull(posts.forComposer(ann, stew.id, null))
        // A new post gets the newest, with what it belongs to.
        assertEquals(soup, posts.forComposer(ann, null, null)?.quoteEvent())
    }

    @Test fun `a draft isn't offered while a post made from it is kept`() = runTest {
        val posts = app()
        val sent = posts.keep(ann, KeptPost(text = "Newer text", draftId = "d1"))
        assertTrue(posts.holdsDraft(ann, "d1"))
        assertFalse(posts.holdsDraft(ann, "d2"))
        assertFalse(posts.holdsDraft(ann, null))
        assertFalse(posts.holdsDraft(bob, "d1"))
        assertNull(posts.ofDraft(ann, "d1"))
        sent.notSent()
        assertEquals("Newer text", posts.ofDraft(ann, "d1")?.text)
    }

    @Test fun `without a file a post is kept while the app is open`() = runTest {
        phone.broken += listOf(ann, "${ann}_2")
        val posts = app()
        val post = posts.keep(ann, KeptPost(text = "Soup"))
        post.kept()
        post.notSent()
        assertEquals("Soup", posts.notice.value?.text)
        assertEquals("Soup", posts.forComposer(ann, null, null)?.text)
    }

    @Test fun `a file that can't be read is left alone, and its posts are back once it can`() = runTest {
        for (damaged in listOf(false, true)) {
            phone.files.clear()
            phone.broken.clear()
            app().keep(ann, KeptPost(text = "Old")).kept()
            val old = phone.files[ann]!!
            if (damaged) phone.files[ann] = "[{" else phone.broken += ann
            val there = phone.files[ann]

            val posts = app()
            posts.keep(ann, KeptPost(text = "New")).kept()
            assertEquals("the old file", there, phone.files[ann])
            assertEquals("New", app().forComposer(ann, null, null)?.text)
            assertEquals(there, phone.files[ann])

            phone.files[ann] = old
            phone.broken.clear()
            val again = app()
            assertEquals("New", again.forComposer(ann, null, null)?.text)
            again.drop(ann, again.forComposer(ann, null, null)!!.id)
            runCurrent()
            assertEquals("Old", app().forComposer(ann, null, null)?.text)
            assertEquals("only one file again", setOf(ann), phone.files.keys)
        }
    }

    @Test fun `a post published before the file was read doesn't replace what was in it`() = runTest {
        app().keep(ann, KeptPost(text = "Old")).kept()
        val posts = KeptPosts(phone, backgroundScope, 10_000, disk = StandardTestDispatcher(testScheduler))
        val new = posts.keep(ann, KeptPost(text = "New"))
        new.kept()
        new.notSent()
        runCurrent()
        val again = app()
        assertEquals("New", again.forComposer(ann, null, null)?.text)
        again.drop(ann, again.forComposer(ann, null, null)!!.id)
        assertEquals("Old", again.forComposer(ann, null, null)?.text)
    }

    @Test fun `an account removed while its file is read stays removed`() = runTest {
        app().keep(ann, KeptPost(text = "Old")).kept()
        val posts = KeptPosts(phone, backgroundScope, 10_000, disk = StandardTestDispatcher(testScheduler))
        posts.show(ann)
        posts.forget(ann)
        runCurrent()
        assertNull(posts.notice.value)
        assertEquals(emptyMap<String, String>(), phone.files)
    }

    @Test fun `logging out while a write waits leaves nothing`() = runTest {
        val posts = app()
        val sent = posts.keep(ann, KeptPost(text = "Soup"))
        posts.forget(ann)
        sent.notSent()
        runCurrent()
        assertEquals(emptyMap<String, String>(), phone.files)
        // Also one that is still working when the account is added again.
        posts.show(ann)
        sent.sending(event())
        runCurrent()
        assertNull(posts.notice.value)
        assertEquals(emptyMap<String, String>(), phone.files)
    }
}
