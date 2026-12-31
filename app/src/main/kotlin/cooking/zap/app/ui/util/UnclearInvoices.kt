package cooking.zap.app.ui.util

import androidx.compose.runtime.mutableStateMapOf
import cooking.zap.app.repo.PaymentProblem
import cooking.zap.app.repo.paymentProblem

/**
 * Invoices that may have been paid, or zapped instead, without a clear answer. Kept outside the
 * invoice cards, for each account, until the app closes: a card is made anew when its screen is
 * opened again.
 */
object UnclearInvoices {
    /** How many attempts have no clear answer. An attempt that is still running counts too. */
    private val attempts = mutableStateMapOf<Pair<String, String>, Int>()

    fun has(account: String?, invoice: String): Boolean = key(account, invoice) in attempts

    /**
     * Runs one attempt to pay [invoice], or to zap instead. It is remembered before [ask] starts,
     * since the card that waits for the answer can be gone before the answer is there. Only a clear
     * answer takes this attempt back, and never an earlier one.
     */
    suspend fun <T> during(
        account: String?,
        invoice: String,
        isUnclear: (Throwable) -> Boolean,
        ask: suspend () -> Result<T>
    ): Result<T> {
        val key = key(account, invoice)
        attempts[key] = (attempts[key] ?: 0) + 1
        val result = ask()
        if (result.exceptionOrNull()?.let(isUnclear) != true) {
            val left = (attempts[key] ?: 0) - 1
            if (left > 0) attempts[key] = left else attempts.remove(key)
        }
        return result
    }

    // The same invoice can be written in capitals.
    private fun key(account: String?, invoice: String) = account.orEmpty() to invoice.lowercase()
}

/** The wallet was asked to pay an invoice, and its answer doesn't say whether it did. */
fun isUnclearPayment(error: Throwable): Boolean =
    classifyInvoicePayRefusal(error) == null && paymentProblem(error) == PaymentProblem.UNCONFIRMED

/** The same for a zap. Its invoice is new, so "already paid" is unclear too. */
fun isUnclearZap(error: Throwable): Boolean = paymentProblem(error) == PaymentProblem.UNCONFIRMED

/** Whether the zap takes the invoice's place: it can't be paid any more, and nothing may have been paid already. */
fun zapInsteadReady(isExpired: Boolean, refusal: InvoicePayRefusal?, zapRefused: Boolean, unclear: Boolean): Boolean =
    (isExpired || refusal != null) && !zapRefused && !unclear

/** The lines under an invoice: its last error, and [unconfirmed] whenever an earlier attempt has no clear answer. */
fun invoiceCardLines(error: String?, unconfirmed: String, unclear: Boolean): List<String> =
    listOfNotNull(error, unconfirmed.takeIf { unclear }).distinct()
