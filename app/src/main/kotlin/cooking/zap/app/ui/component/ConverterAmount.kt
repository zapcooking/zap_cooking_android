package cooking.zap.app.ui.component

import java.text.DecimalFormatSymbols

/** What the phone writes between whole numbers and decimals: a point, a comma, or another sign. */
private val decimalSeparator: Char
    get() = DecimalFormatSymbols.getInstance().decimalSeparator

/**
 * The amount typed in the unit converter, always with a decimal point, so it can be read and
 * saved the same way everywhere. The phone's own separator counts as the point. Any other sign is
 * dropped: in US English, 1,500 is 1500.
 */
internal fun amountFromInput(typed: String): String {
    val separator = decimalSeparator
    return typed
        .map { if (it == separator) '.' else it }
        .filter { it.isDigit() || it == '.' }
        .take(12)
        .joinToString("")
}

/** [amount] with the phone's own separator, as results are shown. */
internal fun amountForField(amount: String): String = amount.replace('.', decimalSeparator)
