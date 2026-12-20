package cooking.zap.app.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cooking.zap.app.R

/**
 * Keeps [notice] in view above what it's about. With large text on a small screen it scrolls
 * by itself, so it never takes more than [maxHeight]. [showing] says which version is below,
 * when the cook has two to choose from.
 */
@Composable
fun PinnedNotice(maxHeight: Dp, showing: String?, notice: @Composable () -> Unit) {
    Column {
        Box(
            Modifier
                .heightIn(max = maxHeight)
                .padding(horizontal = 12.dp)
                .verticalScroll(rememberScrollState()),
        ) { notice() }
        if (showing != null) {
            Text(
                showing,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier
                    .padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

/** A notice about one saved record, such as a planned week or a grocery list, with what the cook can do about it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecordNotice(text: String, buttons: (@Composable () -> Unit)? = null) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = if (buttons == null) 12.dp else 4.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (buttons != null) {
            Spacer(Modifier.height(8.dp))
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) { buttons() }
        }
    }
}

/**
 * The cook's changes aren't saved, and another version exists. Neither choice is preselected.
 * Without [canKeepMine] the other one is from a newer app, which the text calls the newer one.
 */
@Composable
fun NewerVersionNotice(
    text: String,
    canKeepMine: Boolean,
    showingOther: Boolean,
    onShowOther: (Boolean) -> Unit,
    onKeepMine: () -> Unit,
    onUseOther: () -> Unit,
) {
    RecordNotice(text) {
        if (canKeepMine) {
            OutlinedButton(onClick = onKeepMine) { Text(stringResource(R.string.planner_keep_mine)) }
        }
        OutlinedButton(onClick = onUseOther) {
            Text(stringResource(if (canKeepMine) R.string.planner_use_other else R.string.planner_use_newer))
        }
        TextButton(onClick = { onShowOther(!showingOther) }) {
            Text(
                stringResource(
                    when {
                        showingOther -> R.string.planner_see_mine
                        canKeepMine -> R.string.planner_see_other
                        else -> R.string.planner_see_newer
                    },
                ),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/** Material's opacity for something disabled. */
fun Modifier.dimmed(on: Boolean): Modifier = if (on) alpha(0.38f) else this
