package cz.craftplan.app

import java.util.UUID

/** An in-memory plan only, without permission to replace or publish anything.
 * Keyed by the original media identity so exact bytes can be reused from staging. */
internal data class PortableBackupCopyPlan(
    val remapped: BackupCut,
    val photosBySourceMediaId: Map<UUID, StoredPhoto>,
)

internal fun planPortableBackupCopy(
    source: BackupCut,
    nextIdentity: () -> UUID = UUID::randomUUID,
): PortableBackupCopyPlan {
    // A copy must not silently convert a whole-workspace trash record into an active photo.
    require(source.trashEntries.isEmpty())
    val sourcePhotos = PortableBackupArchive.verifyManifest(source)
    val existingIds = hashSetOf(source.backupId, source.snapshotCutId)
    source.nodes.forEach { existingIds += it.id }
    for (photo in sourcePhotos) {
        existingIds += photo.id.name
        existingIds += photo.mediaId.toString()
    }
    for (document in source.documents) {
        existingIds += document.head.storageGeneration
        for (row in document.revisions) {
            existingIds += row.revisionId
            existingIds += row.saveOperationId
            SnapshotCodec.decode(row.snapshot).dimensions.forEach { existingIds += it.id.toString() }
        }
    }
    fun newId(): String {
        repeat(128) {
            val value = nextIdentity().toString()
            if (existingIds.add(value)) return value
        }
        error("Unable to allocate a disjoint copy identity")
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
    val documents = source.documents.map { document ->
        val oldHead = document.head
        val oldPhoto = oldPhotosById.getValue(oldHead.documentId)
        val newPhoto = photoMapping.getValue(oldPhoto.mediaId)
        val newStorageGeneration = newId()
        val revisions = document.revisions.associate { it.revisionId to newId() }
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
    val remapped = BackupCut(newId(), newId(), newNodes, documents)
    PortableBackupArchive.verifyManifest(remapped)
    return PortableBackupCopyPlan(remapped, photoMapping)
}
