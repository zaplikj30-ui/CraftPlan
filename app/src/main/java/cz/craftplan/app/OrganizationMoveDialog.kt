package cz.craftplan.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun OrganizationSelectionBar(
    count: Int, available: Int, enabled: Boolean, onClose: () -> Unit,
    onSelectAll: () -> Unit, onMove: (() -> Unit)? = null, onCopy: (() -> Unit)? = null,
    onTrash: (() -> Unit)? = null, onPreview: (() -> Unit)? = null,
) {
    var actions by remember { mutableStateOf(false) }
    val actionLabel = stringResource(R.string.organization_selection_actions)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onClose, enabled = enabled) { Text(stringResource(R.string.cancel_value)) }
        Text(stringResource(R.string.organization_selection_count, count), Modifier.weight(1f))
        Box {
            TextButton(onClick = { actions = true }, enabled = enabled,
                modifier = Modifier.semantics { contentDescription = actionLabel }) { Text("⋮", style = MaterialTheme.typography.titleLarge) }
            DropdownMenu(expanded = actions, onDismissRequest = { actions = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.organization_select_all)) },
                    enabled = count < available,
                    onClick = { actions = false; onSelectAll() })
                if (onPreview != null) DropdownMenuItem(
                    text = { Text(stringResource(R.string.organization_photo_preview)) },
                    onClick = { actions = false; onPreview() },
                )
                if (onMove != null) DropdownMenuItem(text = { Text(stringResource(R.string.organization_move_photos)) },
                    onClick = { actions = false; onMove() })
                if (onCopy != null) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.organization_copy_photos)) },
                        onClick = { actions = false; onCopy() })
                }
                if (onTrash != null) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.organization_trash_move)) },
                        onClick = { actions = false; onTrash() })
                }
            }
        }
    }
}

@Composable
internal fun OrganizationMoveDialog(
    nodes: List<OrganizationNode>?, count: Int, busy: Boolean, failed: Boolean,
    loadFailed: Boolean, onRetryLoad: () -> Unit, onCreateDestination: () -> Unit,
    onDismiss: () -> Unit, onMove: (String) -> Unit, copy: Boolean = false, canConfirm: Boolean = true,
) {
    val paths = remember(nodes, copy) { moveDestinationPaths(nodes.orEmpty(), includeCustomers = copy) }
    val availability = organizationDestinationAvailability(nodes, loadFailed, paths)
    val rawLabels = paths.map { path ->
        val id = path.last().id
        id to organizationPhotoDestinationLabel(path)
    }
    val duplicates = remember(rawLabels) {
        rawLabels.groupingBy { it.second }.eachCount().filterValues { it > 1 }.keys
    }
    val labels = rawLabels.associate { (id, label) ->
        id to if (label in duplicates) "$label · $id" else label
    }
    val title = if (copy) R.string.organization_copy_photos else R.string.organization_move_photos
    val confirm = if (copy) R.string.organization_copy_confirm else R.string.organization_move_confirm
    val empty = if (copy) R.string.organization_copy_no_destinations else R.string.organization_move_no_destinations
    val failure = if (copy) R.string.organization_copy_start_failed else R.string.organization_move_failed
    var destination by remember { mutableStateOf<String?>(null) }
    val current = paths.firstOrNull { it.last().id == destination }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.organization_selection_count, count))
                when (availability) {
                    OrganizationDestinationAvailability.LOADING -> Text(stringResource(R.string.organization_destinations_loading))
                    OrganizationDestinationAvailability.FAILED -> TextButton(onClick = onRetryLoad, enabled = !busy) {
                        Text(stringResource(R.string.organization_load_failed))
                    }
                    OrganizationDestinationAvailability.EMPTY -> {
                        Text(stringResource(empty))
                        TextButton(onClick = onCreateDestination, enabled = !busy) {
                            Text(stringResource(if (copy) R.string.organization_new_customer else R.string.organization_new_job))
                        }
                    }
                    OrganizationDestinationAvailability.AVAILABLE -> LazyColumn(Modifier.heightIn(max = 220.dp)) {
                        items(paths, key = { it.last().id }) { path ->
                            val id = path.last().id
                            TextButton(onClick = { destination = id }, enabled = !busy,
                                modifier = Modifier.fillMaxWidth().semantics { selected = destination == id }) {
                                Text(labels.getValue(id))
                            }
                        }
                    }
                }
                if (current != null) {
                    Text(stringResource(R.string.organization_move_destination, labels.getValue(current.last().id)))
                }
                if (failed) Text(stringResource(failure), color = MaterialTheme.colorScheme.error)
                if (copy && busy) Text(stringResource(R.string.organization_copy_busy))
            }
        },
        confirmButton = {
            Button(onClick = { current?.last()?.id?.let(onMove) }, enabled = !busy && canConfirm && current != null) {
                Text(stringResource(confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.cancel_value)) }
        },
    )
}

@Composable
internal fun organizationPhotoDestinationLabel(path: List<OrganizationNode>): String {
    val parts = ArrayList<String>(path.size)
    for (node in path) parts += nodeLabel(node)
    if (path.last().kind == OrganizationKind.CUSTOMER) parts += stringResource(R.string.organization_unassigned)
    return parts.joinToString(" / ")
}
