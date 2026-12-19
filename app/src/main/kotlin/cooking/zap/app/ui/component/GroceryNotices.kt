package cooking.zap.app.ui.component

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import cooking.zap.app.R
import cooking.zap.app.repo.GroceryRepository.GroceryStatus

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

/** Why one list can't be changed right now. Null when it can. */
@Composable
fun groceryHeldText(status: GroceryStatus, listId: String): String? {
    val newer = status.newer[listId]
    return when {
        listId in status.refreshing -> stringResource(R.string.planner_refreshing)
        newer == null -> null
        newer.locked -> stringResource(R.string.grocery_newer_locked)
        !newer.loaded -> stringResource(R.string.grocery_newer_not_loaded)
        else -> stringResource(R.string.grocery_newer_exists)
    }
}

@Composable
fun GroceryTryAgain(loading: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = !loading) {
        Text(stringResource(if (loading) R.string.grocery_loading else R.string.grocery_try_again))
    }
}
