package cooking.zap.app.ui.component

import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import cooking.zap.app.R
import cooking.zap.app.repo.GroceryRepository.GroceryStatus
import cooking.zap.app.repo.GroceryRepository.NotDeleted
import cooking.zap.app.repo.GroceryRepository.NotSaved
import cooking.zap.app.repo.GroceryRepository.Notice

/** Why grocery lists may be missing or out of date, in web's words. Null when they're all here. */
@Composable
fun groceryProblemText(status: GroceryStatus, shown: Int): String? {
    val locked = status.locked.size
    return when {
        locked == 1 -> stringResource(if (shown > 0) R.string.grocery_locked_one else R.string.grocery_locked_only)
        locked > 1 && shown > 0 -> stringResource(R.string.grocery_locked_many, locked)
        locked > 1 -> stringResource(R.string.grocery_locked_only_many)
        status.loadFailed -> stringResource(if (shown > 0) R.string.grocery_load_incomplete else R.string.grocery_load_failed)
        else -> null
    }
}

/** “Party”, or “Party” and “Weekly shop”, or “Party”, “Weekly shop” and 2 more. Same as web's `nameList`. */
@Composable
private fun nameList(names: List<String>): String {
    val quoted = names.map { "“$it”" }
    return when (quoted.size) {
        0 -> ""
        1 -> quoted[0]
        2 -> stringResource(R.string.grocery_names_two, quoted[0], quoted[1])
        else -> stringResource(R.string.grocery_names_more, quoted[0], quoted[1], quoted.size - 2)
    }
}

/** On the page with every list. */
@Composable
fun unsavedListsText(titles: List<String>): String =
    stringResource(if (titles.size == 1) R.string.grocery_unsaved_one else R.string.grocery_unsaved_many, nameList(titles))

private val NotSaved.text: Int
    get() = when (this) {
        NotSaved.LOCKED -> R.string.grocery_newer_locked
        NotSaved.UNCONFIRMED -> R.string.grocery_save_unconfirmed
        NotSaved.REFUSED -> R.string.grocery_save_refused
        NotSaved.CHANGED -> R.string.grocery_save_changed
        NotSaved.DELETED -> R.string.grocery_save_deleted
    }

/** For [GroceryDeleteStoppedDialog]. Format it with the list's name, which only some of these use. */
val NotDeleted.text: Int
    get() = when (this) {
        NotDeleted.CHANGED -> R.string.grocery_error_delete_stopped
        NotDeleted.LOCKED -> R.string.grocery_error_delete_locked
        NotDeleted.UNCHECKED -> R.string.grocery_error_delete_unchecked
        NotDeleted.REFUSED -> R.string.grocery_error_delete_refused
        NotDeleted.UNCONFIRMED -> R.string.grocery_error_delete_unconfirmed
    }

/** What to say about one list's last save, and what the cook can do. */
@Composable
fun GrocerySaveNotice(
    notice: Notice,
    /** A save is under way, so there's nothing to tap until it ends. */
    saving: Boolean,
    onTryAgain: () -> Unit,
    onKeep: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    val why = notice.why
    when {
        why == NotSaved.DELETED -> RecordNotice(stringResource(why.text)) {
            OutlinedButton(onClick = onKeep, enabled = !saving) { Text(stringResource(R.string.grocery_keep_list)) }
            OutlinedButton(onClick = onRemove, enabled = !saving) { Text(stringResource(R.string.grocery_remove_list)) }
        }
        why != null -> RecordNotice(stringResource(why.text)) {
            TextButton(onClick = onTryAgain, enabled = !saving) {
                Text(stringResource(if (saving) R.string.grocery_saving else R.string.grocery_try_again))
            }
        }
        notice.signingAgain -> RecordNotice(stringResource(R.string.grocery_signing_again))
        notice.kept.isNotEmpty() -> RecordNotice(
            stringResource(
                if (notice.kept.size == 1) R.string.grocery_kept_one else R.string.grocery_kept_many,
                nameList(notice.kept),
            ),
        ) {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.grocery_kept_dismiss)) }
        }
    }
}

@Composable
fun GroceryTryAgain(loading: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = !loading) {
        Text(stringResource(if (loading) R.string.grocery_loading else R.string.grocery_try_again))
    }
}
