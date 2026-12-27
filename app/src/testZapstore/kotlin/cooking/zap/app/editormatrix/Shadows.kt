package cooking.zap.app.editormatrix

import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.widget.Magnifier
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowKeyCharacterMap
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Robolectric's key map gives Ctrl+V the character "v", so shortcuts would type.
 * Android's own key maps give no character while Ctrl, Alt or Meta is held.
 */
@Implements(KeyCharacterMap::class)
class ShortcutKeyCharacterMap : ShadowKeyCharacterMap() {
    @RealObject
    private lateinit var real: KeyCharacterMap

    @Implementation
    fun get(keyCode: Int, metaState: Int): Int =
        if (metaState and SHORTCUT != 0) 0
        else Shadow.directlyOn(
            real, KeyCharacterMap::class.java, "get",
            ClassParameter.from(Int::class.javaPrimitiveType, keyCode),
            ClassParameter.from(Int::class.javaPrimitiveType, metaState),
        )

    private companion object {
        const val SHORTCUT = KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON or KeyEvent.META_META_ON
    }
}

/** The loupe shown over a drag. It only draws, and crashes without a real screen surface. */
@Implements(Magnifier::class)
class BlankMagnifier {
    @Implementation
    fun show(x: Float, y: Float, magnifierX: Float, magnifierY: Float) = Unit

    @Implementation
    fun show(x: Float, y: Float) = Unit

    @Implementation
    fun update() = Unit

    @Implementation
    fun dismiss() = Unit
}
