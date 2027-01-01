package cooking.zap.app.ui.util

import androidx.annotation.StringRes
import cooking.zap.app.R
import cooking.zap.app.repo.paymentProblem

/** What to say about an ordinary payment that ended with [error]. For a zap see `ZapFailure`. */
@StringRes
fun paymentErrorText(error: Throwable): Int = when (classifyInvoicePayRefusal(error)) {
    InvoicePayRefusal.ALREADY_PAID -> R.string.lightning_invoice_already_paid
    InvoicePayRefusal.PAID_OR_CANCELED -> R.string.lightning_invoice_paid_or_canceled
    InvoicePayRefusal.EXPIRED -> R.string.lightning_invoice_expired_error
    null -> paymentProblem(error).paymentText
}
