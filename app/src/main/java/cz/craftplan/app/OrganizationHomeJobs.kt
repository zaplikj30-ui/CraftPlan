package cz.craftplan.app

internal data class HomeJobCard(
    val job: OrganizationNode,
    val customer: OrganizationNode,
    val folderCount: Int,
    val photoCount: Int,
)

/** Recent active jobs only. Counts include nested folders and confirmed photos, never customer-level unassigned work. */
internal fun projectHomeJobs(nodes: List<OrganizationNode>, photos: PhotoList): List<HomeJobCard> {
    val index = nodes.associateBy { it.id }
    val previews = nodes.asSequence().filter { it.kind == OrganizationKind.JOB }
        .mapNotNull { job -> index[job.parentId]?.takeIf {
            it.kind == OrganizationKind.CUSTOMER && it.parentId == null
        }?.let { customer -> job to customer } }
        .sortedWith(compareByDescending<Pair<OrganizationNode, OrganizationNode>> { it.first.createdAt }
            .thenBy { it.first.id })
        .take(3).toList()
    if (previews.isEmpty()) return emptyList()
    val shown = previews.mapTo(hashSetOf()) { it.first.id }
    val ownerByNode = mutableMapOf<String, String?>()
    fun jobFor(nodeId: String): String? {
        var current = nodeId
        val visited = linkedSetOf<String>()
        while (current !in ownerByNode) {
            if (!visited.add(current)) break
            val node = index[current]
            if (node?.kind != OrganizationKind.FOLDER) {
                ownerByNode[current] = current.takeIf { it in shown }
                break
            }
            current = node.parentId ?: break
        }
        val owner = ownerByNode[current]
        visited.forEach { ownerByNode[it] = owner }
        return owner
    }
    val folders = nodes.asSequence().filter { it.kind == OrganizationKind.FOLDER }
        .mapNotNull { jobFor(it.id) }.groupingBy { it }.eachCount()
    val photoCounts = photos.confirmed.asSequence().mapNotNull { photos.placements[it.name] }
        .mapNotNull(::jobFor).groupingBy { it }.eachCount()
    return previews.map { (job, customer) ->
        HomeJobCard(job, customer, folders[job.id] ?: 0, photoCounts[job.id] ?: 0)
    }
}

internal fun filterOrganizationCustomers(nodes: List<OrganizationNode>, query: String): List<OrganizationNode> {
    val search = query.trim()
    return nodes.filter { it.kind == OrganizationKind.CUSTOMER && it.parentId == null &&
        (search.isEmpty() || it.name?.contains(search, ignoreCase = true) == true) }
}
