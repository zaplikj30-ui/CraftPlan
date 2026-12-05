package cz.craftplan.app

import java.io.IOException

/** An explicit exclusion cannot leave an included copy with an incomplete
 * receipt or discard a source that was still present in the selected workspace. */
internal class BackupTrashSelectionConflict : IOException("Trash exclusion conflicts with included copy history")

/** Projects a confirmed workspace cut into the explicitly selected scope.
 * Nothing is written and all surviving identities, bytes and placements stay
 * intact. An empty Trash is not the same as an omitted Trash. */
internal fun selectPortableBackupTrash(cut: BackupCut, includeTrash: Boolean): BackupCut {
    if (includeTrash) return cut

    val excluded = cut.trashEntries.asSequence()
        .filterNot(PhotoTrashEntry::restoredToRecovery)
        .map(PhotoTrashEntry::photoId)
        .toHashSet()
    if (excluded.isEmpty()) return cut.copy(includesTrash = false)

    // The projected archive is validated by the writer as usual. Also check the
    // original so filtering cannot hide inconsistent data in omitted records.
    PortableBackupArchive.verifyManifest(cut)
    val retainedOperations = cut.copyOperations.filter { operation ->
        val origins = operation.receipt.origins
        val hasIncludedTarget = origins.any { it.targetId !in excluded }
        if (!hasIncludedTarget) return@filter false
        if (origins.any { it.targetId in excluded || it.sourceId in excluded }) {
            throw BackupTrashSelectionConflict()
        }
        true
    }
    return cut.copy(
        documents = cut.documents.filterNot { it.head.documentId in excluded },
        copyOperations = retainedOperations,
        trashEntries = cut.trashEntries.filterNot { it.photoId in excluded },
        includesTrash = false,
    )
}
