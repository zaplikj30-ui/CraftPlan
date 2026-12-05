package cz.craftplan.app

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import java.util.UUID

/** An explicit reversible move of one root. Descendants keep their identities,
 * parent links, media and revisions; separately trashed nodes have their own markers. */
@Entity(
    tableName = "organization_tree_trash",
    foreignKeys = [
        ForeignKey(entity = OrganizationNode::class, parentColumns = ["id"], childColumns = ["rootId"]),
        ForeignKey(entity = OrganizationNode::class, parentColumns = ["id"], childColumns = ["originalParentId"]),
    ],
    indices = [Index("originalParentId"), Index(value = ["token"], unique = true)],
)
internal data class OrganizationTrashMarker(
    @PrimaryKey val rootId: String,
    val originalParentId: String,
    val token: String,
    val trashedAt: Long,
)

internal class InvalidOrganizationTrash(message: String) : IllegalArgumentException(message)

internal class OrganizationTrashTree private constructor(
    private val byRoot: Map<String, OrganizationTrashMarker>,
    /** Maps every hidden node to the nearest explicit marker, including itself. */
    private val nearest: Map<String, String>,
    private val nodes: Map<String, OrganizationNode>,
) {
    val hiddenIds: Set<String> get() = nearest.keys.toSet()

    fun closestTrashedRoot(nodeId: String): String? = nearest[nodeId]

    /** Restore at the original parent only if the confirmed token is current
     * and no ancestor still hides the root. The caller must rerun validation
     * under its write transaction; this method mutates nothing. */
    fun markersAfterRestore(rootId: String, token: String): List<OrganizationTrashMarker> {
        val marker = byRoot[rootId] ?: invalid("Organization root is not in Trash")
        if (marker.token != token) invalid("Stale organization Trash token")
        val parent = nodes[rootId]?.parentId ?: invalid("Organization root is missing its parent")
        if (parent != marker.originalParentId || nearest.containsKey(parent)) {
            invalid("Original parent is not active")
        }
        return byRoot.values.filterNot { it.rootId == rootId }
    }

    companion object {
        internal fun build(nodes: List<OrganizationNode>, markers: List<OrganizationTrashMarker>): OrganizationTrashTree {
            val byId = nodes.associateBy(OrganizationNode::id)
            if (byId.size != nodes.size) invalid("Repeated organization ID")
            val byRoot = markers.associateBy(OrganizationTrashMarker::rootId)
            if (byRoot.size != markers.size || markers.map { it.token }.toSet().size != markers.size) {
                invalid("Repeated organization Trash root or token")
            }
            for (marker in markers) {
                val root = byId[marker.rootId] ?: invalid("Unknown organization Trash root")
                val kind = OrganizationKind.entries.firstOrNull { it.code == root.kindCode }
                if (kind !in setOf(OrganizationKind.JOB, OrganizationKind.FOLDER) ||
                    root.parentId != marker.originalParentId || marker.trashedAt < 0 ||
                    !canonicalUuid(marker.token)) invalid("Invalid organization Trash marker")
            }

            val children = nodes.groupBy(OrganizationNode::parentId)
            val queue = ArrayDeque<Pair<OrganizationNode, String?>>()
            children[null].orEmpty().forEach { queue.add(it to null) }
            val nearest = mutableMapOf<String, String>()
            var visited = 0
            while (queue.isNotEmpty()) {
                val (node, ancestor) = queue.removeFirst()
                val kind = OrganizationKind.entries.firstOrNull { it.code == node.kindCode }
                val parentKind = node.parentId?.let { id ->
                    OrganizationKind.entries.firstOrNull { it.code == byId.getValue(id).kindCode }
                }
                if (kind == null || !kind.allowsParent(parentKind)) invalid("Invalid organization hierarchy")
                visited++
                val closest = byRoot[node.id]?.rootId ?: ancestor
                if (closest != null) nearest[node.id] = closest
                children[node.id].orEmpty().forEach { queue.add(it to closest) }
            }
            // Every node has one parent, so disconnected nodes imply a cycle
            // or missing parent. Never treat an unreachable node as active.
            if (visited != nodes.size) invalid("Unreachable organization node")
            return OrganizationTrashTree(byRoot.toMap(), nearest.toMap(), byId.toMap())
        }

        private fun canonicalUuid(text: String): Boolean =
            text.length == 36 && runCatching { UUID.fromString(text).toString() == text }.getOrDefault(false)

        private fun invalid(message: String): Nothing = throw InvalidOrganizationTrash(message)
    }
}
