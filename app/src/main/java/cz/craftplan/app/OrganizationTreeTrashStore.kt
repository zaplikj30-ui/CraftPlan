package cz.craftplan.app

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.PrimaryKey
import androidx.room3.Insert
import androidx.room3.Query
import java.io.IOException
import java.util.UUID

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
    suspend fun entries(): List<OrganizationTrashMarker> = transactions.read { markers.all() }

    suspend fun hiddenNodes(): Set<String> = transactions.read {
        OrganizationTrashTree.build(organization.nodes(), markers.all()).hiddenIds
    }

    suspend fun put(expectedRoot: OrganizationNode, token: UUID, now: Long): OrganizationTrashMarker {
        val expectedParent = expectedRoot.parentId ?: throw OrganizationTreeTrashConflict()
        val marker = OrganizationTrashMarker(expectedRoot.id, expectedParent, token.toString(), now)
        transactions.write {
            if (organization.node(expectedRoot.id) != expectedRoot || now < 0 ||
                expectedRoot.kind !in setOf(OrganizationKind.JOB, OrganizationKind.FOLDER)) {
                throw OrganizationTreeTrashConflict()
            }
            val nodes = organization.nodes()
            val existing = markers.all()
            val current = existing.firstOrNull { it.rootId == marker.rootId }
            val before = OrganizationTrashTree.build(nodes, existing)
            if (current == marker) return@write // Repeat after an uncertain ACK.
            if (current != null || before.closestTrashedRoot(marker.rootId) != null ||
                markers.hasToken(marker.token) || photoTrash.all().any { it.token == marker.token }) {
                throw OrganizationTreeTrashConflict()
            }
            if (copies.hasPending() || !noRecoverableDrafts()) throw OrganizationTreeTrashConflict()
            val after = OrganizationTrashTree.build(nodes, existing + marker).hiddenIds
            if (organization.pendingPlacements().any { it.nodeId in after }) throw OrganizationTreeTrashConflict()
            markers.insert(marker)
        }
        syncDatabaseDirectory()
        transactions.read {
            if (markers.marker(marker.rootId) != marker) throw OrganizationTreeTrashConflict()
        }
        return marker
    }

    /** Repeating a confirmed token only acknowledges the earlier operation.
     * Always refresh the current view separately: the root may have gone to Trash again. */
    suspend fun restore(expected: OrganizationTrashMarker) {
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
