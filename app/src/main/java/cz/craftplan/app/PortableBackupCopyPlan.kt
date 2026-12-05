package cz.craftplan.app

import java.util.UUID

/** An in-memory plan only, without permission to replace or publish anything.
 * Keyed by the original media identity so exact bytes can be reused from staging. */
internal data class PortableBackupCopyPlan(
    val remapped: BackupCut,
    val photosBySourceMediaId: Map<UUID, StoredPhoto>,
)

internal enum class UnsupportedBackupCopyReason { COPY_PROVENANCE, ORGANIZATION_TRASH }

internal class UnsupportedBackupCopy(val reason: UnsupportedBackupCopyReason) :
    java.io.IOException("The backup cannot be safely imported as a copy: ${reason.name}")

internal fun requireSupportedBackupCopyHistory(source: BackupCut, allowOrganizationTrash: Boolean = false) {
    // A completed copy fingerprint commits the original source and target snapshots.
    // The full historical inputs are not required to be in the archive. Without
    // a defined representation for remapped provenance, never drop or forge it.
    if (source.copyOperations.isNotEmpty()) {
        throw UnsupportedBackupCopy(UnsupportedBackupCopyReason.COPY_PROVENANCE)
    }
    // Appending a V4 cut before the writer can persist organization markers
    // would silently reactivate the whole subtree.
    if (!allowOrganizationTrash && source.organizationTrash.isNotEmpty()) {
        throw UnsupportedBackupCopy(UnsupportedBackupCopyReason.ORGANIZATION_TRASH)
    }
}

internal fun planPortableBackupCopy(
    source: BackupCut,
    nextIdentity: () -> UUID = UUID::randomUUID,
    checkpoint: () -> Unit = {},
    allowOrganizationTrash: Boolean = false,
): PortableBackupCopyPlan {
    requireSupportedBackupCopyHistory(source, allowOrganizationTrash)
    return planPortableBackupCopyContent(source, nextIdentity, checkpoint).content
}

/** Not an executable copy receipt. The source receipt is retained verbatim
 * and its historical namespace never grants a local replay or deletion. */
internal data class ImportedBackupCopyLink(
    val archiveTargetId: String,
    val localTargetId: String?,
    val localSourceId: String?,
    val localSourceRevisionId: String?,
)

internal data class ImportedBackupCopyAudit(
    val archiveOperation: BackupCopyOperation,
    val localDestinationId: String?,
    val links: List<ImportedBackupCopyLink>,
)

internal data class PortableBackupHistoryImportPlan(
    val archiveId: String,
    val archiveCutId: String,
    val archiveSha256: String,
    val content: PortableBackupCopyPlan,
    val audit: List<ImportedBackupCopyAudit>,
)

/** Unwired in-memory prototype. The ordinary copy path still fails closed.
 * Future publication must persist both halves atomically and round-trip audit
 * separately on export, never feed it into a local copy or Trash DAO. */
internal fun planPortableBackupHistoryImport(
    source: BackupCut,
    archiveSha256: String,
    nextIdentity: () -> UUID = UUID::randomUUID,
    checkpoint: () -> Unit = {},
): PortableBackupHistoryImportPlan {
    if (archiveSha256.length != 64 || archiveSha256.any { it !in "0123456789abcdef" } ||
        source.copyOperations.isEmpty()) throw InvalidPortableBackup("Missing source backup history")
    val planned = planPortableBackupCopyContent(source, nextIdentity, checkpoint)
    val archivedRevisions = source.documents.flatMap { it.revisions }.associateBy { it.revisionId }
    val audit = source.copyOperations.map { operation ->
        val pins = operation.intent.sources.associateBy { it.head.documentId }
        val original = operation.copy(intent = operation.intent.copy(sources = operation.intent.sources.toList()),
            receipt = operation.receipt.copy(origins = operation.receipt.origins.toList()),
            retiredTargetIds = operation.retiredTargetIds.toSet())
        ImportedBackupCopyAudit(original, planned.nodes[operation.intent.destination],
            operation.receipt.origins.map { origin ->
                checkpoint()
                val pin = pins.getValue(origin.sourceId).head
                archivedRevisions[origin.sourceRevision]?.let { revision ->
                    if (revision.documentId != pin.documentId ||
                        revision.storageGeneration != pin.storageGeneration ||
                        revision.previousRevisionId != pin.previousRevisionId) {
                        throw InvalidPortableBackup("Historical copy source revision belongs to another document")
                    }
                }
                val target = if (origin.targetId in operation.retiredTargetIds) null
                    else planned.photos.getValue(origin.targetId)
                ImportedBackupCopyLink(origin.targetId, target, planned.photos[origin.sourceId],
                    planned.revisions[origin.sourceRevision])
            })
    }
    return PortableBackupHistoryImportPlan(source.backupId, source.snapshotCutId, archiveSha256, planned.content, audit)
}

private data class CopyContentMapping(
    val content: PortableBackupCopyPlan,
    val nodes: Map<String, String>,
    val photos: Map<String, String>,
    val revisions: Map<String, String>,
)

private fun planPortableBackupCopyContent(
    source: BackupCut,
    nextIdentity: () -> UUID,
    checkpoint: () -> Unit,
): CopyContentMapping {
    val sourcePhotos = PortableBackupArchive.verifyManifest(source)
    val existingIds = hashSetOf(source.backupId, source.snapshotCutId)
    for (operation in source.copyOperations) {
        checkpoint()
        existingIds += operation.intent.operationId.toString()
        existingIds += operation.intent.destination
        for (pin in operation.intent.sources) {
            checkpoint()
            existingIds += pin.head.documentId
            existingIds += pin.head.storageGeneration
            pin.head.revisionId?.let(existingIds::add)
            pin.head.previousRevisionId?.let(existingIds::add)
            pin.placement?.let(existingIds::add)
        }
        operation.receipt.origins.forEach { existingIds += it.targetId }
    }
    source.nodes.forEach { existingIds += it.id }
    source.organizationTrash.forEach { existingIds += it.token }
    source.trashEntries.forEach {
        existingIds += it.token
        it.originalNodeId?.let(existingIds::add)
    }
    for (photo in sourcePhotos) {
        checkpoint()
        existingIds += photo.id.name
        existingIds += photo.mediaId.toString()
    }
    for (document in source.documents) {
        existingIds += document.head.storageGeneration
        for (row in document.revisions) {
            checkpoint()
            existingIds += row.revisionId
            existingIds += row.saveOperationId
            SnapshotCodec.decode(row.snapshot).dimensions.forEach { existingIds += it.id.toString() }
        }
    }
    fun newId(): String {
        checkpoint()
        repeat(128) {
            val value = nextIdentity().toString()
            if (existingIds.add(value)) return value
        }
        throw InvalidPortableBackup("Unable to allocate a disjoint copy identity")
    }
    val nodeIds = source.nodes.associate { it.id to newId() }
    val newNodes = source.nodes.map { node ->
        node.copy(id = nodeIds.getValue(node.id), parentId = node.parentId?.let(nodeIds::getValue))
    }
    val oldPhotosById = sourcePhotos.associateBy { it.id.name }
    val photoMapping = sourcePhotos.associate { photo ->
        photo.mediaId to photo.copy(id = PhotoId(newId()), mediaId = UUID.fromString(newId()))
    }
    val dimensions = mutableMapOf<UUID, UUID>()
    val revisionMapping = if (source.copyOperations.isEmpty()) null else mutableMapOf<String, String>()
    val documents = source.documents.map { document ->
        val oldHead = document.head
        val oldPhoto = oldPhotosById.getValue(oldHead.documentId)
        val newPhoto = photoMapping.getValue(oldPhoto.mediaId)
        val newStorageGeneration = newId()
        val revisions = document.revisions.associate { it.revisionId to newId() }
        revisionMapping?.putAll(revisions)
        val head = DocumentHead(newPhoto.id.name, newStorageGeneration,
            revisions.getValue(checkNotNull(oldHead.revisionId)), oldHead.previousRevisionId?.let(revisions::getValue))
        val newRevisions = document.revisions.map { row ->
            val snapshot = SnapshotCodec.decode(row.snapshot)
            val snapshotBytes = SnapshotCodec.encode(snapshot.copy(photo = newPhoto,
                dimensions = snapshot.dimensions.map { dimension ->
                    dimension.copy(id = dimensions.getOrPut(dimension.id) { UUID.fromString(newId()) },
                        photoId = newPhoto.id)
                }))
            DocumentRevision(revisions.getValue(row.revisionId), newPhoto.id.name, newStorageGeneration,
                row.previousRevisionId?.let(revisions::getValue), newId(), row.editGeneration,
                sha256(snapshotBytes), snapshotBytes)
        }
        BackupDocument(head, document.nodeId?.let(nodeIds::getValue), newRevisions)
    }
    val newPhotoIds = source.documents.zip(documents).associate { (before, after) ->
        before.head.documentId to after.head.documentId
    }
    val historicalNodeIds = mutableMapOf<String, String>()
    val trashTokens = mutableMapOf<String, String>()
    val trash = source.trashEntries.map { entry ->
        entry.copy(
            photoId = newPhotoIds.getValue(entry.photoId),
            // Preserve a missing location as missing, rather than silently making
            // this photo unassigned or linking it to an unrelated local folder.
            originalNodeId = entry.originalNodeId?.let { original ->
                nodeIds[original] ?: historicalNodeIds.getOrPut(original, ::newId)
            },
            token = trashTokens.getOrPut(entry.token, ::newId),
        )
    }
    val treeTrash = source.organizationTrash.map { marker ->
        marker.copy(rootId = nodeIds.getValue(marker.rootId),
            originalParentId = nodeIds.getValue(marker.originalParentId), token = newId())
    }
    val remapped = BackupCut(newId(), newId(), newNodes, documents, trashEntries = trash,
        includesTrash = source.includesTrash, organizationTrash = treeTrash)
    PortableBackupArchive.verifyManifest(remapped)
    return CopyContentMapping(PortableBackupCopyPlan(remapped, photoMapping), nodeIds, newPhotoIds,
        revisionMapping.orEmpty())
}
