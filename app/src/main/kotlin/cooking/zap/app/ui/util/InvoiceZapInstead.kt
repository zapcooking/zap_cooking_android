package cooking.zap.app.ui.util

import cooking.zap.app.repo.NwcRpcError
import cooking.zap.app.ui.component.ZAP_HARD_CAP_SATS
import cooking.zap.app.ui.component.ZAP_SOFT_CONFIRM_SATS

/**
 * Why an invoice can no longer be paid — the only state in which its card
 * offers "Zap N sats instead".
 */
enum class InvoicePayRefusal {
    /** Settled before the viewer got to it. */
    ALREADY_PAID,

    /** The recipient rejected the payment: settled or canceled, and the wallet cannot say which. */
    PAID_OR_CANCELED,

    /** Past its expiry. */
    EXPIRED,
}

private val alreadyPaidMarker = Regex(
    """\b(?:already (?:been )?paid|paid or cancel{1,2}ed|invoice paid|already settled)\b""",
    RegexOption.IGNORE_CASE
)
private val rejectedMarker = Regex(
    """\b(?:recipient ?rejected|incorrect ?payment ?details|incorrect or unknown payment details)\b""",
    RegexOption.IGNORE_CASE
)
private val expiredMarker = Regex(
    """\b(?:invoice (?:has |is |was )?expired|expired invoice)\b""",
    RegexOption.IGNORE_CASE
)
private val camelBoundary = Regex("""([a-z0-9])([A-Z])""")

/**
 * Classifies why the wallet refused to pay an invoice. Null for anything that
 * is not definitively already paid or expired — insufficient balance, no
 * route, a timeout, no answer at all — because an indeterminate failure must
 * never be answered with a suggestion to spend again.
 *
 * Wallets spell one marker every way (`INVOICE_ALREADY_PAID`,
 * `InvoiceAlreadyPaid`, "invoice already paid"), so the patterns are matched
 * against the text with camel-case and `_` boundaries opened up to spaces.
 */
fun classifyInvoicePayRefusal(error: Throwable?): InvoicePayRefusal? {
    val code = (error as? NwcRpcError)?.code
    if (code != null) {
        val normalizedCode = openWordBoundaries(code)
        when {
            alreadyPaidMarker.containsMatchIn(normalizedCode) -> return InvoicePayRefusal.ALREADY_PAID
            code.equals("EXPIRED", ignoreCase = true) || expiredMarker.containsMatchIn(normalizedCode) ->
                return InvoicePayRefusal.EXPIRED
        }
    }
    val text = openWordBoundaries(error?.message ?: return null)
    return when {
        alreadyPaidMarker.containsMatchIn(text) -> InvoicePayRefusal.ALREADY_PAID
        rejectedMarker.containsMatchIn(text) -> InvoicePayRefusal.PAID_OR_CANCELED
        expiredMarker.containsMatchIn(text) -> InvoicePayRefusal.EXPIRED
        else -> null
    }
}

/** `INVOICE_ALREADY_PAID` and `InvoiceAlreadyPaid` → "invoice already paid". */
private fun openWordBoundaries(text: String): String =
    text.replace(camelBoundary, "$1 $2").replace('_', ' ')

/**
 * Whether an invoice card may offer "Zap N sats instead" for the note it sits
 * in. Never for an amountless invoice (nothing to match), the viewer's own
 * note, or content with no note context (missing event id or author pubkey) —
 * and not above [ZAP_HARD_CAP_SATS], the most the zap sheet will send.
 * Fails closed when [viewerPubkey] is unknown so self-zapping is never offered.
 */
fun zapInsteadOffered(
    amountSats: Long?,
    noteEventId: String?,
    noteAuthorPubkey: String?,
    viewerPubkey: String?
): Boolean =
    amountSats != null && amountSats in 1..ZAP_HARD_CAP_SATS &&
        !noteEventId.isNullOrBlank() &&
        !noteAuthorPubkey.isNullOrBlank() &&
        !viewerPubkey.isNullOrBlank() &&
        noteAuthorPubkey != viewerPubkey

/** Large enough that the pill first arms ("Send zap") — the zap sheet's own confirm line. */
fun zapInsteadNeedsConfirm(amountSats: Long): Boolean = amountSats > ZAP_SOFT_CONFIRM_SATS
