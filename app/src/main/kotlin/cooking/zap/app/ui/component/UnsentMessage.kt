package cooking.zap.app.ui.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cooking.zap.app.R
import cooking.zap.app.relay.MessageState

/** The line under a message that isn't sent yet. Tapping it sends the message again. */
@Composable
fun MessageStatus(state: MessageState?, nameOf: (String) -> String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    if (state == null) return
    val again = state is MessageState.NotSent && state.canRetry()
    Box(modifier = modifier.fillMaxWidth().padding(end = 12.dp), contentAlignment = Alignment.CenterEnd) {
        Text(
            text = messageStatusText(state, again, nameOf),
            style = MaterialTheme.typography.labelSmall,
            textAlign = TextAlign.End,
            color = if (state is MessageState.NotSent) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .semantics { liveRegion = LiveRegionMode.Polite }
                .then(if (again) Modifier.clickable(role = Role.Button, onClick = onRetry).heightIn(min = 48.dp).wrapContentHeight() else Modifier)
                .padding(horizontal = 4.dp)
        )
    }
}

@Composable
private fun messageStatusText(state: MessageState, again: Boolean, nameOf: (String) -> String): String = when (state) {
    is MessageState.Sending -> stringResource(R.string.message_sending)
    is MessageState.NotSent -> {
        val count = state.missing.size
        when {
            state.people == 1 -> stringResource(if (again) R.string.message_not_sent_again else R.string.message_not_sent)
            count == 1 -> stringResource(
                if (again) R.string.message_not_sent_to_again else R.string.message_not_sent_to, nameOf(state.missing.single())
            )
            else -> pluralStringResource(
                if (again) R.plurals.message_not_sent_to_people_again else R.plurals.message_not_sent_to_people, count, count
            )
        }
    }
}

/** Opens when the member presses and holds an unsent message. [text] is null when it has none to copy. */
@Composable
fun UnsentMessageMenu(expanded: Boolean, onDismiss: () -> Unit, text: String?, onDelete: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var asksDelete by remember { mutableStateOf(false) }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (text != null) DropdownMenuItem(
            text = { Text(stringResource(R.string.message_copy_text)) },
            onClick = { onDismiss(); clipboard.setText(AnnotatedString(text)) },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.btn_delete)) },
            onClick = { onDismiss(); asksDelete = true },
        )
    }
    if (asksDelete) AlertDialog(
        onDismissRequest = { asksDelete = false },
        text = { Text(stringResource(R.string.message_delete_unsent)) },
        confirmButton = {
            TextButton(onClick = { asksDelete = false; onDelete() }) { Text(stringResource(R.string.btn_delete)) }
        },
        dismissButton = {
            TextButton(onClick = { asksDelete = false }) { Text(stringResource(R.string.btn_cancel)) }
        },
    )
}
