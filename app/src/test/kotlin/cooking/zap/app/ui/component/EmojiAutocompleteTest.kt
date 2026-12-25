package cooking.zap.app.ui.component

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EmojiAutocompleteTest {

    private fun detect(text: String, cursor: Int = text.length) =
        detectEmojiAutocomplete(TextFieldValue(text, TextRange(cursor)))

    @Test
    fun `opens while typing a shortcode`() {
        assertEquals(EmojiAutocompleteState(0, ""), detect(":"))
        assertEquals(EmojiAutocompleteState(3, "but"), detect("hi :but"))
    }

    @Test
    fun `stays closed after a finished emoji`() {
        assertNull(detect("hi :butter:"))
        assertNull(detect("hi :butter: "))
        assertNull(detect("hi :butter:and"))
        assertNull(detect(":a::b:"))
        assertNull(detect("hi :butter: there", cursor = 11))
    }

    @Test
    fun `opens for a second emoji right after the first`() {
        assertEquals(EmojiAutocompleteState(8, ""), detect(":butter::"))
        assertEquals(EmojiAutocompleteState(8, "lol"), detect(":butter::lol"))
        assertEquals(EmojiAutocompleteState(0, ""), detect("::butter:", cursor = 1))
    }
}
