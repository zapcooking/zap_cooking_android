package cooking.zap.app.ui.component

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap

/** Shared keep-awake helper so every surface that needs the screen on (inline
 *  feed players, the PiP mini player, live streams) can hold
 *  FLAG_KEEP_SCREEN_ON the same way the fullscreen player's dialog window
 *  already does. */

internal tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

/**
 * Who needs the screen on, per window. The flag is one setting shared by the
 * whole window, so each user holds its own claim: the window may sleep only
 * once nobody holds one. A video that pauses gives up its own claim and can't
 * end anyone else's.
 *
 * Claims are compared by identity, and claiming or releasing twice is the same
 * as once. Main thread only. Windows are held weakly, so a rebuilt activity
 * starts with no claims and the old window isn't leaked.
 */
internal class ScreenOnClaims<W : Any>(private val setScreenOn: (W, Boolean) -> Unit) {
    private val claims = WeakHashMap<W, MutableSet<Any>>()

    fun update(window: W, owner: Any, wanted: Boolean) {
        val held = claims.getOrPut(window) { Collections.newSetFromMap(IdentityHashMap()) }
        val before = held.isNotEmpty()
        if (wanted) held.add(owner) else held.remove(owner)
        val after = held.isNotEmpty()
        if (after != before) setScreenOn(window, after)
    }
}

private val windowClaims = ScreenOnClaims<Window> { window, on ->
    if (on) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    } else {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}

/**
 * Claims the hosting Activity's window for [owner], or gives that claim up.
 * [owner] must be the same object for both, and nothing else may use it. A
 * player passes its isPlaying state, so pause, playback end and interruption
 * let the screen sleep again, unless someone else still needs it on.
 *
 * Every owner must release its claim when it leaves the screen.
 */
internal fun Context.updateKeepScreenOn(owner: Any, wanted: Boolean) {
    findHostActivity()?.window?.let { windowClaims.update(it, owner, wanted) }
}

/** [claim] is true from ON_START to ON_STOP: shown, with the app in front. */
internal fun screenOnWhileShown(claim: (Boolean) -> Unit) = LifecycleEventObserver { _, event ->
    when (event) {
        Lifecycle.Event.ON_START -> claim(true)
        Lifecycle.Event.ON_STOP -> claim(false)
        else -> Unit
    }
}

/** Keeps the screen on while the calling screen is shown and the app is in
 *  front, however the cook leaves it. */
@Composable
internal fun KeepScreenOnWhileShown() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(context, lifecycle) {
        val owner = Any()
        // Added while already started, it is told ON_START right away.
        val observer = screenOnWhileShown { context.updateKeepScreenOn(owner, it) }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            context.updateKeepScreenOn(owner, false)
        }
    }
}
