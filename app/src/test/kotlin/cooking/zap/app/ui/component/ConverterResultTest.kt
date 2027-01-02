package cooking.zap.app.ui.component

import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** What the unit converter shows for a result. */
class ConverterResultTest {
    private val before = Locale.getDefault()

    @Before
    fun useEnglish() = Locale.setDefault(Locale.US)

    @After
    fun restoreLocale() = Locale.setDefault(before)

    private fun cupsInMl(cups: Double) = formatResult(cups * 236.588)
    private fun poundsInGrams(pounds: Double) = formatResult(pounds * 453.592)

    @Test
    fun `6 cups is 1420 mL`() = assertEquals("1420", cupsInMl(6.0))

    @Test
    fun `11 lb is 4990 g`() = assertEquals("4990", poundsInGrams(11.0))

    @Test
    fun `a result of 10,000 or more is a plain whole number`() {
        assertEquals("11340", poundsInGrams(25.0))
        assertEquals("13608", poundsInGrams(30.0))
    }

    @Test
    fun `a result just under 1,000 that rounds up keeps its zeros`() {
        assertEquals("1000", formatResult(999.96))
        assertEquals("999.9", formatResult(999.94))
    }

    @Test
    fun `smaller results keep up to four digits`() {
        assertEquals("176.7", formatResult((350 - 32) * 5.0 / 9.0))
        assertEquals("236.6", cupsInMl(1.0))
        assertEquals("0.02083", formatResult(4.92892 / 236.588))
        assertEquals("-17.78", formatResult(-32 * 5.0 / 9.0))
        assertEquals("0.5", formatResult(0.5))
        assertEquals("3", formatResult(3.0000001))
    }

    @Test
    fun `whole results stay as they are`() {
        listOf(0, 10, 100, 250, 1000, 20000, -40).forEach {
            assertEquals("$it", formatResult(it.toDouble()))
        }
    }

    @Test
    fun `a decimal comma works too`() {
        Locale.setDefault(Locale.GERMANY)
        assertEquals("1420", cupsInMl(6.0))
        assertEquals("176,7", formatResult((350 - 32) * 5.0 / 9.0))
        assertEquals("12,5", formatResult(12.500001))
        assertEquals("3", formatResult(3.0000001))
    }
}
