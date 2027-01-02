package cooking.zap.app.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import cooking.zap.app.bites.BiteMaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * The Bite being made, if any. One for the app, so that it's still there when the screen is
 * rebuilt, such as after a change of font size.
 */
class BiteMakerViewModel : ViewModel() {
    /** Null when it isn't open. */
    var maker by mutableStateOf<BiteMaker?>(null)
        private set

    /** Not `viewModelScope`: the shot in progress is still kept after this is gone. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun open(owner: String, folder: File, parts: BiteMaker.Parts) {
        if (maker != null) return
        val new = BiteMaker(owner, folder, parts, scope)
        maker = new
        scope.launch { new.open() }
    }

    /** For what a screen starts and may not leave half done when it's rebuilt. */
    fun run(act: suspend BiteMaker.() -> Unit) {
        val maker = maker ?: return
        scope.launch { maker.act() }
    }

    /** The camera first: the clip behind it plays again as soon as this is gone. */
    fun close() {
        val old = maker ?: return
        scope.launch {
            old.close()
            if (maker === old) maker = null
        }
    }

    override fun onCleared() {
        val old = maker ?: return
        scope.launch { old.close() }
    }
}
