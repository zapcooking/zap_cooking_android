package cooking.zap.app.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cooking.zap.app.R
import cooking.zap.app.repo.InboxMover.Notice
import cooking.zap.app.repo.InboxMover.Problem

/** Offers to move the cook's private message inbox off the relay that shut down. See [cooking.zap.app.repo.InboxMover]. */
@Composable
fun InboxNotice(notice: Notice, onMove: () -> Unit, onHide: () -> Unit) {
    if (notice == Notice.Hidden) return
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (notice) {
                is Notice.Offer -> Offer(notice, onMove, onHide)
                Notice.Moving -> Text(stringResource(R.string.inbox_moving))
                else -> {
                    Text(stringResource(R.string.inbox_moved))
                    TextButton(onClick = onHide) { Text(stringResource(R.string.btn_done)) }
                }
            }
        }
    }
}

@Composable
private fun Offer(offer: Notice.Offer, onMove: () -> Unit, onHide: () -> Unit) {
    Text(
        stringResource(if (offer.others) R.string.inbox_closed_title_one_of else R.string.inbox_closed_title),
        style = MaterialTheme.typography.titleMedium,
    )
    Text(stringResource(R.string.inbox_closed_body), style = MaterialTheme.typography.bodyMedium)
    if (offer.others) {
        Text(stringResource(R.string.inbox_closed_others_stay), style = MaterialTheme.typography.bodyMedium)
    }
    offer.problem?.let {
        Text(
            stringResource(
                when (it) {
                    Problem.LIST_UNKNOWN -> R.string.inbox_problem_list_unknown
                    Problem.RELAY_FAILED -> R.string.inbox_problem_relay_failed
                    Problem.NOT_SIGNED -> R.string.inbox_problem_not_signed
                    Problem.NOT_SAVED -> R.string.inbox_problem_not_saved
                },
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onMove) {
            Text(stringResource(if (offer.problem == null) R.string.inbox_move else R.string.inbox_try_again))
        }
        TextButton(onClick = onHide) { Text(stringResource(R.string.inbox_not_now)) }
    }
}
