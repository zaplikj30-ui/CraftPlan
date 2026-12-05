package cz.craftplan.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private data class TrashPurgeDialogRequest(
    val selection: TrashPurgeSelection,
    val preview: TrashPurgeConfirmationPreview,
    val wholeTrash: Boolean,
)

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
    onPurgePreview: ((TrashPurgeSelection, (TrashPurgeConfirmationPreview) -> Unit) -> Unit)? = null,
    onPurgeConfirm: ((TrashPurgeSelection, TrashPurgeConfirmation) -> Unit)? = null,
    purgeOutcome: PhotoEditorState.TrashPurgeOutcome? = null,
    purgeProgress: List<TrashGroupProgress>? = null,
    onPurgeResume: (() -> Unit)? = null,
) {
    val entries = remember(snapshot.trashEntries) { snapshot.trashEntries.filterNot { it.restoredToRecovery } }
    // Store the exact trash records, not just photo IDs: an old selection
    // must not implicitly restore a newer move of the same photo.
    var selected by remember { mutableStateOf(emptySet<PhotoTrashEntry>()) }
    val valid = remember(entries, selected) { entries.filter { it in selected } }
    LaunchedEffect(entries) { selected = selected.intersect(entries.toSet()) }
    val branchMarkers = remember(treeItems) { treeItems.map { it.marker } }
    var selectedBranches by remember { mutableStateOf(emptySet<OrganizationTrashMarker>()) }
    val validBranches = remember(branchMarkers, selectedBranches) { branchMarkers.filter { it in selectedBranches } }
    LaunchedEffect(branchMarkers) { selectedBranches = selectedBranches.intersect(branchMarkers.toSet()) }
    val selection = TrashPurgeSelection(valid, validBranches)
    // On any rotation or changed marker rebuild the preview, never retain an
    // old confirmation through state restoration or selection changes.
    var request by remember(selection, entries, treeItems) { mutableStateOf<TrashPurgeDialogRequest?>(null) }
    request?.let { current ->
        val confirmation = (current.preview as? TrashPurgeConfirmationPreview.Ready)?.confirmation
        val confirm = if (onPurgeConfirm != null && confirmation != null) ({
            request = null
            onPurgeConfirm(current.selection, confirmation)
        }) else null
        OrganizationTrashPurgePreviewDialog(current.preview, thumbnails,
            entries.mapIndexed { index, photo -> photo.photoId to index + 1 }.toMap(),
            onConfirm = confirm, busy = busy, onClose = { request = null }, wholeTrash = current.wholeTrash)
        return
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(R.string.organization_trash)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (purgeOutcome != null) Text(stringResource(when (purgeOutcome) {
                    PhotoEditorState.TrashPurgeOutcome.CHECK_AGAIN -> R.string.organization_trash_purge_check_again
                    PhotoEditorState.TrashPurgeOutcome.FILES_PENDING -> R.string.organization_trash_purge_pending
                    PhotoEditorState.TrashPurgeOutcome.COMPLETE -> R.string.organization_trash_purge_complete
                }))
                if (!busy && !purgeProgress.isNullOrEmpty()) {
                    LazyColumn(Modifier.heightIn(max = 132.dp)) {
                        purgeProgress.forEachIndexed { index, group ->
                            item {
                                Text(stringResource(R.string.organization_trash_purge_progress_group,
                                    index + 1, group.removedNodeCount))
                            }
                            itemsIndexed(group.files) { fileIndex, progress ->
                                val status = stringResource(when (progress) {
                                    TrashFileProgress.WAITING -> R.string.organization_trash_file_waiting
                                    TrashFileProgress.REMOVED_UNCONFIRMED -> R.string.organization_trash_file_unconfirmed
                                    TrashFileProgress.COMPLETE -> R.string.organization_trash_file_complete
                                    TrashFileProgress.UNVERIFIED -> R.string.organization_trash_file_unverified
                                })
                                Text(stringResource(R.string.organization_trash_purge_progress_file, fileIndex + 1, status))
                            }
                        }
                    }
                }
                if (onPurgeResume != null) {
                    TextButton(onClick = onPurgeResume, enabled = !busy) {
                        Text(stringResource(R.string.organization_trash_purge_resume))
                    }
                }
                if (blockedByEditor) Text(stringResource(R.string.organization_trash_close_editor))
                else if (failed) Text(stringResource(R.string.organization_trash_failed), color = MaterialTheme.colorScheme.error)
                if (restoredToRecovery != null) {
                    val message = if (restoredToRecovery > 0) R.string.organization_trash_restored_recovery
                        else R.string.organization_trash_restored
                    Text(stringResource(message))
                }
                if (entries.isEmpty() && treeItems.isEmpty()) Text(stringResource(R.string.organization_trash_empty))
                else {
                    if (entries.isNotEmpty() || (onPurgePreview != null && branchMarkers.isNotEmpty())) TextButton(
                        onClick = {
                            selected = entries.toSet()
                            if (onPurgePreview != null) selectedBranches = branchMarkers.toSet()
                        },
                        enabled = !busy && (valid.size < entries.size ||
                            onPurgePreview != null && validBranches.size < branchMarkers.size),
                    ) {
                        Text(stringResource(R.string.organization_select_all))
                    }
                    LazyColumn(Modifier.heightIn(max = 300.dp)) {
                        items(treeItems, key = { "branch:${it.marker.token}" }) { item ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                val type = stringResource(if (item.root.kind == OrganizationKind.JOB)
                                    R.string.organization_trash_type_job else R.string.organization_trash_type_folder)
                                val label = stringResource(R.string.organization_trash_branch_label, type, nodeLabel(item.root))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (onPurgePreview != null) {
                                        val selectLabel = stringResource(R.string.organization_trash_choose_named, label)
                                        Checkbox(checked = item.marker in validBranches, enabled = !busy,
                                            onCheckedChange = { checked ->
                                                selectedBranches = if (checked) selectedBranches + item.marker
                                                    else selectedBranches - item.marker
                                            }, modifier = Modifier.semantics { contentDescription = selectLabel })
                                    }
                                    Text(label)
                                }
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
                if (validBranches.isNotEmpty()) Text(stringResource(R.string.organization_trash_branch_restore_hint))
                if (onPurgePreview != null && (valid.isNotEmpty() || validBranches.isNotEmpty())) {
                    TextButton(onClick = {
                        onPurgePreview(selection) { request = TrashPurgeDialogRequest(selection, it, false) }
                    }, enabled = !busy) {
                        Text(stringResource(R.string.organization_trash_open_purge_preview))
                    }
                }
                if (onPurgePreview != null && onPurgeConfirm != null && (entries.isNotEmpty() || branchMarkers.isNotEmpty())) {
                    TextButton(onClick = {
                        // Snapshot all top-level entries shown by this workspace, not a future wildcard.
                        val all = TrashPurgeSelection(entries, branchMarkers)
                        onPurgePreview(all) { request = TrashPurgeDialogRequest(all, it, true) }
                    }, enabled = !busy) { Text(stringResource(R.string.organization_trash_empty_all)) }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onRestore(valid) }, enabled = !busy && mayRestore && valid.isNotEmpty()) {
                Text(stringResource(if (onPurgePreview == null) R.string.organization_trash_restore
                    else R.string.organization_trash_restore_selected_photos))
            }
        },
        dismissButton = {
            TextButton(onClick = onClose, enabled = !busy) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}
