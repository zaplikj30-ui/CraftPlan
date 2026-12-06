package cz.craftplan.app

/** Reject stale batches before doing any work; an identical completed operation can be verified again. */
internal fun planPhotoMove(
    expected: Map<PhotoId, String?>, actual: Map<PhotoId, String?>, destination: String,
): Set<PhotoId> {
    require(expected.isNotEmpty() && expected.keys == actual.keys)
    if (actual.values.all { it == destination }) return emptySet()
    if (actual != expected) throw DocumentConflict()
    return actual.filterValues { it != destination }.keys
}

internal fun toggleVisiblePhotoSelection(
    selected: Set<PhotoId>, photo: PhotoId, eligible: Set<PhotoId>,
): Set<PhotoId> {
    val valid = selected.intersect(eligible)
    if (photo !in eligible) return valid
    return if (photo in valid) valid - photo else valid + photo
}

/** Root-to-leaf paths distinguish same-named folders; incomplete/cyclic paths are not offered. */
internal fun moveDestinationPaths(
    nodes: List<OrganizationNode>, includeCustomers: Boolean = false,
): List<List<OrganizationNode>> {
    val byId = nodes.associateBy { it.id }
    return nodes.mapNotNull { target ->
        if (!includeCustomers && target.kind == OrganizationKind.CUSTOMER) return@mapNotNull null
        val path = mutableListOf(target)
        val seen = hashSetOf(target.id)
        var child = target
        while (true) {
            val parentId = child.parentId ?: break
            if (!seen.add(parentId)) return@mapNotNull null
            val parent = byId[parentId] ?: return@mapNotNull null
            if (!child.kind.allowsParent(parent.kind)) return@mapNotNull null
            path += parent
            child = parent
        }
        if (child.kind != OrganizationKind.CUSTOMER) return@mapNotNull null
        path.asReversed()
    }
}

internal enum class OrganizationDestinationAvailability { LOADING, FAILED, EMPTY, AVAILABLE }

internal fun organizationDestinationAvailability(
    nodes: List<OrganizationNode>?, loadFailed: Boolean, paths: List<List<OrganizationNode>>,
): OrganizationDestinationAvailability = when {
    paths.isNotEmpty() -> OrganizationDestinationAvailability.AVAILABLE
    loadFailed -> OrganizationDestinationAvailability.FAILED
    nodes == null -> OrganizationDestinationAvailability.LOADING
    else -> OrganizationDestinationAvailability.EMPTY
}
