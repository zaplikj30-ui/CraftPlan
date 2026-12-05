package cz.craftplan.app

import java.util.UUID

/** Explicit current markers, not list indices or a dynamic "everything" wildcard. */
internal data class TrashPurgeSelection(
    val photos: List<PhotoTrashEntry>,
    val branches: List<OrganizationTrashMarker>,
)

/** The eventual workspace adapter must collect these under the same read as
 * the complete catalog. No default can silently imply a quiet workspace. */
internal data class TrashPurgeProtection(
    val pendingWork: Boolean,
    val backupOrRestoreActive: Boolean,
    val pinnedDocumentIds: Set<String>,
    val pinnedNodeIds: Set<String>,
    val pinnedMediaIds: Set<UUID>,
)

internal enum class TrashPurgeRefusal {
    EMPTY_SELECTION, WORKSPACE_BUSY, INVALID_CATALOG, STALE_SELECTION,
    SEPARATE_NESTED_TRASH, COPY_PROVENANCE, PROTECTED_CONTENT,
}

internal data class TrashPurgePhotoScope(
    val head: DocumentHead,
    val placement: String?,
    val media: StoredPhoto,
    /** Manifest verification checked both digest and content of every revision. */
    val revisionDigests: List<Pair<String, String>>,
)

internal sealed interface TrashPurgePreview {
    data class Refused(val reason: TrashPurgeRefusal) : TrashPurgePreview
    /** Description only, not permission to write or remove media. Stable values
     * can be compared after rereading the catalog; backup/cut IDs are not approval. */
    data class Scope(
        val selection: TrashPurgeSelection,
        val nodes: List<OrganizationNode>,
        val documents: List<TrashPurgePhotoScope>,
        val photosKeepingMissingOriginal: List<PhotoTrashEntry>,
        /** Ancestors displayed as context only; none are implied targets. */
        val contextNodes: List<OrganizationNode> = emptyList(),
        val contextTrashMarkers: List<OrganizationTrashMarker> = emptyList(),
        val retainedCopyProofSha256: String? = null,
        val copiedTargetsToRetire: Set<String> = emptySet(),
    ) : TrashPurgePreview
}

/** Read-only calculation using the existing revision/media and tree validators.
 * Nothing here opens a file, changes Room, or grants authority to a writer. */
internal fun previewTrashPurge(
    cut: BackupCut,
    selected: TrashPurgeSelection,
    protection: TrashPurgeProtection,
): TrashPurgePreview {
    fun refuse(reason: TrashPurgeRefusal) = TrashPurgePreview.Refused(reason)
    if (selected.photos.isEmpty() && selected.branches.isEmpty()) return refuse(TrashPurgeRefusal.EMPTY_SELECTION)
    if (protection.pendingWork || protection.backupOrRestoreActive) return refuse(TrashPurgeRefusal.WORKSPACE_BUSY)
    if (!cut.includesTrash) return refuse(TrashPurgeRefusal.INVALID_CATALOG)
    val media = try {
        PortableBackupArchive.verifyManifest(cut).associateBy { it.id.documentId }
    } catch (_: InvalidPortableBackup) {
        return refuse(TrashPurgeRefusal.INVALID_CATALOG)
    } catch (_: IllegalArgumentException) {
        return refuse(TrashPurgeRefusal.INVALID_CATALOG)
    } catch (_: java.io.IOException) {
        return refuse(TrashPurgeRefusal.INVALID_CATALOG)
    }

    return calculateVerifiedTrashPurge(cut.nodes, cut.documents, cut.copyOperations, cut.trashEntries,
        cut.organizationTrash, media, selected, protection)
}

/** The caller must validate organization, both Trash kinds, all copy
 * obligations and the exact affected histories under the same Room snapshot. */
internal fun calculateVerifiedTrashPurge(
    nodes: List<OrganizationNode>, selectedHistories: List<BackupDocument>, copyOperations: List<BackupCopyOperation>,
    trashEntries: List<PhotoTrashEntry>, organizationTrash: List<OrganizationTrashMarker>,
    media: Map<String, StoredPhoto>, selected: TrashPurgeSelection, protection: TrashPurgeProtection,
    allowHistoricalCopySource: Boolean = false,
    allowCompletedCopyTargets: Boolean = false,
): TrashPurgePreview {
    fun refuse(reason: TrashPurgeRefusal) = TrashPurgePreview.Refused(reason)
    if (selected.photos.isEmpty() && selected.branches.isEmpty()) return refuse(TrashPurgeRefusal.EMPTY_SELECTION)
    if (protection.pendingWork || protection.backupOrRestoreActive) return refuse(TrashPurgeRefusal.WORKSPACE_BUSY)
    val photoMarkers = trashEntries.associateBy { it.photoId }
    val branchMarkers = organizationTrash.associateBy { it.rootId }
    val photoIds = selected.photos.mapTo(hashSetOf()) { it.photoId }
    val rootIds = selected.branches.mapTo(hashSetOf()) { it.rootId }
    if (photoIds.size != selected.photos.size || rootIds.size != selected.branches.size ||
        selected.photos.any { it.restoredToRecovery || photoMarkers[it.photoId] != it } ||
        selected.branches.any { branchMarkers[it.rootId] != it }) return refuse(TrashPurgeRefusal.STALE_SELECTION)

    val children = nodes.groupBy { it.parentId }
    val pending = ArrayDeque(rootIds)
    val nodeIds = hashSetOf<String>()
    while (pending.isNotEmpty()) {
        val id = pending.removeFirst()
        if (!nodeIds.add(id)) continue // Explicitly selected ancestor and descendant overlap.
        if (id in branchMarkers && id !in rootIds) return refuse(TrashPurgeRefusal.SEPARATE_NESTED_TRASH)
        children[id].orEmpty().forEach { pending.addLast(it.id) }
    }
    val documents = selectedHistories.filter { it.head.documentId in photoIds || it.nodeId in nodeIds }
    if (photoIds.any { id -> documents.none { it.head.documentId == id } }) {
        return refuse(TrashPurgeRefusal.INVALID_CATALOG)
    }
    val affectedIds = documents.mapTo(hashSetOf()) { it.head.documentId }
    val historyById = documents.associateBy { it.head.documentId }
    val revisionOwners = documents.flatMap { doc -> doc.revisions.map { it.revisionId to doc.head.documentId } }.toMap()
    // Only the isolated writer can carry completed history across a target
    // or branch deletion. Every selected source pin is still validated.
    val copiedTargets = hashSetOf<String>()
    if (copyOperations.any { operation ->
        (!allowCompletedCopyTargets && (operation.intent.destination in nodeIds ||
            operation.intent.sources.any { it.placement in nodeIds })) ||
        operation.receipt.origins.any { origin ->
            val owner = revisionOwners[origin.sourceRevision]
            if (origin.targetId in affectedIds && (!allowCompletedCopyTargets ||
                    origin.targetId in operation.retiredTargetIds || !copiedTargets.add(origin.targetId))) {
                true
            } else (owner != null && owner != origin.sourceId) ||
                if (origin.sourceId in affectedIds) {
                    val pin = operation.intent.sources.singleOrNull { it.head.documentId == origin.sourceId }?.head
                    val doc = historyById.getValue(origin.sourceId)
                    val rev = doc.revisions.firstOrNull { it.revisionId == origin.sourceRevision }
                    !allowHistoricalCopySource || pin == null || rev == null ||
                        pin.revisionId != rev.revisionId || pin.storageGeneration != rev.storageGeneration ||
                        pin.previousRevisionId != rev.previousRevisionId
                } else false
        }
    }) return refuse(TrashPurgeRefusal.COPY_PROVENANCE)
    if (nodeIds.any { it in protection.pinnedNodeIds } || documents.any {
            it.head.documentId in protection.pinnedDocumentIds ||
                media.getValue(it.head.documentId).mediaId in protection.pinnedMediaIds
        }) return refuse(TrashPurgeRefusal.PROTECTED_CONTENT)

    val nodesById = nodes.associateBy { it.id }
    val contextIds = hashSetOf<String>()
    // Bind breadcrumbs to what the person actually sees. Each ancestor is
    // visited once, even when hundreds of photos share the same branch.
    for (start in selected.branches.map { it.originalParentId } +
        selected.photos.mapNotNull { it.originalNodeId }) {
        var id: String? = start
        while (id != null && id !in nodeIds && contextIds.add(id)) {
            id = nodesById[id]?.parentId
        }
    }

    return TrashPurgePreview.Scope(
        TrashPurgeSelection(selected.photos.sortedBy { it.photoId }, selected.branches.sortedBy { it.rootId }),
        nodes.filter { it.id in nodeIds }.sortedBy { it.id },
        documents.sortedBy { it.head.documentId }.map { document ->
            TrashPurgePhotoScope(document.head, document.nodeId, media.getValue(document.head.documentId),
                document.revisions.map { it.revisionId to it.snapshotDigest })
        },
        trashEntries.filter { it.photoId !in affectedIds && it.originalNodeId in nodeIds }.sortedBy { it.photoId },
        nodes.filter { it.id in contextIds }.sortedBy { it.id },
        organizationTrash.filter { it.rootId in contextIds }.sortedBy { it.rootId },
        copiedTargetsToRetire = copiedTargets.toSet(),
    )
}
