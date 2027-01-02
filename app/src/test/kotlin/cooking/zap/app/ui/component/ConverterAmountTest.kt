package cooking.zap.app.ui.component

import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the unit converter makes of a typed amount. */
class ConverterAmountTest {
    private val before = Locale.getDefault()

    @After
    fun restoreLocale() = Locale.setDefault(before)

    private fun cupsInMl(typed: String) =
        formatResult(amountFromInput(typed).toDouble() * 236.588)

    @Test
    fun `in German a comma and a point both start the decimals`() {
        Locale.setDefault(Locale.GERMANY)
        assertEquals("354,9", cupsInMl("1,5"))
        assertEquals("354,9", cupsInMl("1.5"))
    }

    @Test
    fun `in US English a comma is dropped`() {
        Locale.setDefault(Locale.US)
        assertEquals("1500", amountFromInput("1,500"))
        assertEquals("354.9", cupsInMl("1.5"))
    }

    @Test
    fun `the field shows the amount that is used`() {
        Locale.setDefault(Locale.GERMANY)
        assertEquals("1,5", amountForField(amountFromInput("1,5")))
        assertEquals("1,5", amountForField(amountFromInput("1.5")))
        Locale.setDefault(Locale.US)
        assertEquals("1500", amountForField(amountFromInput("1,500")))
        assertEquals("1.5", amountForField(amountFromInput("1.5")))
    }

    @Test
    fun `typing on after a comma keeps the amount`() {
        Locale.setDefault(Locale.GERMANY)
        var field = ""
        "12,75".forEach { field = amountForField(amountFromInput(field + it)) }
        assertEquals("12,75", field)
        assertEquals("12.75", amountFromInput(field))
    }

    @Test
    fun `two separators give no result instead of a wrong one`() {
        Locale.setDefault(Locale.GERMANY)
        assertNull(amountFromInput("1.500,5").toDoubleOrNull())
    }

    @Test
    fun `other characters are dropped and 12 are kept`() {
        Locale.setDefault(Locale.US)
        assertEquals("1.23", amountFromInput("abc1.2 def3"))
        assertEquals("123456789012", amountFromInput("1234567890123"))
        assertEquals("", amountFromInput(""))
    }
}
