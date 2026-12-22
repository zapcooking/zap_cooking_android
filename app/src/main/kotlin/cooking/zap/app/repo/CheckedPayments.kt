package cooking.zap.app.repo

import cooking.zap.app.nostr.Bolt11
import cooking.zap.app.nostr.InvoiceAmountCheck
import cooking.zap.app.nostr.InvoiceMismatchException
import cooking.zap.app.nostr.Nip57
import cooking.zap.app.nostr.NofferData
import okhttp3.OkHttpClient
import java.math.BigDecimal

/**
 * Payments for an amount the member chose or was shown, where someone else's server makes the
 * invoice. The invoice's amount is checked before the wallet sees it, and nothing is retried here.
 */

/** Asks an LNURL-pay server for an invoice for [amountSats] and pays it. */
internal suspend fun payLnurl(
    callback: String,
    amountSats: Long,
    httpClient: OkHttpClient,
    payInvoice: suspend (String) -> Result<String>
): Result<String> {
    val msats = InvoiceAmountCheck.askedMsats(amountSats) ?: return Result.failure(InvoiceMismatchException())
    val invoice = Nip57.fetchSimpleInvoice(callback, msats, httpClient).getOrElse { return Result.failure(it) }
    return payInvoice(invoice)
}

/** An invoice from an offer's service, and its own amount. */
internal data class OfferInvoice(val bolt11: String, val msats: Long)

internal sealed class OfferStep {
    data class Paid(val result: Result<String>) : OfferStep()

    /** The amount isn't the one the member was shown, so they have to agree to it first. */
    data class Ask(val invoice: OfferInvoice) : OfferStep()
}

/**
 * The invoice an offer's service sent back, once its amount is known to be right:
 * exactly [typedSats] when the member typed an amount, and any readable amount when the
 * service sets the price. Throws [InvoiceMismatchException] otherwise.
 */
internal fun checkedOfferInvoice(bolt11: String, typedSats: Long?): OfferInvoice {
    val msats = InvoiceAmountCheck.msats(bolt11) ?: throw InvoiceMismatchException()
    if (typedSats != null && msats != InvoiceAmountCheck.askedMsats(typedSats)) throw InvoiceMismatchException()
    return OfferInvoice(bolt11, msats)
}

/** The price the offer shows, in millisats. Null when it shows none, or one in another currency. */
internal fun shownPriceMsats(offer: NofferData): Long? {
    val inSats = offer.currency.isNullOrBlank() || offer.currency.lowercase() in setOf("sat", "sats")
    return if (inSats) offer.price?.let(InvoiceAmountCheck::askedMsats) else null
}

/**
 * Pays an offer. [typedSats] is the amount the member typed, or null when the service sets the
 * price: then it is paid at once only for the price that was shown, and otherwise asked about.
 */
internal suspend fun payOffer(
    offer: NofferData,
    typedSats: Long?,
    requestInvoice: suspend () -> String,
    payInvoice: suspend (String) -> Result<String>
): OfferStep {
    if (typedSats != null && InvoiceAmountCheck.askedMsats(typedSats) == null) throw InvoiceMismatchException()
    val invoice = checkedOfferInvoice(requestInvoice(), typedSats)
    if (typedSats == null && invoice.msats != shownPriceMsats(offer)) return OfferStep.Ask(invoice)
    return OfferStep.Paid(payOfferInvoice(offer, invoice, payInvoice))
}

/** Pays an invoice [payOffer] checked, or one the member agreed to. */
internal suspend fun payOfferInvoice(
    offer: NofferData,
    invoice: OfferInvoice,
    payInvoice: suspend (String) -> Result<String>
): Result<String> {
    // Map the payment hash to the offer's service pubkey so the wallet
    // transaction history resolves the payee, same as zaps.
    Bolt11.decode(invoice.bolt11)?.paymentHash?.let { ZapSender.persistRecipient(it, offer.pubkey) }
    return payInvoice(invoice.bolt11)
}

/** "21", or "21.5" for an amount that isn't in whole sats. */
internal fun formatMsatsAsSats(msats: Long): String =
    java.text.DecimalFormat("#,##0.###").format(BigDecimal.valueOf(msats, 3))
