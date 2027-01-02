package cooking.zap.app.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import cooking.zap.app.R
import cooking.zap.app.bites.Bite
import cooking.zap.app.bites.BiteDeletion
import cooking.zap.app.bites.BiteRules
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.ui.screen.biteProblem
import cooking.zap.app.viewmodel.BitePhase
import cooking.zap.app.viewmodel.BitePostingViewModel

/**
 * The Bite being posted, over whichever screen its cook is on.
 *
 * @param onView opens the clip. Null in the post composer: it can't, and with the phone on its side
 *   the keyboard leaves it no room for a message at all.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BitePostingStrip(posting: BitePostingViewModel, onView: ((NostrEvent) -> Unit)?, modifier: Modifier = Modifier) {
    val phase by posting.phase.collectAsState()
    val text = bitePhaseText(phase) ?: return
    if (onView == null && LocalConfiguration.current.screenHeightDp < 480) return

    val view = LocalView.current
    // Not every percent.
    LaunchedEffect(step(phase)) {
        @Suppress("DEPRECATION")
        view.announceForAccessibility(text)
    }

    val context = LocalContext.current
    val density = LocalDensity.current
    // In the composer what's being written needs room too.
    val largest = if (onView == null) 1.5f else Float.MAX_VALUE
    CompositionLocalProvider(LocalDensity provides Density(density.density, minOf(density.fontScale, largest))) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shadowElevation = 8.dp,
            modifier = modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            // The buttons go under the text when they don't fit next to it.
            FlowRow(
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.padding(start = 16.dp, end = 8.dp),
            ) {
                Text(
                    text,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.align(Alignment.CenterVertically).padding(top = 14.dp, bottom = 14.dp, end = 8.dp),
                )
                when (val now = phase) {
                    BitePhase.Idle, BitePhase.Publishing -> Unit
                    is BitePhase.Uploading -> StripButton(stringResource(R.string.btn_cancel), posting::cancel)
                    is BitePhase.Live -> {
                        if (onView != null) {
                            StripButton(stringResource(R.string.bites_view)) {
                                posting.release()
                                onView(now.event)
                            }
                        }
                        StripButton(stringResource(R.string.btn_share)) {
                            val bite = Bite(BiteRules.clipKey(now.event), now.event, BiteDeletion.CONFIRM)
                            shareBite(context, bite, Nip71.getTitle(now.event)?.trim().orEmpty())
                        }
                        CloseStrip(posting::release)
                    }
                    is BitePhase.Failed -> {
                        if (now.why.canTryAgain) StripButton(stringResource(R.string.bites_try_again), posting::tryAgain)
                        // The draft stays, behind the camera button.
                        CloseStrip(posting::release)
                    }
                }
            }
        }
    }
}

@Composable
private fun StripButton(name: String, onClick: () -> Unit) = TextButton(onClick = onClick) { Text(name) }

@Composable
private fun CloseStrip(onClick: () -> Unit) = IconButton(onClick = onClick) {
    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.btn_close))
}

private fun step(phase: BitePhase): Int = when (phase) {
    BitePhase.Idle -> 0
    is BitePhase.Uploading, BitePhase.Publishing -> 1
    is BitePhase.Live -> 2
    is BitePhase.Failed -> 3
}

/** Null when there's nothing to say. */
@Composable
private fun bitePhaseText(phase: BitePhase): String? = when (phase) {
    BitePhase.Idle -> null
    is BitePhase.Uploading -> stringResource(R.string.bites_posting, (phase.part * 100).toInt())
    BitePhase.Publishing -> stringResource(R.string.bites_posting, 100)
    is BitePhase.Live -> stringResource(R.string.bites_live)
    is BitePhase.Failed -> when (val why = phase.why) {
        is BitePhase.Failure.Upload -> stringResource(why.problem?.let(::biteProblem) ?: R.string.bites_not_uploaded)
        BitePhase.Failure.Publishing -> stringResource(R.string.bites_not_published)
        BitePhase.Failure.Signing -> stringResource(R.string.bites_not_posted)
    }
}
