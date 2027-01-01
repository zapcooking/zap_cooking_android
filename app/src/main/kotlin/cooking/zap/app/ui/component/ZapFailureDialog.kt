package cooking.zap.app.ui.component

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import cooking.zap.app.R
import cooking.zap.app.viewmodel.SocialActionManager

/**
 * The one place that tells the member a zap failed, over whatever screen is open. Several are
 * told one after another.
 */
@Composable
fun ZapFailureDialog(actions: SocialActionManager) {
    val failures by actions.zapFailures.collectAsState()
    val failure = failures.firstOrNull() ?: return
    val seen = { actions.zapFailureSeen(failure) }
    AlertDialog(
        onDismissRequest = seen,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(failure.kind.title)) },
        text = { Text(failure.kind.text?.let { stringResource(it) } ?: failure.message) },
        confirmButton = { TextButton(onClick = seen) { Text(stringResource(R.string.btn_ok)) } },
    )
}
