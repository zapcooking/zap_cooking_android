package cooking.zap.app.repo

import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.SdkException
import cooking.zap.app.R
import cooking.zap.app.repo.PaymentProblem.NOT_ENOUGH
import cooking.zap.app.repo.PaymentProblem.NOT_SENT
import cooking.zap.app.repo.PaymentProblem.UNCONFIRMED
import cooking.zap.app.ui.util.paymentErrorText
import cooking.zap.app.viewmodel.ZapFailure
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** When a payment that ended with an error is certainly not paid, and when the app can't know. */
class PaymentProblemTest {

    @Test fun `every code of a connected wallet has its own sentence, for a zap and for any other payment`() {
        val notSent = R.string.payment_not_sent to R.string.zap_not_sent
        val notAllowed = R.string.payment_not_allowed to R.string.payment_not_allowed
        val unclear = R.string.payment_unconfirmed to R.string.zap_unconfirmed
        val sentences = mapOf(
            "INSUFFICIENT_BALANCE" to (R.string.payment_not_enough to R.string.zap_not_enough),
            "QUOTA_EXCEEDED" to (R.string.payment_over_limit to R.string.payment_over_limit),
            "RESTRICTED" to notAllowed, "UNAUTHORIZED" to notAllowed,
            "RATE_LIMITED" to notSent, "NOT_IMPLEMENTED" to notSent, "UNSUPPORTED_ENCRYPTION" to notSent, "PAYMENT_FAILED" to notSent,
            // Not a clear no, so it may have been paid.
            "INTERNAL" to unclear, "OTHER" to unclear, "DECODE_FAILED" to unclear, "PARSE_ERROR" to unclear,
            "UNKNOWN_METHOD" to unclear, "" to unclear, "SOMETHING_NEW" to unclear,
        )
        for ((code, sentence) in sentences) for (sent in listOf(code, code.lowercase())) {
            val error = NwcRpcError(sent, "no route found")
            assertEquals(sent, sentence, paymentErrorText(error) to ZapFailure.Kind.of(ZapPaymentException(paymentProblem(error), error)).text)
        }
        // What the wallet writes beside a clear no doesn't change it.
        for (code in listOf("INSUFFICIENT_BALANCE", "QUOTA_EXCEEDED", "RESTRICTED", "UNAUTHORIZED")) {
            assertEquals(code, sentences.getValue(code).first, paymentErrorText(NwcRpcError(code, "some of it is in pending payments")))
        }
    }

    @Test fun `a payment failed is a clear no only with a reason why nothing was paid`() {
        val clear = listOf(
            "no route", "No route found", "FAILURE_REASON_NO_ROUTE", "NoRoute", "route not found", "ROUTE_NOT_FOUND",
            "unable to find a path to destination", "no path found",
            "not enough capacity", "insufficient local balance", "FAILURE_REASON_INSUFFICIENT_BALANCE",
            "Insufficient outbound liquidity", "not enough funds",
            "invalid invoice", "INVALID_INVOICE", "malformed bolt11 invoice", "invalid payment request", "invoice is not valid",
        )
        for (text in clear) assertEquals(text, NOT_SENT, paymentProblem(NwcRpcError("PAYMENT_FAILED", text)))
    }

    @Test fun `a payment failed without a clear reason may have been paid`() {
        val texts = listOf(
            "", " ", "PAYMENT_FAILED", "Payment failed", "payment error", "Unknown error", "FAILURE_REASON_ERROR",
            "context deadline exceeded", "context canceled", "connection reset by peer", "unknown route state", "casino routes",
        )
        for (text in texts) {
            val error = NwcRpcError("PAYMENT_FAILED", text)
            assertEquals(text, UNCONFIRMED, paymentProblem(error))
            assertEquals(text, R.string.payment_unconfirmed, paymentErrorText(error))
            assertEquals(text, R.string.zap_unconfirmed, ZapFailure.Kind.of(ZapPaymentException(paymentProblem(error), error)).text)
        }
    }

    @Test fun `a clear reason beside one that isn't stays unclear`() {
        val unclear = listOf(
            "timeout", "Payment timed out", "time-out while waiting", "context deadline exceeded", "no response from the node",
            "still PENDING", "payment is in flight", "already in progress",
            // A zap's invoice is new, so it was this payment.
            "invoice already paid", "INVOICE_ALREADY_PAID", "already been paid", "already settled", "invoice paid or canceled",
        )
        for (text in unclear) for (sent in listOf(text, "no route: $text", "$text, not enough capacity", "invalid invoice ($text)")) {
            assertEquals(sent, UNCONFIRMED, paymentProblem(NwcRpcError("PAYMENT_FAILED", sent)))
        }
    }

    @Test fun `an error from before the wallet was asked means not paid`() {
        for (error in listOf(Exception("Not connected"), Exception("Wallet relay not ready"), SdkException.InvalidInput("bad"))) {
            assertEquals("$error", NOT_SENT, paymentProblem(error))
        }
    }

    @Test fun `the built-in wallet may have paid unless it had too little money`() {
        val tooLittle = SdkException.InsufficientFunds(null)
        assertSame(tooLittle, sparkSendError(tooLittle))
        assertEquals(NOT_ENOUGH, paymentProblem(tooLittle))
        // Callers know this one: the zap counts as on its way.
        val cancelled = CancellationException("left")
        assertSame(cancelled, sparkSendError(cancelled))
        assertEquals(UNCONFIRMED, paymentProblem(cancelled))
        for (error in listOf(
            SdkException.NetworkException("connection lost"), SdkException.SparkException("no answer"),
            SdkException.Generic("something else"), IllegalStateException("broken"),
        )) {
            assertEquals("$error", UNCONFIRMED, paymentProblem(sparkSendError(error)))
        }
    }

    @Test fun `a payment the built-in wallet gives back as failed isn't sent`() {
        val error = runCatching { sparkPaymentId("p1", PaymentStatus.FAILED) }.exceptionOrNull()!!
        assertEquals(NOT_SENT, paymentProblem(error))
        for (status in listOf(PaymentStatus.COMPLETED, PaymentStatus.PENDING)) assertEquals("p1", sparkPaymentId("p1", status))
    }

    @Test fun `the status line of the built-in wallet never has the wallet's own words`() {
        val words = "made-up wallet words"
        // Before the wallet was asked, or with too little money: a clear no.
        for (error in listOf(Exception(words), SdkException.InvalidInput(words), SdkException.InsufficientFunds(null))) {
            assertEquals("$error", "Payment failed", sparkStatusLine(error))
        }
        for (error in listOf(SdkException.SparkException(words), SdkException.NetworkException(words), IllegalStateException(words))) {
            assertEquals("$error", "Payment not confirmed", sparkStatusLine(sparkSendError(error)))
        }
    }

    @Test fun `an ordinary payment is told in our own words`() {
        assertEquals(R.string.payment_not_enough, paymentErrorText(SdkException.InsufficientFunds(null)))
        assertEquals(R.string.payment_not_sent, paymentErrorText(SdkException.InvalidInput("bad")))
        assertEquals(R.string.payment_unconfirmed, paymentErrorText(sparkSendError(SdkException.NetworkException("lost"))))
        assertEquals(R.string.lightning_invoice_already_paid, paymentErrorText(NwcRpcError("PAYMENT_FAILED", "invoice already paid")))
        assertEquals(R.string.lightning_invoice_expired_error, paymentErrorText(sparkSendError(SdkException.SparkException("invoice expired"))))
    }

    @Test fun `only what certainly wasn't paid is said to be`() {
        val main = sequenceOf("src/main", "app/src/main").map(::File).first { it.isDirectory }
        val strings = File(main, "res/values/strings.xml").readText()
        fun text(name: String) = Regex("""<string name="$name">(.*)</string>""").find(strings)!!.groupValues[1]
        assertEquals("title and text don't say it twice", text("payment_unconfirmed"), "${text("payment_unconfirmed_title")}. ${text("payment_unconfirmed_hint")}")
        for (what in listOf("zap", "payment")) {
            for (name in listOf("${what}_not_enough", "${what}_not_sent", "payment_over_limit", "payment_not_allowed", "zap_not_approved", "zap_not_started")) assertTrue(name, text(name).endsWith("Nothing was paid."))
            for (name in listOf("${what}_unconfirmed_title", "${what}_unconfirmed")) {
                assertFalse(name, Regex("fail|nothing was paid|not paid", RegexOption.IGNORE_CASE).containsMatchIn(text(name)))
            }
        }
        // The wallet needs a phone. Pinned here: nothing puts its own text on a status line.
        val spark = File(main, "kotlin/cooking/zap/app/repo/SparkRepository.kt").readText()
        assertEquals(3, Regex("""emitStatus\(sparkStatusLine\(e\)\)""").findAll(spark).count())
        // And every payment goes through the two checks.
        assertEquals(3, Regex("""instance\.sendPayment\(""").findAll(spark).count())
        assertEquals(3, Regex("""throw sparkSendError\(e\)""").findAll(spark).count())
        assertEquals(3, Regex("""sparkPaymentId\(it\.id, it\.status\)""").findAll(spark).count())
    }
}
