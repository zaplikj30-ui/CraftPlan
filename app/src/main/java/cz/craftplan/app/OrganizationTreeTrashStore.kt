package cz.craftplan.app

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.PrimaryKey
import androidx.room3.Insert
import androidx.room3.Query
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Local confirmation of a completed restore. Portable backups carry current state, not UI receipts. */
@Entity(tableName = "organization_tree_trash_restore_receipt")
internal data class OrganizationTrashRestoreReceipt(
    @PrimaryKey val token: String,
    val rootId: String,
    val originalParentId: String,
    val trashedAt: Long,
)

private fun OrganizationTrashMarker.restoreReceipt() =
    OrganizationTrashRestoreReceipt(token, rootId, originalParentId, trashedAt)

@Dao
internal interface OrganizationTreeTrashDao {
    @Query("SELECT * FROM organization_tree_trash ORDER BY trashedAt, rootId")
    suspend fun all(): List<OrganizationTrashMarker>

    @Query("SELECT * FROM organization_tree_trash WHERE rootId = :id")
    suspend fun marker(id: String): OrganizationTrashMarker?

    @Query("""SELECT EXISTS(SELECT 1 FROM organization_tree_trash WHERE token = :token
        UNION ALL SELECT 1 FROM organization_tree_trash_restore_receipt WHERE token = :token)""")
    suspend fun hasToken(token: String): Boolean

    @Insert
    suspend fun insert(marker: OrganizationTrashMarker)

    @Query("SELECT * FROM organization_tree_trash_restore_receipt WHERE token = :token")
    suspend fun restored(token: String): OrganizationTrashRestoreReceipt?

    @Insert
    suspend fun recordRestore(receipt: OrganizationTrashRestoreReceipt)

    @Query("DELETE FROM organization_tree_trash WHERE rootId = :id AND token = :token")
    suspend fun clear(id: String, token: String): Int
}

/** Read under the same transaction as the guarded operation. */
internal suspend fun OrganizationTreeTrashDao?.hiddenNodesInTransaction(
    organization: OrganizationDao, nodes: List<OrganizationNode>? = null,
): Set<String> {
    val markers = this?.all().orEmpty()
    return if (markers.isEmpty()) emptySet()
        else OrganizationTrashTree.build(nodes ?: organization.nodes(), markers).hiddenIds
}

internal class OrganizationTreeTrashConflict : IOException("Organization Trash target changed or has pending work")

internal data class OrganizationTreeTrashItem(
    val marker: OrganizationTrashMarker, val root: OrganizationNode,
    val originalParents: List<OrganizationNode>, val canRestoreHere: Boolean,
    val pathTruncated: Boolean,
)

internal data class OrganizationTreeTrashSnapshot(
    val active: List<OrganizationNode>, val trash: List<OrganizationTreeTrashItem>,
)

/** Isolated storage and readback boundary. This does not expose a production
 * action; before integration, callers of photo/organization mutations and the
 * full backup writer must explicitly handle hidden subtrees. */
internal class OrganizationTreeTrashStore(
    private val transactions: DocumentTransactions,
    private val organization: OrganizationDao,
    private val markers: OrganizationTreeTrashDao,
    private val copies: PhotoCopyDao,
    private val photoTrash: PhotoTrashDao,
    private val noRecoverableDrafts: suspend () -> Boolean,
    private val syncDatabaseDirectory: () -> Unit,
) {
    private val invalidation = MutableStateFlow(0L)
    val changes = invalidation.asStateFlow()

    private suspend fun <T> updateAndInvalidate(block: suspend () -> T): T = try {
        block()
    } finally {
        // A failed acknowledgement may still have followed a commit.
        invalidation.update { it + 1 }
    }

    suspend fun entries(): List<OrganizationTrashMarker> = transactions.read { markers.all() }

    /** Read one coherent graph; keep a hidden parent's independent marker in
     * the central list, but do not offer to restore the child underneath it. */
    suspend fun snapshot(): OrganizationTreeTrashSnapshot = transactions.read {
        val nodes = organization.nodes()
        val byId = nodes.associateBy { it.id }
        val records = markers.all()
        val hidden = if (records.isEmpty()) emptySet() else OrganizationTrashTree.build(nodes, records).hiddenIds
        OrganizationTreeTrashSnapshot(nodes.filterNot { it.id in hidden }, records.map { marker ->
            val root = byId.getValue(marker.rootId)
            val parents = generateSequence(byId.getValue(marker.originalParentId)) { node -> node.parentId?.let(byId::getValue) }
                .take(17).toList()
            // Bound presentation memory even if a restored archive contains a
            // marker at every level of a very deep chain.
            OrganizationTreeTrashItem(marker, root, parents.take(16).asReversed(),
                marker.originalParentId !in hidden, parents.size > 16)
        })
    }

    suspend fun hiddenNodes(): Set<String> = transactions.read {
        OrganizationTrashTree.build(organization.nodes(), markers.all()).hiddenIds
    }

    suspend fun put(expectedRoot: OrganizationNode, token: UUID, now: Long): OrganizationTrashMarker =
        putSiblings(listOf(expectedRoot to token), now).single()

    /** All selected siblings are accepted together or not at all. The caller
     * retains the same per-item tokens through an uncertain acknowledgement. */
    suspend fun putSiblings(
        expected: List<Pair<OrganizationNode, UUID>>, now: Long,
    ): List<OrganizationTrashMarker> = updateAndInvalidate {
        val parent = expected.firstOrNull()?.first?.parentId ?: throw OrganizationTreeTrashConflict()
        if (now < 0 || expected.size > MAX_BACKUP_NODES ||
            expected.map { it.first.id }.toSet().size != expected.size ||
            expected.map { it.second }.toSet().size != expected.size ||
            expected.any { (node, _) ->
                node.parentId != parent || node.kind !in setOf(OrganizationKind.JOB, OrganizationKind.FOLDER)
            }) throw OrganizationTreeTrashConflict()
        val requested = expected.map { (node, token) -> OrganizationTrashMarker(node.id, parent, token.toString(), now) }
        transactions.write {
            val nodes = organization.nodes()
            val byId = nodes.associateBy { it.id }
            if (expected.any { (node, _) -> byId[node.id] != node }) throw OrganizationTreeTrashConflict()
            val existing = markers.all()
            val byRoot = existing.associateBy { it.rootId }
            val exactAlready = requested.count { byRoot[it.rootId] == it }
            if (exactAlready == requested.size) return@write
            // A synchronous commit cannot leave half this exact batch present.
            if (exactAlready != 0 || copies.hasPending() || !noRecoverableDrafts()) throw OrganizationTreeTrashConflict()
            val before = OrganizationTrashTree.build(nodes, existing)
            val photoTokens = photoTrash.all().mapTo(hashSetOf()) { it.token }
            for (record in requested) {
                if (before.closestTrashedRoot(record.rootId) != null || markers.hasToken(record.token) ||
                    record.token in photoTokens) throw OrganizationTreeTrashConflict()
            }
            val after = OrganizationTrashTree.build(nodes, existing + requested).hiddenIds
            if (organization.pendingPlacements().any { it.nodeId in after }) throw OrganizationTreeTrashConflict()
            for (record in requested) markers.insert(record)
        }
        syncDatabaseDirectory()
        transactions.read {
            if (requested.any { markers.marker(it.rootId) != it }) throw OrganizationTreeTrashConflict()
        }
        requested
    }

    /** Repeating a confirmed token only acknowledges the earlier operation.
     * Always refresh the current view separately: the root may have gone to Trash again. */
    suspend fun restore(expected: OrganizationTrashMarker) = updateAndInvalidate {
        val receipt = expected.restoreReceipt()
        transactions.write {
            val prior = markers.restored(receipt.token)
            if (prior != null) {
                if (prior != receipt || markers.marker(expected.rootId)?.token == receipt.token) {
                    throw OrganizationTreeTrashConflict()
                }
                return@write
            }
            if (copies.hasPending() || !noRecoverableDrafts() || markers.marker(expected.rootId) != expected) {
                throw OrganizationTreeTrashConflict()
            }
            val nodes = organization.nodes()
            val current = markers.all()
            val remaining = try {
                OrganizationTrashTree.build(nodes, current).markersAfterRestore(expected.rootId, expected.token)
            } catch (_: InvalidOrganizationTrash) {
                throw OrganizationTreeTrashConflict()
            }
            val formerlyHidden = OrganizationTrashTree.build(nodes, current).hiddenIds
            val stillHidden = OrganizationTrashTree.build(nodes, remaining).hiddenIds
            val reactivated = formerlyHidden - stillHidden
            if (organization.pendingPlacements().any { it.nodeId in reactivated }) throw OrganizationTreeTrashConflict()
            if (markers.clear(expected.rootId, expected.token) != 1) throw OrganizationTreeTrashConflict()
            markers.recordRestore(receipt)
        }
        syncDatabaseDirectory()
        transactions.read {
            if (markers.restored(receipt.token) != receipt || markers.marker(expected.rootId)?.token == receipt.token) {
                throw OrganizationTreeTrashConflict()
            }
        }
    }
}
