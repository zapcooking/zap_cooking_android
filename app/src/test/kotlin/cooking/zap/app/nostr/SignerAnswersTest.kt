package cooking.zap.app.nostr

import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** Which question an answer from the signer app belongs to, and when the next one starts. */
class SignerAnswersTest {
    /** A real one needs Android. */
    private class Question(private val type: String) : Intent() {
        override fun getStringExtra(name: String?): String? = if (name == "type") type else null
    }

    private fun CoroutineScope.ask(question: Intent) =
        async(start = CoroutineStart.UNDISPATCHED) { SignerIntentBridge.requestSign(question) }

    /** The question once it's there, with its page open, as the app's screen does it. */
    private suspend fun opened(question: Intent): SignRequest = shown(question).also { assertTrue(it.open()) }

    private suspend fun shown(question: Intent): SignRequest =
        withTimeout(5_000) { SignerIntentBridge.pendingRequest.first { it?.intent === question }!! }

    private fun test(what: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000, what) }

    /** A failed test must not hold up the next one. */
    @After fun close() {
        while (true) (SignerIntentBridge.pendingRequest.value ?: return).answer(SignResult.Cancelled)
    }

    @Test fun `the next question starts when the page of the one before has closed`() {
        for (late in listOf(SignResult.Success("1"), SignResult.Rejected, SignResult.Cancelled)) test {
            val first = Question("first")
            val one = async { withTimeoutOrNull(300) { SignerIntentBridge.requestSign(first) } }
            val firstPage = opened(first)
            assertNull(one.await()) // Whoever asked doesn't wait for the page.

            val second = Question("second")
            val third = Question("third")
            val two = ask(second)
            val three = ask(third)
            delay(50)
            assertSame(firstPage, SignerIntentBridge.pendingRequest.value)
            assertFalse("$late", two.isCompleted)

            firstPage.answer(late)
            opened(second).answer(SignResult.Success("2"))
            assertEquals(SignResult.Success("2"), two.await())
            opened(third).answer(SignResult.Success("3"))
            assertEquals(SignResult.Success("3"), three.await())
            assertNull(SignerIntentBridge.pendingRequest.value)
        }
    }

    @Test fun `a page that never answers is cancelled once our screen is in front again`() = test {
        val first = Question("first")
        val second = Question("second")
        val one = ask(first)
        val page = opened(first)
        val inFront = MutableStateFlow(true)
        val watch = launch(start = CoroutineStart.UNDISPATCHED) { page.cancelWhenPageIsGone(inFront, openedHere = true, afterMs = 200) }
        inFront.value = false // the page opens
        val two = ask(second)
        delay(400)
        assertFalse(one.isCompleted)
        assertFalse(two.isCompleted)

        inFront.value = true
        assertEquals(SignResult.Cancelled, one.await())
        watch.cancelAndJoin()
        page.answer(SignResult.Success("1"))
        val secondPage = opened(second)
        delay(50)
        assertFalse(two.isCompleted)
        secondPage.answer(SignResult.Success("2"))
        assertEquals(SignResult.Success("2"), two.await())
    }

    @Test fun `the same when whoever asked has stopped waiting`() = test {
        val first = Question("first")
        val second = Question("second")
        val one = ask(first)
        val page = opened(first)
        one.cancelAndJoin()
        val two = ask(second)
        val inFront = MutableStateFlow(false)
        val watch = launch { page.cancelWhenPageIsGone(inFront, openedHere = true, afterMs = 50) }
        delay(20)
        inFront.value = true
        opened(second).answer(SignResult.Success("2"))
        assertEquals(SignResult.Success("2"), two.await())
        watch.cancelAndJoin()
    }

    @Test fun `an answer in time counts when our screen comes back`() = test {
        val first = Question("first")
        val one = ask(first)
        val page = opened(first)
        val inFront = MutableStateFlow(false)
        val watch = launch { page.cancelWhenPageIsGone(inFront, openedHere = true, afterMs = 200) }
        delay(20)
        inFront.value = true
        delay(20)
        page.answer(SignResult.Success("1"))
        delay(300)
        assertEquals(SignResult.Success("1"), one.await())
        watch.cancelAndJoin()
    }

    @Test fun `with two windows our screen stays in front, and the answer can take longer`() = test {
        val first = Question("first")
        val one = ask(first)
        val page = opened(first)
        val watch = launch { page.cancelWhenPageIsGone(MutableStateFlow(true), openedHere = true, afterMs = 50) }
        delay(300)
        assertFalse(one.isCompleted)
        page.answer(SignResult.Success("1"))
        assertEquals(SignResult.Success("1"), one.await())
        watch.cancelAndJoin()
    }

    @Test fun `a new copy of our screen doesn't have to leave the front first`() = test {
        val first = Question("first")
        val one = ask(first)
        val page = opened(first)
        val watch = launch { page.cancelWhenPageIsGone(MutableStateFlow(true), openedHere = page.open(), afterMs = 50) }
        assertEquals(SignResult.Cancelled, one.await())
        watch.cancelAndJoin()
    }

    @Test fun `a question that isn't needed anymore doesn't open a page`() = test {
        val first = Question("first")
        val one = ask(first)
        val request = shown(first)
        one.cancelAndJoin()
        assertNull(SignerIntentBridge.pendingRequest.value)
        assertFalse(request.open())

        val second = Question("second")
        val two = ask(second)
        opened(second).answer(SignResult.Rejected)
        assertEquals(SignResult.Rejected, two.await())
    }

    @Test fun `a page opens once`() {
        val request = SignRequest(Question("any"))
        assertTrue(request.open())
        assertFalse(request.open())
    }

    @Test fun `questions wait their turn, and each gets its own answer`() = test {
        val first = Question("first")
        val second = Question("second")
        val one = ask(first)
        val two = ask(second)
        val firstPage = opened(first)
        assertFalse(two.isCompleted)
        firstPage.answer(SignResult.Success("1"))
        assertEquals(SignResult.Success("1"), one.await())
        val secondPage = opened(second)
        firstPage.answer(SignResult.Cancelled)
        delay(50)
        assertFalse(two.isCompleted)
        secondPage.answer(SignResult.Success("2"))
        assertEquals(SignResult.Success("2"), two.await())
    }

    @Test fun `a silent answer, a failed one and a stopped wait all pass the turn on`() = test {
        assertEquals(SignResult.Success("0"), SignerIntentBridge.requestSignWithRetry(Question("silent")) { "0" })
        val failed = runCatching { SignerIntentBridge.requestSignWithRetry(Question("fails")) { error("no") } }
        assertTrue(failed.exceptionOrNull() is IllegalStateException)

        val first = Question("first")
        val one = ask(first)
        val page = opened(first)
        val stopped = ask(Question("stopped"))
        stopped.cancelAndJoin()
        val last = Question("last")
        val three = ask(last)
        page.answer(SignResult.Success("1"))
        assertEquals(SignResult.Success("1"), one.await())
        opened(last).answer(SignResult.Success("3"))
        assertEquals(SignResult.Success("3"), three.await())
    }

    @Test fun `a question's id is random`() {
        val ids = List(20) { SignRequest(Question("any")).id }
        assertEquals(20, ids.toSet().size)
        for (id in ids) assertEquals(4, UUID.fromString(id).version())
    }
}
