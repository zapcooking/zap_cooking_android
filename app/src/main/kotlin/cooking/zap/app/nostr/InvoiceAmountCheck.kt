package cooking.zap.app.nostr

/** The invoice that came back isn't for the amount that was asked for. Nothing was paid. */
class InvoiceMismatchException : Exception(InvoiceAmountCheck.MISMATCH_MESSAGE)

/**
 * The check before every payment the member asked for by amount: the invoice that came back
 * must be for exactly that amount, in millisats.
 */
object InvoiceAmountCheck {
    const val MISMATCH_MESSAGE = "The invoice amount didn't match. Nothing was paid."

    /** The invoice's own amount in millisats. Null when it names none or isn't a sound invoice. */
    fun msats(invoice: String): Long? {
        // Invoices are plain ASCII, all in one case.
        if (invoice.any { it.code > 127 }) return null
        val text = if (invoice.startsWith("lightning:", ignoreCase = true)) invoice.drop("lightning:".length) else invoice
        if (text != text.lowercase() && text != text.uppercase()) return null
        // The checksum covers the amount, which the decoder below doesn't check.
        if (runCatching { Nip19.bech32Decode(text) }.isFailure) return null
        return Bolt11.decode(text)?.amountMsats?.takeIf { it > 0 }
    }

    fun passes(invoice: String, askedMsats: Long): Boolean = askedMsats > 0 && msats(invoice) == askedMsats

    /** An amount in sats that can be asked for, in millisats. Null when it is nothing or more than there is. */
    fun askedMsats(sats: Long): Long? = if (sats in 1..Bolt11.MAX_SATS) sats * 1000 else null
}
