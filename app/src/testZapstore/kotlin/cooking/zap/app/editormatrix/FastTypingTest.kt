package cooking.zap.app.editormatrix

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The matrix settles after every character, so it can't see letters lost between two of them. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = Application::class,
    qualifiers = "w411dp-h891dp-xhdpi",
    shadows = [ShortcutKeyCharacterMap::class, BlankMagnifier::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FastTypingTest {
    private val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(NoNetwork()).around(HostActivity()).around(rule)

    @Test
    fun `typing fast loses no letters`() {
        val sentence = "the quick brown fox jumps over the lazy dog"
        val driver = ComposerDriver(rule)
        driver.open()
        driver.typeFast(sentence)
        assertEquals(sentence, driver.text())
    }

    /** The app's own change to the text must still reach the field. */
    @Test
    fun `a bare npub still gets its nostr prefix`() {
        val npub = "npub1sn0wdenkukak0d9dfczzeacvhkrgz92ak56egt7vdgzn8pv2wfqqhrjdv9"
        val driver = ComposerDriver(rule)
        driver.open()
        driver.typeFast(npub)
        assertEquals("nostr:$npub", driver.text())
    }
}
