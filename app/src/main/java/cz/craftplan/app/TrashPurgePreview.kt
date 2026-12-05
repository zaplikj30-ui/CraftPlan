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

    val photoMarkers = cut.trashEntries.associateBy { it.photoId }
    val branchMarkers = cut.organizationTrash.associateBy { it.rootId }
    val photoIds = selected.photos.mapTo(hashSetOf()) { it.photoId }
    val rootIds = selected.branches.mapTo(hashSetOf()) { it.rootId }
    if (photoIds.size != selected.photos.size || rootIds.size != selected.branches.size ||
        selected.photos.any { it.restoredToRecovery || photoMarkers[it.photoId] != it } ||
        selected.branches.any { branchMarkers[it.rootId] != it }) return refuse(TrashPurgeRefusal.STALE_SELECTION)

    val children = cut.nodes.groupBy { it.parentId }
    val pending = ArrayDeque(rootIds)
    val nodeIds = hashSetOf<String>()
    while (pending.isNotEmpty()) {
        val id = pending.removeFirst()
        if (!nodeIds.add(id)) continue // Explicitly selected ancestor and descendant overlap.
        if (id in branchMarkers && id !in rootIds) return refuse(TrashPurgeRefusal.SEPARATE_NESTED_TRASH)
        children[id].orEmpty().forEach { pending.addLast(it.id) }
    }
    val documents = cut.documents.filter { it.head.documentId in photoIds || it.nodeId in nodeIds }
    val affectedIds = documents.mapTo(hashSetOf()) { it.head.documentId }
    // A copy can still need its historical references even when all affected
    // documents are in Trash. This preview never rewrites/retires copy receipts.
    if (cut.copyOperations.any { operation ->
        operation.intent.destination in nodeIds ||
            operation.intent.sources.any { it.head.documentId in affectedIds || it.placement in nodeIds } ||
            operation.receipt.origins.any { it.sourceId in affectedIds || it.targetId in affectedIds }
    }) return refuse(TrashPurgeRefusal.COPY_PROVENANCE)
    if (nodeIds.any { it in protection.pinnedNodeIds } || documents.any {
            it.head.documentId in protection.pinnedDocumentIds ||
                media.getValue(it.head.documentId).mediaId in protection.pinnedMediaIds
        }) return refuse(TrashPurgeRefusal.PROTECTED_CONTENT)

    val nodesById = cut.nodes.associateBy { it.id }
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
        cut.nodes.filter { it.id in nodeIds }.sortedBy { it.id },
        documents.sortedBy { it.head.documentId }.map { document ->
            TrashPurgePhotoScope(document.head, document.nodeId, media.getValue(document.head.documentId),
                document.revisions.map { it.revisionId to it.snapshotDigest })
        },
        cut.trashEntries.filter { it.photoId !in affectedIds && it.originalNodeId in nodeIds }.sortedBy { it.photoId },
        cut.nodes.filter { it.id in contextIds }.sortedBy { it.id },
        cut.organizationTrash.filter { it.rootId in contextIds }.sortedBy { it.rootId },
    )
}
