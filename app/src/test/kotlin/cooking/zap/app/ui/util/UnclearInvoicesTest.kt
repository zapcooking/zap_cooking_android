package cooking.zap.app.ui.util

import androidx.compose.runtime.snapshots.Snapshot
import cooking.zap.app.repo.NwcRpcError
import cooking.zap.app.repo.PaymentProblem
import cooking.zap.app.repo.PaymentUnconfirmedException
import cooking.zap.app.repo.ZapPaymentException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What an invoice card says and offers when its screen is left and opened again. */
class UnclearInvoicesTest {
    private val ann = "aa".repeat(32)
    private val ben = "bb".repeat(32)
    private val sentence = "unconfirmed"

    // The memory lasts as long as the app, so every try has its own invoice.
    private var made = 0
    private fun newInvoice() = "lnbc210n1${System.nanoTime()}x${made++}"

    /** A card that was just opened. It knows nothing but what is remembered outside it. */
    private class Reopened(account: String?, invoice: String) {
        private val unclear = UnclearInvoices.has(account, invoice)
        fun offersZap(isExpired: Boolean, refusal: InvoicePayRefusal?) = zapInsteadReady(isExpired, refusal, zapRefused = false, unclear = unclear)
        fun lines(error: String?) = invoiceCardLines(error, "unconfirmed", unclear)
    }

    private suspend fun pay(account: String?, invoice: String, answer: Result<String>) =
        UnclearInvoices.during(account, invoice, ::isUnclearPayment) { answer }

    private suspend fun zap(account: String?, invoice: String, answer: Result<Unit>) =
        UnclearInvoices.during(account, invoice, ::isUnclearZap) { answer }

    private fun assertStaysUnclear(why: String, account: String?, invoice: String) {
        val card = Reopened(account, invoice)
        assertFalse("$why, already paid", card.offersZap(isExpired = false, refusal = InvoicePayRefusal.ALREADY_PAID))
        assertFalse("$why, paid or canceled", card.offersZap(isExpired = false, refusal = InvoicePayRefusal.PAID_OR_CANCELED))
        assertFalse("$why, expired", card.offersZap(isExpired = true, refusal = null))
        assertEquals("$why, just opened", listOf(sentence), card.lines(null))
        assertEquals("$why, already paid", listOf("already paid", sentence), card.lines("already paid"))
        assertEquals("$why, said once", listOf(sentence), card.lines(sentence))
    }

    private fun assertOffers(why: String, account: String?, invoice: String) {
        val card = Reopened(account, invoice)
        assertTrue("$why, already paid", card.offersZap(isExpired = false, refusal = InvoicePayRefusal.ALREADY_PAID))
        assertTrue("$why, expired", card.offersZap(isExpired = true, refusal = null))
        assertEquals(why, listOf("already paid"), card.lines("already paid"))
        assertEquals(why, emptyList<String>(), card.lines(null))
    }

    @Test fun `after an unclear payment a reopened card offers no zap`() = runBlocking {
        for (error in listOf(
            NwcRpcError("INTERNAL", ""),
            NwcRpcError("PAYMENT_FAILED", "timed out"),
            NwcRpcError("PAYMENT_FAILED", ""),
            PaymentUnconfirmedException(Exception("lost")),
            CancellationException("connection closed"),
        )) {
            val invoice = newInvoice()
            pay(ann, invoice, Result.failure(error))
            assertStaysUnclear("$error", ann, invoice)
        }
    }

    @Test fun `after an unclear zap a reopened card offers no zap`() = runBlocking {
        // A zap's own invoice is new, so "already paid" doesn't say who paid it.
        for (text in listOf("", "already paid")) {
            val invoice = newInvoice()
            zap(ann, invoice, Result.failure(ZapPaymentException(PaymentProblem.UNCONFIRMED, Exception(text))))
            assertStaysUnclear("zap '$text'", ann, invoice)
        }
    }

    @Test fun `a payment or zap still running when the card goes away is unclear`() = runBlocking {
        for (isUnclear in listOf(::isUnclearPayment, ::isUnclearZap)) {
            val invoice = newInvoice()
            val asked = CompletableDeferred<Unit>()
            val card = launch {
                UnclearInvoices.during<Unit>(ann, invoice, isUnclear) { asked.complete(Unit); awaitCancellation() }
            }
            asked.await()
            assertStaysUnclear("still running", ann, invoice)
            card.cancelAndJoin()
            assertStaysUnclear("left", ann, invoice)
        }
    }

    @Test fun `another invoice still offers the zap`() = runBlocking {
        pay(ann, newInvoice(), Result.failure(NwcRpcError("INTERNAL", "")))
        zap(ann, newInvoice(), Result.failure(ZapPaymentException(PaymentProblem.UNCONFIRMED, Exception())))
        assertOffers("another invoice", ann, newInvoice())
    }

    @Test fun `each account has its own`() = runBlocking {
        val invoice = newInvoice()
        pay(ann, invoice, Result.failure(NwcRpcError("INTERNAL", "")))
        assertStaysUnclear("the account that paid", ann, invoice)
        assertOffers("the other account", ben, invoice)
        assertOffers("no account", null, invoice)
    }

    @Test fun `an answer after switching accounts is kept for the account that paid`() = runBlocking {
        val invoice = newInvoice()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Result<String>>()
        val card = launch { UnclearInvoices.during(ann, invoice, ::isUnclearPayment) { asked.complete(Unit); answer.await() } }
        asked.await()
        assertOffers("the account switched to, while it runs", ben, invoice)
        answer.complete(Result.failure(NwcRpcError("INTERNAL", "")))
        card.join()
        assertStaysUnclear("the account that paid", ann, invoice)
        assertOffers("the account switched to", ben, invoice)
    }

    @Test fun `a card that is already on screen hears of it`() {
        var read = 0
        Snapshot.observe(readObserver = { read++ }) { UnclearInvoices.has(ann, newInvoice()) }
        assertTrue("Compose draws a card again only for state it saw being read", read > 0)
    }

    @Test fun `the same invoice in capitals is the same invoice`() = runBlocking {
        val invoice = newInvoice()
        pay(ann, invoice, Result.failure(NwcRpcError("INTERNAL", "")))
        assertStaysUnclear("capitals", ann, invoice.uppercase())
    }

    @Test fun `a clear answer isn't remembered`() = runBlocking {
        for (answer in listOf(
            Result.success("paid"),
            Result.failure(NwcRpcError("INSUFFICIENT_BALANCE", "")),
            Result.failure(NwcRpcError("ALREADY_PAID", "")),
            Result.failure(NwcRpcError("OTHER", "invoice expired")),
        )) {
            val invoice = newInvoice()
            pay(ann, invoice, answer)
            assertOffers("$answer", ann, invoice)
        }
        val invoice = newInvoice()
        zap(ann, invoice, Result.failure(ZapPaymentException(PaymentProblem.NOT_SENT, Exception())))
        assertOffers("a zap that wasn't sent", ann, invoice)
    }

    @Test fun `a later clear answer doesn't take back an unclear one`() = runBlocking {
        for (answer in listOf(Result.failure(NwcRpcError("ALREADY_PAID", "")), Result.failure(NwcRpcError("INSUFFICIENT_BALANCE", "")), Result.success("paid"))) {
            val invoice = newInvoice()
            pay(ann, invoice, Result.failure(NwcRpcError("INTERNAL", "")))
            pay(ann, invoice, answer)
            assertStaysUnclear("$answer", ann, invoice)
        }
    }

    @Test fun `the zap waits for a refusal, and isn't offered after its own`() {
        assertFalse("can still be paid", zapInsteadReady(isExpired = false, refusal = null, zapRefused = false, unclear = false))
        assertFalse("the zap was refused", zapInsteadReady(isExpired = true, refusal = null, zapRefused = true, unclear = false))
    }
}
