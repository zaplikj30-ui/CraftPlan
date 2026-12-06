package cz.craftplan.app

import java.util.UUID

/** Small write-free intent intended for the persistent operation reservation.
 * A resumed request must still match these original committed heads and placements. */
internal data class PhotoCopySourcePin(val head: DocumentHead, val placement: String?)

internal data class OrganizationPhotoCopyIntent(
    val operationId: UUID,
    val destination: String,
    val sources: List<PhotoCopySourcePin>,
)

internal data class OrganizationPhotoCopyPlan(
    val intent: OrganizationPhotoCopyIntent,
    val photos: List<OrganizationPhotoCopy>,
) {
    val destination: String get() = intent.destination
}

internal data class OrganizationPhotoCopy(
    val source: BackupDocument,
    val sourcePhoto: StoredPhoto,
    val target: BackupDocument,
    val targetPhoto: StoredPhoto,
)

internal fun OrganizationNode.acceptsPhotoCopies(): Boolean = when (kind) {
    OrganizationKind.CUSTOMER -> parentId == null
    OrganizationKind.JOB, OrganizationKind.FOLDER -> true
}

internal fun planOrganizationPhotoCopy(
    sources: List<BackupDocument>,
    destination: OrganizationNode,
    operationId: UUID = UUID.randomUUID(),
): OrganizationPhotoCopyPlan = planOrganizationPhotoCopy(
    OrganizationPhotoCopyIntent(operationId, destination.id, sources.sourcePins()), sources, destination,
)

internal fun planOrganizationPhotoCopy(
    intent: OrganizationPhotoCopyIntent,
    sources: List<BackupDocument>,
    destination: OrganizationNode,
): OrganizationPhotoCopyPlan {
    require(destination.acceptsPhotoCopies())
    if (intent.destination != destination.id) throw PhotoCopyConflict()
    return reconstructOrganizationPhotoCopy(intent, sources)
}

/** Rebuild exact identities from pinned history, without needing a live destination.
 * This only constructs a plan; publication must still verify the current destination. */
internal fun reconstructOrganizationPhotoCopy(
    intent: OrganizationPhotoCopyIntent,
    sources: List<BackupDocument>,
): OrganizationPhotoCopyPlan {
    require(sources.isNotEmpty())
    require(UUID.fromString(intent.destination).toString() == intent.destination)
    require(sources.none { it.head.documentId == PhotoId.SYNTHETIC_WORKBENCH.documentId })
    if (intent.sources != sources.sourcePins()) throw PhotoCopyConflict()

    // A caller reconstructs this only from the persisted intent and matching
    // immutable revisions. Order is canonical so select order cannot mint
    // different targets. These UUIDs are names, not an authentication mechanism.
    val sorted = sources.sortedBy { it.head.documentId }
    val namespace = buildString {
        append("CraftPlan/organization-photo-copy-identity/1/").append(intent.operationId)
        append('/').append(intent.destination)
        for ((head, placement) in intent.sources) {
            append('/').append(head.documentId).append('/').append(head.storageGeneration)
            append('/').append(checkNotNull(head.revisionId))
            append('/').append(head.previousRevisionId.orEmpty()).append('/').append(placement.orEmpty())
        }
    }
    var sequence = 0
    fun nextId() = UUID.nameUUIDFromBytes(("$namespace/${sequence++}").toByteArray(Charsets.UTF_8))

    // The existing archive remapper validates all heads and produces disjoint
    // media, revision, operation and dimension identities. This operation creates
    // no customers or folders and keeps the selected destination unchanged.
    val snapshot = BackupCut(nextId().toString(), nextId().toString(), emptyList(),
        sorted.map { it.copy(nodeId = null) })
    val remapped = planPortableBackupCopy(snapshot, ::nextId)
    val copies = sorted.zip(remapped.remapped.documents).associate { (source, target) ->
        val before = SnapshotCodec.decode(source.revisions.first().snapshot).photo
        val after = remapped.photosBySourceMediaId.getValue(before.mediaId)
        check(target.head.documentId == after.id.documentId)
        source.head.documentId to OrganizationPhotoCopy(source, before, target.copy(nodeId = intent.destination), after)
    }
    return OrganizationPhotoCopyPlan(intent, sources.map { copies.getValue(it.head.documentId) })
}

private fun List<BackupDocument>.sourcePins(): List<PhotoCopySourcePin> =
    sortedBy { it.head.documentId }.map { PhotoCopySourcePin(it.head, it.nodeId) }
