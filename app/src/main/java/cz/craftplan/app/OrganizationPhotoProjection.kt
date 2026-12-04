package cz.craftplan.app

/** Which confirmed photos appear in this screen; independent of tile layout and selection. */
internal sealed interface OrganizationPhotoScope {
    data object All : OrganizationPhotoScope
    data object None : OrganizationPhotoScope
    data object Recovered : OrganizationPhotoScope
    data class At(val nodeId: String?) : OrganizationPhotoScope
}

internal data class OrganizationPhotoProjection(
    val visible: List<PhotoId>,
    val eligible: Set<PhotoId>,
) {
    fun retainSelection(previous: Set<PhotoId>): Set<PhotoId> = previous.intersect(eligible)
}

internal fun PhotoList.projectOrganizationPhotos(scope: OrganizationPhotoScope): OrganizationPhotoProjection {
    val visible = when (scope) {
        OrganizationPhotoScope.All -> confirmed
        OrganizationPhotoScope.None -> emptyList()
        OrganizationPhotoScope.Recovered -> {
            val ids = trashEntries.filter { it.restoredToRecovery }.mapTo(hashSetOf()) { it.photoId }
            confirmed.filter { it.documentId in ids }
        }
        is OrganizationPhotoScope.At -> inOrganization(scope.nodeId)
    }
    val recovering = confirmedWithRecoverySources.toHashSet()
    val eligible = visible.filterTo(linkedSetOf()) { it !in recovering }
    return OrganizationPhotoProjection(visible, eligible)
}
