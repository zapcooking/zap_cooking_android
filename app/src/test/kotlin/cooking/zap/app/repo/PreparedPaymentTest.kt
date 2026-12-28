package cooking.zap.app.repo

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/** Made-up invoices, addresses and answers only; no wallet and no network. */
@OptIn(ExperimentalCoroutinesApi::class)
class PreparedPaymentTest {
    private val prepared = PreparedPayment<Any, String>()
    private val waiting = ArrayDeque<Continuation<Result<String>>>()
    private val answers = mutableListOf<String?>()

    /** A wallet that doesn't notice being cancelled: it still answers, later. */
    private val slow: suspend (Any) -> Result<String> = { suspendCoroutine { waiting.addLast(it) } }
    private val note: (Result<String>) -> Unit = { answers.add(it.getOrNull()) }

    /** Requests go in `backgroundScope`: an unanswered one must not keep a failed test from ending. */
    private fun test(body: suspend kotlinx.coroutines.test.TestScope.() -> Unit) =
        runTest(UnconfinedTestDispatcher(), testBody = body)

    @Test fun `a late answer is dropped once something else was asked for`() = test {
        prepared.prepare(backgroundScope, "invoice A", slow, note)
        prepared.prepare(backgroundScope, "invoice B", slow, note)
        waiting.removeFirst().resume(Result.success("for A"))
        assertNull(prepared.find("invoice A"))
        assertNull(prepared.find("invoice B"))
        assertEquals(emptyList<String?>(), answers)

        waiting.removeFirst().resume(Result.success("for B"))
        assertEquals(listOf<String?>("for B"), answers)
        assertEquals("for B", prepared.take("invoice B"))
    }

    @Test fun `a late answer is dropped after the page was left`() = test {
        prepared.prepare(backgroundScope, "invoice A", slow, note)
        prepared.clear()
        waiting.removeFirst().resume(Result.success("for A"))
        assertNull(prepared.find("invoice A"))
        assertEquals(emptyList<String?>(), answers)
    }

    @Test fun `it is found only for exactly what it was prepared for`() = test {
        prepared.prepare(backgroundScope, "invoice A", { Result.success("for A") }, note)
        assertNull(prepared.find("invoice B"))
        assertNull(prepared.take("invoice B"))

        val asked = OnchainPayment("address", 1000)
        for (other in listOf(asked.copy(amountSats = 2000), asked.copy(address = "another"))) {
            prepared.prepare(backgroundScope, asked, { Result.success("on-chain") }, note)
            assertNull(prepared.find(other))
            assertNull(prepared.take(other))
        }
        prepared.prepare(backgroundScope, asked, { Result.success("on-chain") }, note)
        assertEquals("on-chain", prepared.take(asked.copy()))
    }

    @Test fun `it can be taken once`() = test {
        prepared.prepare(backgroundScope, "invoice A", { Result.success("for A") }, note)
        assertEquals("for A", prepared.take("invoice A"))
        assertNull(prepared.take("invoice A"))
    }

    @Test fun `asking again drops what was held, also when it then fails`() = test {
        prepared.prepare(backgroundScope, "invoice A", { Result.success("for A") }, note)
        prepared.prepare(backgroundScope, "invoice A", slow, note)
        assertNull(prepared.find("invoice A"))
        waiting.removeFirst().resume(Result.failure(Exception("made up")))
        assertNull(prepared.find("invoice A"))
        assertEquals(listOf("for A", null), answers)
    }

    @Test fun `the earlier request is cancelled`() = test {
        var cancelled = 0
        val endless: suspend (Any) -> Result<String> = {
            try { CompletableDeferred<Result<String>>().await() } finally { cancelled++ }
        }
        prepared.prepare(backgroundScope, "invoice A", endless, note)
        prepared.prepare(backgroundScope, "invoice B", endless, note)
        assertEquals(1, cancelled)
        prepared.clear()
        assertEquals(2, cancelled)
        assertTrue(answers.isEmpty())
    }
}
