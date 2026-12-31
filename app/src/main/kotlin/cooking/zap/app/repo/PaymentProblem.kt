package cooking.zap.app.repo

import androidx.annotation.StringRes
import breez_sdk_spark.SdkException
import cooking.zap.app.R
import kotlinx.coroutines.CancellationException

/**
 * How a payment that ended with an error is told: for a zap and for any other payment. A wallet's
 * own text isn't shown, since it's made for developers.
 */
enum class PaymentProblem(@StringRes val paymentText: Int) {
    NOT_ENOUGH(R.string.payment_not_enough),
    /** A connected wallet has a limit for what this app may spend. */
    OVER_LIMIT(R.string.payment_over_limit),
    /** A connected wallet doesn't let this app pay. */
    NOT_ALLOWED(R.string.payment_not_allowed),
    /** It certainly wasn't paid. */
    NOT_SENT(R.string.payment_not_sent),
    /** The wallet was asked, and its answer doesn't say whether it paid. Nobody may be told that it failed. */
    UNCONFIRMED(R.string.payment_unconfirmed),
}

/** The built-in wallet was sending the payment when this happened, so it may have gone through. */
class PaymentUnconfirmedException(cause: Throwable) : Exception(cause.message, cause)

/** A zap that the wallet was asked for and that didn't end well. Keeps the wallet's text for logs. */
class ZapPaymentException(val problem: PaymentProblem, cause: Throwable) : Exception(cause.message, cause)

/**
 * The connection closed while a zap waited for the wallet's answer. It counts as sent everywhere;
 * only an invoice card needs to know that nobody said yes.
 */
class ZapUnansweredException : Exception("The wallet's answer didn't arrive")

/**
 * "Payment failed" can also mean that the wallet only stopped waiting (NIP-47 names a timeout as a
 * cause), so it counts as a no only when the wallet's text gives a reason why nothing can have been paid.
 */
private val CLEAR_NO = Regex(
    """(?<![a-z])no[ _-]?(route|path)s?(?![a-z])|route[ _-]?not[ _-]?found|unable to find a (route|path)""" +
        """|(not[ _-]?enough|insufficient)[ _-]?((local|outbound|outgoing|channel|spendable)[ _-]?)*(capacity|liquidity|balance|funds)""" +
        """|(invalid|malformed)[ _-]?((bolt[ _-]?11|lightning)[ _-]?)*(invoice|bolt[ _-]?11|payment[ _-]?request)""" +
        """|invoice (is )?(invalid|not valid)""",
    RegexOption.IGNORE_CASE,
)

/**
 * Beside any of these a [CLEAR_NO] isn't clear: another try may still be under way, or the invoice
 * is already paid. A zap's invoice is new, so then it was this payment.
 */
private val MAY_BE_PAID = Regex(
    """time[ds]?[ _-]?out|deadline|no (answer|response)|pending|in[ _-]?flight|in[ _]progress|already[ _]?(been[ _]?)?(paid|settled)|invoice[ _]?paid|paid or cancel""",
    RegexOption.IGNORE_CASE,
)

private fun isClearNo(text: String) = CLEAR_NO.containsMatchIn(text) && !MAY_BE_PAID.containsMatchIn(text)

/**
 * What a payment's [error] means. A connected wallet says it with a code (NIP-47). Its answer is
 * [PaymentProblem.UNCONFIRMED] when it isn't a clear no: an unknown code, an internal error, a
 * failure without a clear reason, or an answer that couldn't be read. Any other error comes from
 * before the wallet was asked.
 */
fun paymentProblem(error: Throwable): PaymentProblem = when (error) {
    is ZapPaymentException -> error.problem
    is PaymentUnconfirmedException, is ZapUnansweredException -> PaymentProblem.UNCONFIRMED
    // Nobody waits for the answer any more, but the wallet was already asked.
    is CancellationException -> PaymentProblem.UNCONFIRMED
    is SdkException.InsufficientFunds -> PaymentProblem.NOT_ENOUGH
    is NwcRpcError -> when (error.code.uppercase()) {
        "INSUFFICIENT_BALANCE" -> PaymentProblem.NOT_ENOUGH
        "QUOTA_EXCEEDED" -> PaymentProblem.OVER_LIMIT
        "RESTRICTED", "UNAUTHORIZED" -> PaymentProblem.NOT_ALLOWED
        "RATE_LIMITED", "NOT_IMPLEMENTED", "UNSUPPORTED_ENCRYPTION" -> PaymentProblem.NOT_SENT
        "PAYMENT_FAILED" -> if (isClearNo(error.messageText)) PaymentProblem.NOT_SENT else PaymentProblem.UNCONFIRMED
        else -> PaymentProblem.UNCONFIRMED
    }
    else -> PaymentProblem.NOT_SENT
}
