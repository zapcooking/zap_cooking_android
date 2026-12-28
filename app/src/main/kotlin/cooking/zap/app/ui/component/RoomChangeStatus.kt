package cooking.zap.app.ui.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import cooking.zap.app.R
import cooking.zap.app.viewmodel.GroupListViewModel
import cooking.zap.app.viewmodel.RoomChange
import cooking.zap.app.viewmodel.RoomChange.Action
import cooking.zap.app.viewmodel.RoomChange.State

/** A row that says what is being done, such as "Removing…". */
@Composable
fun RoomBusyRow(text: String, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Says why a change to a room didn't go through, one at a time, and offers to try again.
 *
 * @param groupId only this room's changes. Null for every room's.
 */
@Composable
fun RoomChangeProblem(
    groupListViewModel: GroupListViewModel,
    nameOf: (pubkey: String) -> String,
    relayUrl: String? = null,
    groupId: String? = null,
) {
    val changes by groupListViewModel.roomChanges.collectAsState()
    val change = changes.firstOrNull {
        it.state != State.UnderWay && (groupId == null || (it.groupId == groupId && it.relayUrl.isRelay(relayUrl)))
    } ?: return
    val name = change.target?.let(nameOf).orEmpty()
    val close = { groupListViewModel.dismissChange(change) }
    val leaving = change.action == Action.LEAVE
    AlertDialog(
        onDismissRequest = close,
        title = { Text(title(change, name)) },
        text = {
            Column {
                Text(explanation(change, name))
                if (leaving) {
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.room_change_leave_phone_only))
                }
            }
        },
        confirmButton = {
            // The relay's no stays a no. Leaving is worth another try: it may have been a passing problem.
            if (leaving || change.state !is State.Refused) TextButton(onClick = change.tryAgain) { Text(stringResource(R.string.room_change_try_again)) }
        },
        dismissButton = {
            TextButton(onClick = close) { Text(stringResource(R.string.btn_close)) }
            if (leaving) TextButton(onClick = { groupListViewModel.removeFromPhone(change) }) {
                Text(stringResource(R.string.room_change_remove_from_phone), color = MaterialTheme.colorScheme.error)
            }
        }
    )
}

/** A page can be opened with the address as a link wrote it. */
private fun String.isRelay(other: String?) = lowercase().trimEnd('/') == other?.lowercase()?.trimEnd('/')

@Composable
private fun title(change: RoomChange, name: String): String {
    val unsure = change.state == State.Unknown
    return when {
        change.action == Action.DETAILS_OF_NEW ->
            stringResource(if (unsure) R.string.room_change_new_details_unsure else R.string.room_change_new_details_failed)
        unsure -> stringResource(R.string.room_change_unsure)
        else -> when (change.action) {
            Action.JOIN -> stringResource(R.string.title_join_rejected)
            Action.CREATE -> stringResource(R.string.room_change_create_failed)
            Action.INVITE -> stringResource(R.string.room_change_invite_failed)
            Action.ROLE -> stringResource(R.string.room_change_role_failed)
            Action.REMOVE -> stringResource(R.string.room_change_remove_failed, name)
            Action.LEAVE -> stringResource(R.string.room_change_leave_failed)
            Action.DELETE -> stringResource(R.string.room_change_delete_failed)
            Action.EDIT, Action.DETAILS_OF_NEW -> stringResource(R.string.room_change_edit_failed)
        }
    }
}

@Composable
private fun explanation(change: RoomChange, name: String): String {
    // "Nothing was changed" would be wrong for it: the group was created.
    val newDetails = change.action == Action.DETAILS_OF_NEW
    return when (val state = change.state) {
        State.UnderWay -> ""
        State.NotSent -> stringResource(if (newDetails) R.string.room_change_new_details_not_sent else R.string.room_change_not_sent)
        State.NotSigned -> stringResource(if (newDetails) R.string.room_change_new_details_not_signed else R.string.room_change_not_signed)
        State.NotMade -> stringResource(R.string.room_change_not_made)
        is State.Refused -> when {
            change.action == Action.CREATE && state.reason.contains("member", ignoreCase = true) ->
                stringResource(R.string.msg_create_members_only)
            change.action == Action.JOIN -> stringResource(R.string.msg_join_rejected_body) +
                if (state.reason.isBlank()) "" else "\n\nRelay said: ${state.reason}"
            state.reason.isBlank() -> stringResource(R.string.room_change_refused_no_reason)
            else -> stringResource(R.string.room_change_refused, state.reason)
        }
        State.Unknown -> when (change.action) {
            Action.JOIN -> stringResource(R.string.room_change_join_unsure)
            Action.CREATE -> stringResource(R.string.room_change_create_unsure)
            Action.DETAILS_OF_NEW -> stringResource(R.string.room_change_new_details_no_answer)
            Action.EDIT -> stringResource(R.string.room_change_edit_unsure)
            Action.INVITE -> stringResource(R.string.room_change_invite_unsure)
            Action.ROLE -> stringResource(R.string.room_change_role_unsure)
            Action.REMOVE -> stringResource(R.string.room_change_remove_unsure, name)
            Action.LEAVE -> stringResource(R.string.room_change_leave_unsure)
            Action.DELETE -> stringResource(R.string.room_change_delete_unsure)
        }
    }
}

/** Closes the page of a room once it's gone from the phone, after leaving or deleting it. */
@Composable
fun CloseWhenRoomIsGone(isHere: Boolean, onGone: () -> Unit) {
    var wasHere by remember { mutableStateOf(isHere) }
    LaunchedEffect(isHere) {
        if (isHere) wasHere = true
        else if (wasHere) {
            wasHere = false
            onGone()
        }
    }
}
