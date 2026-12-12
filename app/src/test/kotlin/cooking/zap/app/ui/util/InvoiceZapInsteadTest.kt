package cooking.zap.app.ui.util

import cooking.zap.app.repo.NwcRpcError
import cooking.zap.app.ui.component.ZAP_HARD_CAP_SATS
import cooking.zap.app.ui.component.ZAP_SOFT_CONFIRM_SATS
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The invoice card's "Zap N sats instead" decisions: which wallet refusals mean
 * the invoice can no longer be paid, when the pill is offered at all, and when
 * it arms before sending. Ports Sidecar's `isAlreadyPaidError` and
 * `largeSendGate` (00c10cd6).
 */
class InvoiceZapInsteadTest {

    // -- refusal classification ------------------------------------------------

    @Test
    fun `typed already-paid codes are already paid`() {
        assertEquals(InvoicePayRefusal.ALREADY_PAID, classifyInvoicePayRefusal(NwcRpcError("ALREADY_PAID", "")))
        assertEquals(InvoicePayRefusal.ALREADY_PAID, classifyInvoicePayRefusal(NwcRpcError("INVOICE_ALREADY_PAID", "")))
    }

    @Test
    fun `already-paid wording is already paid however the wallet spells it`() {
        val messages = listOf(
            "InvoiceAlreadyPaid",
            "this invoice has already been paid",
            "Invoice already paid or canceled.",
            "Invoice already paid or cancelled.",
            "Already paid.",
            "invoice paid",
            "already settled",
        )
        for (message in messages) {
            assertEquals(message, InvoicePayRefusal.ALREADY_PAID, classifyInvoicePayRefusal(Exception(message)))
        }
    }

    @Test
    fun `recipient-rejected wording is paid or canceled`() {
        val messages = listOf(
            "Received payment failed event: RecipientRejected.",
            "Received payment failed event: IncorrectPaymentDetails.",
            "incorrect_or_unknown_payment_details",
            "FAILURE_REASON_INCORRECT_PAYMENT_DETAILS",
            "Incorrect or unknown payment details",
        )
        for (message in messages) {
            assertEquals(message, InvoicePayRefusal.PAID_OR_CANCELED, classifyInvoicePayRefusal(Exception(message)))
        }
    }

    @Test
    fun `an invoice the wallet reports expired is expired`() {
        assertEquals(InvoicePayRefusal.EXPIRED, classifyInvoicePayRefusal(Exception("Invoice has expired at 1731312000")))
        assertEquals(InvoicePayRefusal.EXPIRED, classifyInvoicePayRefusal(Exception("invoice expired")))
        assertEquals(InvoicePayRefusal.EXPIRED, classifyInvoicePayRefusal(NwcRpcError("PAYMENT_FAILED", "The invoice is expired")))
    }

    @Test
    fun `a refused invoice inside an NWC error is read from code and message`() {
        assertEquals(
            InvoicePayRefusal.PAID_OR_CANCELED,
            classifyInvoicePayRefusal(NwcRpcError("PAYMENT_FAILED", "incorrect_or_unknown_payment_details"))
        )
    }

    @Test
    fun `anything indeterminate is not a refusal`() {
        val errors = listOf<Throwable?>(
            null,
            Exception("Insufficient balance."),
            Exception("INSUFFICIENT_BALANCE: Insufficient balance"),
            Exception("No route found."),
            Exception("FAILURE_REASON_NO_ROUTE"),
            Exception("Payment timed out."),
            Exception("FAILURE_REASON_TIMEOUT"),
            Exception("Payment failed after retries."),
            Exception("Not connected"),
            Exception("Wallet relay not ready"),
            CancellationException("StandaloneCoroutine was cancelled"),
        )
        for (error in errors) {
            assertNull("classified $error", classifyInvoicePayRefusal(error))
        }
    }

    // -- whether the pill is offered ------------------------------------------

    private val author = "aa".repeat(32)
    private val viewer = "bb".repeat(32)

    @Test
    fun `offered for another author's note with an amount`() {
        assertTrue(zapInsteadOffered(21L, author, viewer))
        assertTrue(zapInsteadOffered(21L, author, null))
    }

    @Test
    fun `not offered without an amount to match`() {
        assertFalse(zapInsteadOffered(null, author, viewer))
        assertFalse(zapInsteadOffered(0L, author, viewer))
        assertFalse(zapInsteadOffered(-5L, author, viewer))
    }

    @Test
    fun `never offered on the viewer's own note`() {
        assertFalse(zapInsteadOffered(21L, viewer, viewer))
    }

    @Test
    fun `not offered without a note to attach the zap to`() {
        assertFalse(zapInsteadOffered(21L, null, viewer))
    }

    @Test
    fun `not offered above the zap sheet's hard cap`() {
        assertTrue(zapInsteadOffered(ZAP_HARD_CAP_SATS, author, viewer))
        assertFalse(zapInsteadOffered(ZAP_HARD_CAP_SATS + 1, author, viewer))
    }

    // -- whether the first tap only arms --------------------------------------

    @Test
    fun `sends on one tap up to the zap confirm line and arms above it`() {
        assertFalse(zapInsteadNeedsConfirm(ZAP_SOFT_CONFIRM_SATS))
        assertTrue(zapInsteadNeedsConfirm(ZAP_SOFT_CONFIRM_SATS + 1))
    }
}
