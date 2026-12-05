package cz.craftplan.app

/** Immutable values for a future dialog; this contains no storage paths,
 * addresses, notes, or filesystem handles. Context rows are not targets. */
internal data class TrashPurgeConfirmationDetails(
    val affectedFoldersAndJobs: List<TrashPurgeDisplayNode>,
    val contextNodes: List<TrashPurgeDisplayNode>,
    val affectedPhotos: List<TrashPurgeDisplayPhoto>,
    val separatelyTrashedPhotosStaying: List<TrashPurgeDisplayPhoto>,
    val previouslyRecoveredPhotosStaying: List<TrashPurgeDisplayPhoto>,
)

internal data class TrashPurgeDisplayNode(
    val id: String,
    val parentId: String?,
    val kind: OrganizationKind,
    val name: String?,
    val explicitlySelected: Boolean,
    val contextHasOwnTrashMarker: Boolean = false,
)

internal data class TrashPurgeDisplayPhoto(
    val id: String,
    val originalLocationId: String?,
    val explicitlySelected: Boolean,
)

internal sealed interface TrashPurgeConfirmationPreview {
    data class Refused(val reason: TrashPurgeRefusal) : TrashPurgeConfirmationPreview
    data class Ready(val confirmation: TrashPurgeConfirmation) : TrashPurgeConfirmationPreview
}

/** Read-only, process-local preview. Exact structural equality is sufficient
 * here; no lossy hash or new persisted protocol. An approved writer must
 * repeat the comparison inside its own exclusive transaction. */
internal class TrashPurgeConfirmation private constructor(
    private val workspace: Any,
    private val expected: TrashPurgePreview.Scope,
) {
    fun belongsTo(workspace: Any): Boolean = this.workspace === workspace

    /** NOT permission to delete. Intended for rechecking before user confirmation. */
    fun stillMatches(workspace: Any, current: TrashPurgePreview): Boolean =
        this.workspace === workspace && current == expected

    fun details(): TrashPurgeConfirmationDetails {
        val explicitNodes = expected.selection.branches.mapTo(hashSetOf()) { it.rootId }
        val explicitPhotos = expected.selection.photos.associateBy { it.photoId }
        val markedContext = expected.contextTrashMarkers.mapTo(hashSetOf()) { it.rootId }
        fun display(node: OrganizationNode) = TrashPurgeDisplayNode(
            node.id, node.parentId, node.kind, node.name, node.id in explicitNodes, node.id in markedContext,
        )
        return TrashPurgeConfirmationDetails(
            expected.nodes.map(::display),
            expected.contextNodes.map(::display),
            expected.documents.map {
                val id = it.head.documentId
                val marker = explicitPhotos[id]
                TrashPurgeDisplayPhoto(id, marker?.originalNodeId ?: it.placement, marker != null)
            },
            expected.photosKeepingMissingOriginal.filterNot { it.restoredToRecovery }
                .map { TrashPurgeDisplayPhoto(it.photoId, it.originalNodeId, false) },
            expected.photosKeepingMissingOriginal.filter { it.restoredToRecovery }
                .map { TrashPurgeDisplayPhoto(it.photoId, it.originalNodeId, false) },
        )
    }

    companion object {
        fun fromPreview(workspace: Any, result: TrashPurgePreview): TrashPurgeConfirmationPreview =
            when (result) {
                is TrashPurgePreview.Refused -> TrashPurgeConfirmationPreview.Refused(result.reason)
                is TrashPurgePreview.Scope -> TrashPurgeConfirmationPreview.Ready(TrashPurgeConfirmation(
                    workspace, result.copy(
                        selection = result.selection.copy(photos = result.selection.photos.toList(),
                            branches = result.selection.branches.toList()),
                        nodes = result.nodes.toList(),
                        documents = result.documents.map {
                            it.copy(media = it.media.copy(sourceMetadata = it.media.sourceMetadata.toMap()),
                                revisionDigests = it.revisionDigests.toList())
                        },
                        photosKeepingMissingOriginal = result.photosKeepingMissingOriginal.toList(),
                        contextNodes = result.contextNodes.toList(),
                        contextTrashMarkers = result.contextTrashMarkers.toList(),
                    ),
                ))
            }
    }
}
