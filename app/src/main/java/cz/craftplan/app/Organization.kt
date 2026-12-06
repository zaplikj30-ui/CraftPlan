package cz.craftplan.app

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Upsert
import java.util.UUID

internal enum class OrganizationKind(val code: Int) {
    CUSTOMER(1), JOB(2), FOLDER(3);

    fun allowsParent(parent: OrganizationKind?): Boolean = when (this) {
        CUSTOMER -> parent == null
        JOB -> parent == CUSTOMER
        FOLDER -> parent == JOB || parent == FOLDER
    }
}

@Entity(
    tableName = "organization_node",
    foreignKeys = [ForeignKey(entity = OrganizationNode::class, parentColumns = ["id"], childColumns = ["parentId"])],
    indices = [Index("parentId")],
)
internal data class OrganizationNode(
    @PrimaryKey val id: String,
    val parentId: String?,
    val kindCode: Int,
    val name: String?,
    val address: String?,
    val note: String?,
    val createdAt: Long,
) {
    val kind get() = OrganizationKind.entries.single { it.code == kindCode }
}

/** Both transfers may target the already-supported customer-level unassigned placement. */
internal fun OrganizationNode.acceptsPhotoTransfer(): Boolean = when (kind) {
    OrganizationKind.CUSTOMER -> parentId == null
    OrganizationKind.JOB, OrganizationKind.FOLDER -> true
}

// Written before the source is handed to another app or staged. The first
// durable document publication makes it visible, not this reservation.
@Entity(
    tableName = "photo_placement",
    foreignKeys = [ForeignKey(entity = OrganizationNode::class, parentColumns = ["id"], childColumns = ["nodeId"])],
    indices = [Index("nodeId")],
)
internal data class PhotoPlacement(@PrimaryKey val photoId: String, val nodeId: String)

@Dao
internal interface OrganizationDao {
    @Query("SELECT * FROM organization_node ORDER BY createdAt, id")
    suspend fun nodes(): List<OrganizationNode>

    @Query("SELECT * FROM organization_node WHERE id = :id")
    suspend fun node(id: String): OrganizationNode?

    @Query("SELECT EXISTS(SELECT 1 FROM trash_node_retirement WHERE nodeId = :id)")
    suspend fun isRetiredNode(id: String): Boolean

    @Insert
    suspend fun insertNode(node: OrganizationNode)

    @Query("UPDATE organization_node SET name = :name, address = :address, note = :note WHERE id = :id")
    suspend fun updateDetails(id: String, name: String?, address: String?, note: String?): Int

    @Insert
    suspend fun insertPlacement(placement: PhotoPlacement)

    @Upsert
    suspend fun upsertPlacement(placement: PhotoPlacement)

    @Query("DELETE FROM photo_placement WHERE photoId = :photoId")
    suspend fun deletePlacement(photoId: String): Int

    @Query("SELECT nodeId FROM photo_placement WHERE photoId = :photoId")
    suspend fun placement(photoId: String): String?

    @Query("""SELECT p.* FROM photo_placement p
        INNER JOIN document_head d ON d.documentId = p.photoId AND d.revisionId IS NOT NULL""")
    suspend fun publishedPlacements(): List<PhotoPlacement>

    @Query("""SELECT p.* FROM photo_placement p
        LEFT JOIN document_head d ON d.documentId = p.photoId
        WHERE d.revisionId IS NULL""")
    suspend fun pendingPlacements(): List<PhotoPlacement>
}

internal class OrganizationStore(
    private val dao: OrganizationDao,
    private val transactions: DocumentTransactions,
    private val photoTrash: PhotoTrashDao? = null,
    private val treeTrash: OrganizationTreeTrashDao? = null,
    private val confirmDirectory: () -> Unit = {},
) {
    suspend fun nodes(): List<OrganizationNode> = transactions.read {
        val all = dao.nodes()
        val hidden = treeTrash.hiddenNodesInTransaction(dao, all)
        all.filterNot { it.id in hidden }
    }

    suspend fun hiddenNodesInTransaction(): Set<String> = treeTrash.hiddenNodesInTransaction(dao)

    suspend fun hidesPhotoInTransaction(id: PhotoId): Boolean =
        dao.placement(id.name)?.let { it in hiddenNodesInTransaction() } == true

    private suspend fun requireActive(vararg ids: String?) {
        val hidden = hiddenNodesInTransaction()
        if (ids.any { it in hidden }) throw OrganizationTreeTrashConflict()
    }

    suspend fun create(
        id: String, kind: OrganizationKind, parentId: String?,
        name: String, address: String, note: String,
    ): OrganizationNode = transactions.write {
        insertNode(id, kind, parentId, name, address, note)
    }.also { syncOrganization() }

    suspend fun createJobWithCustomer(
        customerId: String, customer: List<String>, jobId: String, name: String, address: String, note: String,
    ): Pair<OrganizationNode, OrganizationNode> = transactions.write {
        require(customer.size == 3)
        val owner = insertNode(customerId, OrganizationKind.CUSTOMER, null, customer[0], customer[1], customer[2])
        owner to insertNode(jobId, OrganizationKind.JOB, owner.id, name, address, note)
    }.also { syncOrganization() }

    private suspend fun insertNode(
        id: String, kind: OrganizationKind, parentId: String?, name: String, address: String, note: String,
    ): OrganizationNode {
        require(UUID.fromString(id).toString() == id && id != parentId)
        require(name.length <= 200 && address.length <= 500 && note.length <= 4_000)
        requireActive(id, parentId)
        val parent = parentId?.let { checkNotNull(dao.node(it)) }
        require(kind.allowsParent(parent?.kind))
        val existing = dao.node(id)
        val node = OrganizationNode(id, parentId, kind.code,
            name.trim().takeIf(String::isNotEmpty), address.trim().takeIf(String::isNotEmpty),
            note.trim().takeIf(String::isNotEmpty), existing?.createdAt ?: System.currentTimeMillis())
        if (dao.isRetiredNode(id)) throw OrganizationTreeTrashConflict()
        if (existing == null) dao.insertNode(node) else check(existing == node)
        return node
    }

    /** An in-place change under the same writer as placement and backup.
     * Retry of the same requested values re-confirms rather than writing again. */
    suspend fun editDetails(expected: OrganizationNode, name: String, address: String, note: String): OrganizationNode {
        val saved = transactions.write {
            requireActive(expected.id)
            val current = dao.node(expected.id)
            val requested = planOrganizationDetailsEdit(expected, current, name, address, note)
            if (current != requested &&
                dao.updateDetails(requested.id, requested.name, requested.address, requested.note) != 1
            ) throw OrganizationDetailsConflict()
            requested
        }
        syncOrganization()
        if (transactions.read { dao.node(saved.id) } != saved) throw OrganizationDetailsConflict()
        return saved
    }

    private fun syncOrganization() = storagePhase(StoragePhase.DB_DIRECTORY_SYNC) { confirmDirectory() }

    suspend fun reserve(id: PhotoId, nodeId: String) {
        check(id != PhotoId.SYNTHETIC_WORKBENCH)
        transactions.write {
            check(head(id.documentId) == null && !hasRevisions(id.documentId))
            requireActive(nodeId)
            checkNotNull(dao.node(nodeId))
            dao.insertPlacement(PhotoPlacement(id.name, nodeId))
        }
    }

    /** Change only confirmed photos' placement, in one transaction. Never touches media or revisions. */
    suspend fun moveConfirmedPhotos(expectedSources: Map<PhotoId, String?>, destination: String) {
        require(expectedSources.isNotEmpty())
        transactions.write {
            val hidden = hiddenNodesInTransaction()
            if (destination in hidden) throw OrganizationTreeTrashConflict()
            val node = checkNotNull(dao.node(destination))
            require(node.acceptsPhotoTransfer())
            val actual = expectedSources.keys.associateWith { id ->
                check(id != PhotoId.SYNTHETIC_WORKBENCH && head(id.documentId)?.revisionId != null)
                if (photoTrash?.isTrashed(id.documentId) == true) throw PhotoTrashConflict()
                dao.placement(id.name).also { if (it in hidden) throw OrganizationTreeTrashConflict() }
            }
            planPhotoMove(expectedSources, actual, destination).forEach { id ->
                dao.upsertPlacement(PhotoPlacement(id.name, destination))
                if (photoTrash?.find(id.documentId)?.restoredToRecovery == true) photoTrash.clear(id.documentId)
            }
        }
        // Repeat the barrier even for an idempotent retry after an uncertain ACK.
        syncOrganization()
    }

    suspend fun placement(id: PhotoId): String? = dao.placement(id.name)

    // Called with the same reader transaction as the confirmed ID query.
    suspend fun publishedPlacements(): Map<String, String> =
        dao.publishedPlacements().associate { it.photoId to it.nodeId }
}

internal class OrganizationDetailsConflict : java.io.IOException("Organization details changed before confirmation")

internal fun planOrganizationDetailsEdit(
    expected: OrganizationNode, current: OrganizationNode?, name: String, address: String, note: String,
): OrganizationNode {
    require(expected.kind == OrganizationKind.CUSTOMER || expected.kind == OrganizationKind.JOB)
    require(name.length <= 200 && address.length <= 500 && note.length <= 4_000)
    val requested = expected.copy(
        name = name.trim().takeIf(String::isNotEmpty),
        address = address.trim().takeIf(String::isNotEmpty),
        note = note.trim().takeIf(String::isNotEmpty),
    )
    if (current != expected && current != requested) throw OrganizationDetailsConflict()
    return requested
}

internal fun PhotoList.inOrganization(nodeId: String?): List<PhotoId> {
    val recovered = if (nodeId == null) trashEntries.filter { it.restoredToRecovery }
        .mapTo(hashSetOf()) { it.photoId } else emptySet()
    return confirmed.filter { placements[it.name] == nodeId && it.documentId !in recovered }
}
