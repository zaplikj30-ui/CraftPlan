package cz.craftplan.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Preview is read-only until an explicit, fixture-authorized confirmation. */
@Composable
internal fun OrganizationTrashPurgePreviewDialog(
    preview: TrashPurgeConfirmationPreview, thumbnails: OrganizationThumbnails,
    originalPhotoNumbers: Map<String, Int>, onConfirm: (() -> Unit)? = null,
    busy: Boolean = false, onClose: () -> Unit, wholeTrash: Boolean = false,
) {
    val details = (preview as? TrashPurgeConfirmationPreview.Ready)?.confirmation?.details()
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(if (wholeTrash) R.string.organization_trash_empty_all
            else R.string.organization_trash_purge_preview_title)) },
        text = {
            if (details == null) {
                val reason = (preview as TrashPurgeConfirmationPreview.Refused).reason
                Text(stringResource(when (reason) {
                    TrashPurgeRefusal.SEPARATE_NESTED_TRASH -> R.string.organization_trash_purge_separate
                    TrashPurgeRefusal.COPY_PROVENANCE, TrashPurgeRefusal.PROTECTED_CONTENT ->
                        R.string.organization_trash_purge_protected
                    else -> R.string.organization_trash_purge_unavailable
                }))
            } else {
                val nodesById = (details.affectedFoldersAndJobs + details.contextNodes).associateBy { it.id }
                val unnamed = stringResource(R.string.organization_trash_purge_unnamed)
                fun path(id: String): String? {
                    val names = mutableListOf<String>()
                    var node = nodesById[id]
                    repeat(12) {
                        val item = node ?: return names.asReversed().joinToString(" / ").ifEmpty { null }
                        names += item.name ?: unnamed
                        node = item.parentId?.let(nodesById::get)
                    }
                    return (if (node != null) "… / " else "") + names.asReversed().joinToString(" / ")
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(if (onConfirm == null) R.string.organization_trash_purge_preview_warning
                        else R.string.organization_trash_purge_confirm_warning),
                        color = MaterialTheme.colorScheme.error)
                    Text(stringResource(R.string.organization_trash_purge_preview_counts,
                        details.affectedFoldersAndJobs.size, details.affectedPhotos.size))
                    LazyColumn(Modifier.heightIn(max = 300.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        itemsIndexed(details.affectedFoldersAndJobs, key = { _, row -> "node:${row.id}" }) { _, node ->
                            val type = stringResource(if (node.kind == OrganizationKind.JOB)
                                R.string.organization_trash_type_job else R.string.organization_trash_type_folder)
                            Column {
                                Text(stringResource(R.string.organization_trash_branch_label, type,
                                    node.name ?: unnamed))
                                node.parentId?.let(::path)?.let {
                                    Text(stringResource(R.string.organization_trash_original_path, it),
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        itemsIndexed(details.affectedPhotos, key = { _, row -> "photo:${row.id}" }) { index, photo ->
                            Column {
                                val originalNumber = originalPhotoNumbers[photo.id]
                                val label = if (originalNumber != null)
                                    stringResource(R.string.organization_trash_photo, originalNumber)
                                else stringResource(R.string.organization_trash_purge_photo_in_branch, index + 1)
                                OrganizationPreviewTile(label, OrganizationViewMode.LIST, false, {},
                                    icon = R.drawable.ic_home_gallery, photo = PhotoId(photo.id), thumbnails = thumbnails)
                                if (onConfirm != null) {
                                    // The scope and the durable photo proofs are both ordered by document ID.
                                    Text(stringResource(R.string.organization_trash_purge_preview_number, index + 1),
                                        style = MaterialTheme.typography.bodySmall)
                                }
                                photo.originalLocationId?.let(::path)?.let {
                                    Text(stringResource(R.string.organization_trash_original_path, it),
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        if (details.separatelyTrashedPhotosStaying.isNotEmpty()) item {
                            Text(stringResource(R.string.organization_trash_purge_staying,
                                details.separatelyTrashedPhotosStaying.size))
                        }
                        if (details.previouslyRecoveredPhotosStaying.isNotEmpty()) item {
                            Text(stringResource(R.string.organization_trash_purge_recovered_staying,
                                details.previouslyRecoveredPhotosStaying.size))
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (onConfirm != null) {
                Button(onClick = onConfirm, enabled = !busy, colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError,
                )) { Text(stringResource(R.string.organization_trash_purge_confirm)) }
            } else {
                TextButton(onClick = onClose, enabled = !busy) {
                    Text(stringResource(R.string.organization_trash_purge_back))
                }
            }
        },
        dismissButton = if (onConfirm != null) ({
            TextButton(onClick = onClose, enabled = !busy) { Text(stringResource(R.string.organization_trash_purge_back)) }
        }) else null,
    )
}
