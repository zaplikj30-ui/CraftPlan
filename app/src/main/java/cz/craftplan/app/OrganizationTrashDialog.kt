package cz.craftplan.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun OrganizationTrashDialog(
    snapshot: PhotoList,
    thumbnails: OrganizationThumbnails,
    busy: Boolean,
    mayRestore: Boolean,
    failed: Boolean,
    blockedByEditor: Boolean,
    restoredToRecovery: Int?,
    onRestore: (List<PhotoTrashEntry>) -> Unit,
    onClose: () -> Unit,
    treeItems: List<OrganizationTreeTrashItem> = emptyList(),
    onRestoreTree: (OrganizationTrashMarker) -> Unit = {},
) {
    val entries = remember(snapshot.trashEntries) { snapshot.trashEntries.filterNot { it.restoredToRecovery } }
    // Store the exact trash records, not just photo IDs: an old selection
    // must not implicitly restore a newer move of the same photo.
    var selected by remember { mutableStateOf(emptySet<PhotoTrashEntry>()) }
    val valid = remember(entries, selected) { entries.filter { it in selected } }
    LaunchedEffect(entries) { selected = selected.intersect(entries.toSet()) }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(R.string.organization_trash)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (blockedByEditor) Text(stringResource(R.string.organization_trash_close_editor))
                else if (failed) Text(stringResource(R.string.organization_trash_failed), color = MaterialTheme.colorScheme.error)
                if (restoredToRecovery != null) {
                    val message = if (restoredToRecovery > 0) R.string.organization_trash_restored_recovery
                        else R.string.organization_trash_restored
                    Text(stringResource(message))
                }
                if (entries.isEmpty() && treeItems.isEmpty()) Text(stringResource(R.string.organization_trash_empty))
                else {
                    if (entries.isNotEmpty()) TextButton(
                        onClick = { selected = entries.toSet() }, enabled = !busy && valid.size < entries.size) {
                        Text(stringResource(R.string.organization_select_all))
                    }
                    LazyColumn(Modifier.heightIn(max = 300.dp)) {
                        items(treeItems, key = { "branch:${it.marker.token}" }) { item ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                val type = stringResource(if (item.root.kind == OrganizationKind.JOB)
                                    R.string.organization_trash_type_job else R.string.organization_trash_type_folder)
                                val label = stringResource(R.string.organization_trash_branch_label, type, nodeLabel(item.root))
                                Text(label)
                                val path = item.originalParents.map { nodeLabel(it) }.joinToString(" / ")
                                Text(stringResource(R.string.organization_trash_original_path,
                                    if (item.pathTruncated) "… / $path" else path))
                                if (item.canRestoreHere) {
                                    val restoreLabel = stringResource(R.string.organization_trash_restore_named, label)
                                    TextButton(
                                        onClick = { onRestoreTree(item.marker) },
                                        enabled = !busy && mayRestore,
                                        modifier = Modifier.semantics { contentDescription = restoreLabel },
                                    ) { Text(stringResource(R.string.organization_trash_restore_branch)) }
                                } else Text(stringResource(R.string.organization_trash_restore_parent_first))
                            }
                        }
                        itemsIndexed(entries, key = { _, row -> row.photoId }) { index, row ->
                            OrganizationPreviewTile(
                                stringResource(R.string.organization_trash_photo, index + 1), OrganizationViewMode.LIST,
                                !busy, { selected = if (row in selected) selected - row else selected + row },
                                icon = R.drawable.ic_home_gallery, photo = PhotoId(row.photoId), thumbnails = thumbnails,
                                checked = row in valid,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onRestore(valid) }, enabled = !busy && mayRestore && valid.isNotEmpty()) {
                Text(stringResource(R.string.organization_trash_restore))
            }
        },
        dismissButton = {
            TextButton(onClick = onClose, enabled = !busy) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}
