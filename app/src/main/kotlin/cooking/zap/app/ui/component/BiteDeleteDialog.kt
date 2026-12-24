package cooking.zap.app.ui.component

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import cooking.zap.app.R
import cooking.zap.app.viewmodel.BiteDeleteUi
import cooking.zap.app.viewmodel.BiteDeleteViewModel

/** Asks before deleting a Bite, and stays open until a relay has confirmed it. */
@Composable
fun BiteDeleteDialog(viewModel: BiteDeleteViewModel, account: String?) {
    val context = LocalContext.current
    LaunchedEffect(account) { viewModel.accountChanged() }
    LaunchedEffect(viewModel) {
        viewModel.deleted.collect { Toast.makeText(context, R.string.bites_deleted, Toast.LENGTH_SHORT).show() }
    }
    val ui = viewModel.ui.collectAsState().value ?: return
    if (ui.partly) {
        AlertDialog(
            onDismissRequest = viewModel::close,
            title = { Text(stringResource(R.string.bites_deleted)) },
            text = { Text(stringResource(R.string.bites_deleted_partly), Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = viewModel::close) { Text(stringResource(R.string.btn_ok)) } },
        )
        return
    }
    val others = ui.others ?: 0
    AlertDialog(
        onDismissRequest = viewModel::close,
        title = { Text(stringResource(R.string.bites_delete_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val body = stringResource(R.string.bites_delete_body)
                Text(if (others > 0) "$body " + pluralStringResource(R.plurals.bites_delete_copies, others, others) else body)
                ui.problem?.let {
                    Text(
                        stringResource(
                            when (it) {
                                BiteDeleteUi.Problem.NOT_SIGNED -> R.string.bites_delete_not_signed
                                BiteDeleteUi.Problem.UNCONFIRMED -> R.string.bites_delete_unconfirmed
                            }
                        ),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = viewModel::confirm, enabled = ui.others != null && !ui.deleting) {
                Text(
                    stringResource(
                        when {
                            ui.deleting -> R.string.bites_deleting
                            ui.problem == BiteDeleteUi.Problem.UNCONFIRMED -> R.string.bites_try_again
                            else -> R.string.btn_delete
                        }
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = viewModel::close, enabled = !ui.deleting) { Text(stringResource(R.string.btn_cancel)) }
        },
    )
}
