package cooking.zap.app.ui.component

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cooking.zap.app.R
import cooking.zap.app.bites.BiteDraft
import cooking.zap.app.bites.BitesWiring
import cooking.zap.app.ui.screen.BiteMakerScreen
import cooking.zap.app.viewmodel.BiteMakerViewModel
import cooking.zap.app.viewmodel.BitePostingViewModel
import cooking.zap.app.viewmodel.FeedViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Where every screen starts a Bite. Its own screen is over the whole app: [BiteStudioHost]. */
@Stable
class BiteStudio(
    val making: BiteMakerViewModel,
    val posting: BitePostingViewModel,
    private val app: FeedViewModel,
    context: Context,
    /** The "Delete this Bite?" dialog is open. */
    private val isDeleting: () -> Boolean,
) {
    private val context = context.applicationContext

    val isOpen: Boolean get() = making.maker != null
    /** The last one is still being posted. */
    var isTooSoon by mutableStateOf(false)

    fun make() {
        val signer = app.signer ?: return
        if (app.getUserPubkey() != signer.pubkeyHex) return
        if (posting.isBusy) {
            isTooSoon = true
            return
        }
        // It would take the draft of the deleted Bite with it, or give it a new address.
        if (isDeleting()) return
        // From here on the draft is the camera's.
        posting.release()
        making.open(signer.pubkeyHex, BitesWiring.folder(context, signer.pubkeyHex), BitesWiring.makerParts(context, app))
    }

    fun post() {
        val maker = making.maker ?: return
        val signer = app.signer?.takeIf { it.pubkeyHex == maker.owner } ?: return
        if (maker.post { draft, file -> posting.start(draft, file, BitesWiring.poster(context, app, signer)) }) making.close()
    }

    /** One that's being posted isn't waiting for anything. */
    suspend fun isWaiting(): Boolean {
        val account = app.getUserPubkey() ?: return false
        return !posting.isBusy && withContext(Dispatchers.IO) { BitesWiring.isWaiting(context, account) }
    }

    /** Someone else is signed in, or nobody. */
    fun accountChanged(account: String?) {
        if (making.maker.let { it != null && it.owner != account }) making.close()
        posting.accountChanged(account)
    }
}

/**
 * The camera and the finished clip, over everything else.
 *
 * @param account who is signed in and can sign.
 * @param pickRecipe shows the cook's recipes.
 */
@Composable
fun BiteStudioHost(
    studio: BiteStudio,
    account: String?,
    pickRecipe: @Composable (onPick: (BiteDraft.Recipe) -> Unit, onDismiss: () -> Unit) -> Unit,
) {
    LaunchedEffect(studio, account) { studio.accountChanged(account) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(studio, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> studio.posting.back()
                Lifecycle.Event.ON_STOP -> studio.posting.left()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    if (studio.isTooSoon) {
        AlertDialog(
            onDismissRequest = { studio.isTooSoon = false },
            text = { Text(stringResource(R.string.bites_still_posting)) },
            confirmButton = { TextButton(onClick = { studio.isTooSoon = false }) { Text(stringResource(R.string.btn_ok)) } },
        )
    }

    val maker = studio.making.maker ?: return
    val live = maker.live
    LaunchedEffect(live) {
        if (live == null) return@LaunchedEffect
        studio.posting.showLive(live.event, live.everywhere)
        studio.making.close()
    }
    BiteMakerScreen(studio.making, maker, onPost = studio::post, pickRecipe = pickRecipe)
}
