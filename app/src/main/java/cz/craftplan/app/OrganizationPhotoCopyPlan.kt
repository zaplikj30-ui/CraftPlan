package cz.craftplan.app

import java.util.UUID

/** A write-free plan: copy already-confirmed histories into an existing destination.
 * Publication must still check the same source heads, placements and destination. */
internal data class OrganizationPhotoCopyPlan(
    val destination: String,
    val photos: List<OrganizationPhotoCopy>,
)

internal data class OrganizationPhotoCopy(
    val source: BackupDocument,
    val sourcePhoto: StoredPhoto,
    val target: BackupDocument,
    val targetPhoto: StoredPhoto,
)

internal fun planOrganizationPhotoCopy(
    sources: List<BackupDocument>,
    destination: OrganizationNode,
): OrganizationPhotoCopyPlan {
    require(sources.isNotEmpty())
    require(destination.kind == OrganizationKind.JOB || destination.kind == OrganizationKind.FOLDER)
    require(UUID.fromString(destination.id).toString() == destination.id)
    require(sources.none { it.head.documentId == PhotoId.SYNTHETIC_WORKBENCH.documentId })

    // The existing archive remapper already validates all heads and produces disjoint
    // media, revision, operation and dimension identities. This operation creates no
    // customers or folders and keeps the selected existing destination unchanged.
    val snapshot = BackupCut(UUID.randomUUID().toString(), UUID.randomUUID().toString(), emptyList(),
        sources.map { it.copy(nodeId = null) })
    val remapped = planPortableBackupCopy(snapshot)
    val copies = sources.zip(remapped.remapped.documents).map { (source, target) ->
        val before = SnapshotCodec.decode(source.revisions.first().snapshot).photo
        val after = remapped.photosBySourceMediaId.getValue(before.mediaId)
        check(target.head.documentId == after.id.documentId)
        OrganizationPhotoCopy(source, before, target.copy(nodeId = destination.id), after)
    }
    return OrganizationPhotoCopyPlan(destination.id, copies)
}
