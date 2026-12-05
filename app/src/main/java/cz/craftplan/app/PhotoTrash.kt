package cz.craftplan.app

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Upsert
import java.io.IOException
import java.util.UUID

/** An overlay on a confirmed document, never a second media copy. The old
 * destination isn't a foreign key: a missing folder is a supported case. */
@Entity(
    tableName = "photo_trash",
    foreignKeys = [ForeignKey(entity = DocumentHead::class, parentColumns = ["documentId"], childColumns = ["photoId"])],
)
internal data class PhotoTrashEntry(
    @PrimaryKey val photoId: String,
    val originalNodeId: String?,
    val token: String,
    val trashedAt: Long,
    val restoredToRecovery: Boolean = false,
)

internal data class PhotoTrashLocation(val nodeId: String?, val recovery: PhotoTrashEntry? = null)
internal data class PhotoTrashRestore(val nodeId: String?, val recovery: PhotoTrashEntry? = null)
internal class PhotoTrashConflict : IOException("Trash request or photo placement changed")

@Dao
internal interface PhotoTrashDao {
    @Query("SELECT * FROM photo_trash ORDER BY trashedAt DESC, photoId")
    suspend fun all(): List<PhotoTrashEntry>

    @Query("SELECT * FROM photo_trash WHERE photoId = :id")
    suspend fun find(id: String): PhotoTrashEntry?

    @Query("SELECT EXISTS(SELECT 1 FROM photo_trash WHERE photoId = :id AND restoredToRecovery = 0)")
    suspend fun isTrashed(id: String): Boolean

    @Upsert
    suspend fun save(entry: PhotoTrashEntry)

    @Query("DELETE FROM photo_trash WHERE photoId = :id")
    suspend fun clear(id: String): Int
}

internal fun planPhotoTrash(
    photo: PhotoId,
    expected: PhotoTrashLocation,
    actualPlacement: String?,
    actual: PhotoTrashEntry?,
    token: UUID,
    now: Long,
): PhotoTrashEntry {
    require(photo != PhotoId.SYNTHETIC_WORKBENCH && now >= 0)
    val recovery = expected.recovery
    require(recovery == null || recovery.photoId == photo.documentId &&
        recovery.restoredToRecovery && recovery.originalNodeId != null && expected.nodeId == null)
    val entry = PhotoTrashEntry(photo.documentId, recovery?.originalNodeId ?: expected.nodeId, token.toString(), now)
    if (actual == entry && actualPlacement == null) return entry
    if (actualPlacement != expected.nodeId || actual != recovery) throw PhotoTrashConflict()
    return entry
}

internal fun planPhotoTrashRestore(
    entry: PhotoTrashEntry,
    actualPlacement: String?,
    actual: PhotoTrashEntry?,
    originalExists: Boolean,
): PhotoTrashRestore {
    require(!entry.restoredToRecovery)
    if (actual == entry && actualPlacement == null) {
        return if (entry.originalNodeId != null && !originalExists) {
            PhotoTrashRestore(null, entry.copy(restoredToRecovery = true))
        } else PhotoTrashRestore(entry.originalNodeId)
    }
    // A repeat may verify the exact already-restored placement but must not
    // write over a new placement, or consume a later trash operation.
    if (actual == null && actualPlacement == entry.originalNodeId) return PhotoTrashRestore(actualPlacement)
    if (actualPlacement == null && actual == entry.copy(restoredToRecovery = true)) {
        return PhotoTrashRestore(null, actual)
    }
    throw PhotoTrashConflict()
}

/** Reversible organization changes only. No path in this store writes or unlinks media. */
internal class PhotoTrashStore(
    private val transactions: DocumentTransactions,
    private val organization: OrganizationDao,
    private val journal: PhotoTrashDao,
    private val copies: PhotoCopyDao,
    private val treeTrash: OrganizationTreeTrashDao? = null,
    private val syncDatabaseDirectory: () -> Unit,
) {
    suspend fun entries(): List<PhotoTrashEntry> = transactions.read { journal.all() }

    suspend fun trash(
        expected: Map<PhotoId, PhotoTrashLocation>,
        token: UUID,
        now: Long,
    ): List<PhotoTrashEntry> {
        require(expected.size in 1..MAX_BACKUP_DOCUMENTS)
        val rows = transactions.write {
            if (copies.hasPending() || treeTrash?.hasToken(token.toString()) == true) throw PhotoTrashConflict()
            val hidden = treeTrash.hiddenNodesInTransaction(organization)
            val changes = expected.map { (id, location) ->
                val key = id.documentId
                if (head(key)?.revisionId == null) throw PhotoTrashConflict()
                val original = journal.find(key)
                val placement = organization.placement(key)
                if (placement in hidden) throw PhotoTrashConflict()
                val planned = planPhotoTrash(id, location, placement, original, token, now)
                planned to (planned != original)
            }
            for ((entry, changed) in changes) if (changed) {
                organization.deletePlacement(entry.photoId)
                journal.save(entry)
            }
            changes.map { it.first }
        }
        syncDatabaseDirectory()
        transactions.read {
            if (rows.any { journal.find(it.photoId) != it || organization.placement(it.photoId) != null }) {
                throw PhotoTrashConflict()
            }
        }
        return rows
    }

    /** Return a count of the selected photos that needed the explicit recovery section. */
    suspend fun restore(expected: List<PhotoTrashEntry>): Int {
        require(expected.size in 1..MAX_BACKUP_DOCUMENTS && expected.map { it.photoId }.toSet().size == expected.size)
        val results = transactions.write {
            if (copies.hasPending()) throw PhotoTrashConflict()
            val hidden = treeTrash.hiddenNodesInTransaction(organization)
            val changes = expected.map { row ->
                val id = row.photoId
                if (id == SYNTHETIC_DOCUMENT_ID || head(id)?.revisionId == null) throw PhotoTrashConflict()
                val original = journal.find(id)
                val placement = organization.placement(id)
                val next = planPhotoTrashRestore(row, placement, original,
                    row.originalNodeId?.let { it !in hidden && organization.node(it) != null } == true)
                Triple(id, next, original == row)
            }
            for ((id, next, changed) in changes) if (changed) {
                if (next.recovery != null) journal.save(next.recovery)
                else {
                    next.nodeId?.let { organization.insertPlacement(PhotoPlacement(id, it)) }
                    if (journal.clear(id) != 1) throw PhotoTrashConflict()
                }
            }
            changes.associate { (id, result, _) -> id to result }
        }
        syncDatabaseDirectory()
        transactions.read {
            if (results.any { (id, result) ->
                journal.find(id) != result.recovery || organization.placement(id) != result.nodeId
            }) throw PhotoTrashConflict()
        }
        return results.values.count { it.recovery != null }
    }
}
