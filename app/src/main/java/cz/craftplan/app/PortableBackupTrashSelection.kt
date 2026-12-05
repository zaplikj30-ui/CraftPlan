package cz.craftplan.app

import java.io.IOException

/** An explicit exclusion cannot leave an included copy with an incomplete
 * receipt or discard a source that was still present in the selected workspace. */
internal class BackupTrashSelectionConflict : IOException("Trash exclusion conflicts with included copy history")

/** Projects a confirmed workspace cut into the explicitly selected scope.
 * Nothing is written and all surviving identities, bytes and placements stay
 * intact. An empty Trash is not the same as an omitted Trash. */
internal fun selectPortableBackupTrash(
    cut: BackupCut, includeTrash: Boolean,
    policy: PortableBackupArchivePolicy = PortableBackupArchivePolicy.CLASSIC,
): BackupCut {
    if (includeTrash) return cut

    val excluded = cut.trashEntries.asSequence()
        .filterNot(PhotoTrashEntry::restoredToRecovery)
        .map(PhotoTrashEntry::photoId)
        .toHashSet()
    if (excluded.isEmpty() && cut.organizationTrash.isEmpty()) return cut.copy(includesTrash = false)

    // Validate before filtering; an omitted scope must not hide an invalid original.
    PortableBackupArchive.verifyManifest(cut, policy)
    val hiddenNodes = if (cut.organizationTrash.isEmpty()) emptySet()
        else OrganizationTrashTree.build(cut.nodes, cut.organizationTrash).hiddenIds
    cut.documents.filter { it.nodeId in hiddenNodes }.forEach { excluded += it.head.documentId }
    val retainedOperations = cut.copyOperations.filter { operation ->
        val origins = operation.receipt.origins
        val hasIncludedTarget = origins.any { it.targetId !in excluded }
        if (!hasIncludedTarget) return@filter false
        if (operation.intent.destination in hiddenNodes ||
            origins.any { it.targetId in excluded || it.sourceId in excluded }) {
            throw BackupTrashSelectionConflict()
        }
        true
    }
    return cut.copy(
        nodes = cut.nodes.filterNot { it.id in hiddenNodes },
        organizationTrash = emptyList(),
        documents = cut.documents.filterNot { it.head.documentId in excluded },
        copyOperations = retainedOperations,
        trashEntries = cut.trashEntries.filterNot { it.photoId in excluded },
        includesTrash = false,
    )
}
