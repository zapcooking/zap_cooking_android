package cooking.zap.app.ui.theme

import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.ResourceFont
import org.junit.Assert.assertEquals
import org.junit.Test

class TypeTest {
    /**
     * Android skips settings that equal the last ones it applied, whichever font they were
     * for. That left part names in the recipe form in normal weight after a restart.
     */
    @OptIn(ExperimentalTextApi::class)
    @Test
    fun noTwoFontsHaveTheSameSettings() {
        val all = listOf(WispDisplayFont, WispBodyFont).flatMap { family: FontFamily ->
            (family as FontListFontFamily).fonts.map { (it as ResourceFont).variationSettings }
        }
        assertEquals(9, all.size)
        assertEquals(all.size, all.toSet().size)
        // The weight itself is still asked for.
        assertEquals(
            listOf(400f, 500f, 600f, 700f, 300f, 400f, 500f, 600f, 700f),
            all.map { settings -> settings.settings.single { it.axisName == "wght" }.toVariationValue(null) },
        )
    }
}
