package cooking.zap.app.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cooking.zap.app.R
import cooking.zap.app.bites.BiteDeletion
import cooking.zap.app.bites.BitePage
import cooking.zap.app.bites.BiteRules
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.flow.StateFlow

/** What to show for a clip opened on its own. [byYou]: deleted on this phone just now. */
data class BitePageState(val page: BitePage, val byYou: Boolean = false)

/**
 * Asks for the creator's deletion of [clip]. Null, for anything that isn't a Bite, asks nothing.
 *
 * @param link the address or id the page was opened with. The cook's own deleted clip often
 * can't be found again, and is still said to be deleted.
 */
@Composable
fun rememberBitePage(
    clip: NostrEvent?,
    seenOn: (NostrEvent) -> List<String>,
    deletion: BiteDeletion,
    deleted: StateFlow<List<NostrEvent>>,
    link: String,
): BitePageState {
    val mine by deleted.collectAsState()
    // Both are kept while the cook is on another screen: coming back doesn't start over.
    var goneId by rememberSaveable(link) { mutableStateOf<String?>(null) }
    var shownId by rememberSaveable(link) { mutableStateOf<String?>(null) }
    LaunchedEffect(clip?.id) {
        if (clip == null || clip.id == goneId) return@LaunchedEffect
        deletion.watch(clip, seenOn(clip)).collect {
            if (it == BitePage.SHOWN) shownId = clip.id
            if (it == BitePage.DELETED) goneId = clip.id
        }
    }
    return bitePageState(clip, link, goneId, shownId, mine)
}

/**
 * @param goneId the version last found to be deleted. It stays so, whatever a relay says or
 * doesn't say later. A newer version at the same address has another id, and still opens.
 * @param shownId the version last found not to be.
 */
internal fun bitePageState(
    clip: NostrEvent?, link: String, goneId: String?, shownId: String?, mine: List<NostrEvent>,
): BitePageState {
    val byYou = mine.any { if (clip == null) BiteRules.names(it, link) else BiteRules.isDeletedBy(it, clip) }
    val gone = byYou || (goneId != null && (clip == null || clip.id == goneId))
    return when {
        gone -> BitePageState(BitePage.DELETED, byYou)
        clip == null || clip.id == shownId -> BitePageState(BitePage.SHOWN)
        else -> BitePageState(BitePage.CHECKING)
    }
}

/** In place of a clip that was deleted, or while that's being checked. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BitePageScreen(state: BitePageState, onBack: () -> Unit, onMoreBites: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
        ) {
            if (state.page == BitePage.CHECKING) {
                CircularProgressIndicator()
            } else {
                Text(
                    stringResource(if (state.byYou) R.string.bites_page_deleted else R.string.bites_page_deleted_by_creator),
                    textAlign = TextAlign.Center,
                )
                OutlinedButton(onClick = onMoreBites) { Text(stringResource(R.string.bites_more_bites)) }
            }
        }
    }
}
