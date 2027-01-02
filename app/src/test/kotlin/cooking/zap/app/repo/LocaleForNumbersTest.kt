package cooking.zap.app.repo

import cooking.zap.app.ui.component.amountFromInput
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** The app's language keeps the phone's region, so numbers are read and written the local way. */
class LocaleForNumbersTest {
    private val before = Locale.getDefault()

    @After
    fun restoreLocale() = Locale.setDefault(before)

    private fun tag(language: String, current: String?, phone: String?) =
        LocaleRepository.localeForNumbers(
            language,
            current?.let(Locale::forLanguageTag),
            phone?.let(Locale::forLanguageTag)
        ).toLanguageTag()

    /** What the converter reads on a phone set to [phone], after the app has started. */
    private fun typedOn(phone: String, typed: String): String {
        val locale = Locale.forLanguageTag(phone)
        Locale.setDefault(LocaleRepository.localeForNumbers(locale.language, locale, locale))
        return amountFromInput(typed)
    }

    @Test
    fun `a region that writes a decimal comma reads 1,5 as one and a half`() {
        assertEquals("1.5", typedOn("en-NL", "1,5"))
        assertEquals("1.5", typedOn("de-DE", "1,5"))
        assertEquals("1.5", typedOn("es-ES", "1,5"))
    }

    @Test
    fun `a region that writes a decimal point reads 1,500 as 1500`() {
        assertEquals("1500", typedOn("es-MX", "1,500"))
        assertEquals("1500", typedOn("es-US", "1,500"))
        assertEquals("1500", typedOn("en-US", "1,500"))
    }

    @Test
    fun `a language picked in the app gets the phone's region`() {
        assertEquals("es-MX", tag("es", current = "en-MX", phone = "en-MX"))
        // Android remembers the picked language without a region.
        assertEquals("es-MX", tag("es", current = "es", phone = "en-MX"))
    }

    @Test
    fun `the phone's second language keeps its own region`() {
        assertEquals("en-US", tag("en", current = "en-US", phone = "pl-PL"))
    }

    @Test
    fun `without a region the language stands alone`() {
        assertEquals("en", tag("en", current = "en", phone = "en"))
        assertEquals("en", tag("en", current = null, phone = null))
    }

    @Test
    fun `script and number signs of the phone are left out`() {
        assertEquals("zh-TW", tag("zh", current = "zh-Hant-TW", phone = "zh-Hant-TW"))
        assertEquals("en-US", tag("en", current = "en-US-u-nu-arab", phone = "en-US-u-nu-arab"))
    }
}
