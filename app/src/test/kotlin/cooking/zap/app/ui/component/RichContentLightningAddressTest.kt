package cooking.zap.app.ui.component

import org.junit.Assert.assertEquals
import org.junit.Test

/** Emails and NIP-05 handles are spelled like Lightning addresses. Only one known to be payable becomes a card. */
class RichContentLightningAddressTest {

    private fun asked(content: String): List<String> =
        buildList { parseContent(content, isPayableAddress = { add(it); false }) }

    @Test
    fun `an unconfirmed handle stays text`() {
        for (content in listOf("Your handle is:\n\nvokyk@wordswithzaps.top", "Email hello@example.com and we'll reply")) {
            assertEquals(listOf(ContentSegment.TextSegment(content)), parseContent(content))
        }
    }

    @Test
    fun `only the confirmed address is lifted out`() {
        assertEquals(
            listOf(
                ContentSegment.TextSegment("mail a@example.com or tip "),
                ContentSegment.LightningAddressSegment("b@getalby.com"),
                ContentSegment.TextSegment(" now")
            ),
            parseContent("mail a@example.com or tip b@getalby.com now", isPayableAddress = { it == "b@getalby.com" })
        )
    }

    @Test
    fun `an address that ends a sentence is found, and its period goes`() {
        val tips = ContentSegment.TextSegment("Tips to ")
        val address = ContentSegment.LightningAddressSegment("hello@getalby.com")
        assertEquals(listOf(tips, address), parseContent("Tips to hello@getalby.com.", isPayableAddress = { true }))
        assertEquals(
            listOf(tips, address, ContentSegment.TextSegment(" Thanks")),
            parseContent("Tips to hello@getalby.com. Thanks", isPayableAddress = { true })
        )
        assertEquals(
            listOf(tips, address, ContentSegment.TextSegment("...")),
            parseContent("Tips to hello@getalby.com...", isPayableAddress = { true })
        )
        // Not payable: the text is untouched.
        assertEquals(
            listOf(ContentSegment.TextSegment("Email hello@example.com.")),
            parseContent("Email hello@example.com.")
        )
    }

    @Test
    fun `private hosts and URLs are never asked about`() {
        assertEquals(
            listOf("chef@sats.zap.cooking"),
            asked("me@printer.local you@router.lan chef@sats.zap.cooking https://example.com/x@example.org")
        )
    }
}
