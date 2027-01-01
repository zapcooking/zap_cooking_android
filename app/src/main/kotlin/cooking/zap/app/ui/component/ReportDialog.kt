package cooking.zap.app.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cooking.zap.app.R
import cooking.zap.app.nostr.Nip56.ReportCategory
import cooking.zap.app.report.ReportController
import cooking.zap.app.report.ReportTarget

/**
 * Reporting, for every screen. The post cards reach it themselves instead of being handed an
 * optional action, because a screen that forgets one would silently have no Report. For the same
 * reason there is no default: a screen outside the provider fails at once.
 */
val LocalReporter = staticCompositionLocalOf<ReportController> {
    error("LocalReporter isn't provided here, so nothing on this screen could be reported")
}

/** "Report" in an open menu. Shows nothing on the cook's own posts and profile. */
@Composable
fun ReportMenuItem(target: ReportTarget, closeMenu: () -> Unit) {
    val reporter = LocalReporter.current
    if (!reporter.canReport(target.pubkey)) return
    DropdownMenuItem(
        text = { Text(stringResource(R.string.action_report)) },
        trailingIcon = { Icon(Icons.Outlined.Flag, contentDescription = null) },
        onClick = {
            closeMenu()
            reporter.open(target)
        }
    )
}

/** A "more" button with only Report in it, for screens that have no menu of their own. */
@Composable
fun ReportOverflowMenu(target: ReportTarget) {
    if (!LocalReporter.current.canReport(target.pubkey)) return
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.cd_more_options))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            ReportMenuItem(target, closeMenu = { expanded = false })
        }
    }
}

/** In place of something reported on this phone, where the screen would otherwise show it. */
@Composable
fun ReportedNotice(modifier: Modifier = Modifier) {
    Text(
        text = stringResource(R.string.report_hidden_here),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    )
}

/** The report window. Shown once for the whole app, so it stays when the post scrolls away. */
@Composable
fun ReportDialogHost() {
    val reporter = LocalReporter.current
    val state by reporter.state.collectAsState()
    val now = state ?: return
    if (now.sent) SentDialog(now, reporter) else ReasonDialog(now, reporter)
}

@Composable
private fun ReasonDialog(state: ReportController.State, reporter: ReportController) {
    // Typed into directly, so a fast typist never waits for the state to come back around.
    var note by remember(state.target) { mutableStateOf(state.note) }
    AlertDialog(
        onDismissRequest = { reporter.close() },
        title = { Text(stringResource(R.string.title_report)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(R.string.msg_report_pick_category),
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(8.dp))
                Column(Modifier.selectableGroup()) {
                    ReportCategory.entries.forEach { category ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .selectable(
                                    selected = state.category == category,
                                    enabled = !state.sending,
                                    role = Role.RadioButton,
                                    onClick = { reporter.choose(category) }
                                )
                        ) {
                            RadioButton(
                                selected = state.category == category,
                                onClick = null,
                                enabled = !state.sending
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(categoryLabel(category), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                // Above the note, because it says who will read what's written there.
                if (state.category != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(
                            when {
                                !state.isPublic -> R.string.msg_report_private_notice
                                state.target.group != null -> R.string.msg_report_group_notice
                                else -> R.string.msg_report_public_notice
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
                if (state.category == ReportCategory.CHILD_SAFETY) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.msg_report_child_safety_first),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.msg_report_child_safety_danger),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = note,
                    onValueChange = {
                        note = it.take(ReportController.MAX_NOTE)
                        reporter.writeNote(note)
                    },
                    label = { Text(stringResource(R.string.label_report_reason)) },
                    enabled = !state.sending,
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                state.problem?.let { problem ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(
                            when (problem) {
                                ReportController.Problem.NOT_SENT -> R.string.msg_report_failed
                                ReportController.Problem.TOO_MANY -> R.string.msg_report_too_many
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = state.category != null && !state.sending,
                onClick = { reporter.send() }
            ) {
                Text(
                    stringResource(
                        when {
                            state.sending -> R.string.report_sending
                            state.problem != null -> R.string.report_try_again
                            else -> R.string.action_report
                        }
                    )
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !state.sending, onClick = { reporter.close() }) {
                Text(stringResource(R.string.btn_cancel))
            }
        }
    )
}

@Composable
private fun SentDialog(state: ReportController.State, reporter: ReportController) {
    AlertDialog(
        onDismissRequest = { reporter.close() },
        title = { Text(stringResource(R.string.title_report)) },
        text = {
            Text(
                text = stringResource(
                    if (state.blocked) R.string.report_person_blocked else R.string.msg_report_sent
                ),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            )
        },
        confirmButton = {
            TextButton(onClick = { reporter.close() }) { Text(stringResource(R.string.report_done)) }
        },
        dismissButton = {
            if (state.canBlock && !state.blocked) {
                TextButton(onClick = { reporter.blockPerson() }) {
                    Text(stringResource(R.string.report_block_person))
                }
            }
        }
    )
}

@Composable
private fun categoryLabel(category: ReportCategory): String = stringResource(
    when (category) {
        ReportCategory.CHILD_SAFETY -> R.string.report_cat_child_safety
        ReportCategory.ILLEGAL -> R.string.report_cat_illegal
        ReportCategory.NUDITY -> R.string.report_cat_nudity
        ReportCategory.HARASSMENT -> R.string.report_cat_harassment
        ReportCategory.SPAM -> R.string.report_cat_spam
        ReportCategory.OTHER -> R.string.report_cat_other
    }
)
