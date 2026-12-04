package cz.craftplan.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun OrganizationCopyStatusDialog(
    work: OrganizationCopyWork,
    nodes: List<OrganizationNode>,
    busy: Boolean,
    ready: Boolean,
    failed: Boolean,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onAcknowledge: () -> Unit,
) {
    val completed = work.receipt != null
    val path = remember(nodes, work.intent.destination) {
        moveDestinationPaths(nodes).firstOrNull { it.last().id == work.intent.destination }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(if (completed && ready) R.string.organization_copy_committed
            else R.string.organization_copy_pending)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (path != null) {
                    val labels = mutableListOf<String>()
                    for (node in path) labels += nodeLabel(node)
                    Text(stringResource(R.string.organization_move_destination, labels.joinToString(" / ")))
                } else Text(stringResource(R.string.organization_copy_destination_unavailable))
                Text(stringResource(
                    if (completed && ready) R.string.organization_copy_finished_count else R.string.organization_selection_count,
                    work.intent.sources.size,
                ))
                if (!ready) Text(stringResource(R.string.organization_copy_check_failed))
                else if (failed) {
                    val message = if (completed) R.string.organization_copy_ack_failed
                        else R.string.organization_copy_recovery_failed
                    Text(stringResource(message), color = MaterialTheme.colorScheme.error)
                }
                if (busy) Text(stringResource(R.string.organization_copy_busy))
                if (ready && !completed) {
                    TextButton(onClick = onCancel, enabled = !busy) {
                        Text(stringResource(R.string.organization_copy_cancel))
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = if (!ready) onRefresh else if (completed) onAcknowledge else onRetry, enabled = !busy) {
                Text(stringResource(if (!ready) R.string.organization_copy_check_again
                    else if (completed) android.R.string.ok else R.string.organization_copy_resume))
            }
        },
        dismissButton = {
            TextButton(onClick = onClose, enabled = !busy) { Text(stringResource(R.string.organization_copy_later)) }
        },
    )
}
