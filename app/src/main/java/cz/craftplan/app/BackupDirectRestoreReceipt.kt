package cz.craftplan.app

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query
import java.io.IOException
import java.util.UUID

/** Local UI evidence only. Never serialized as part of a portable backup. */
@Entity(tableName = "backup_direct_restore_receipt")
internal data class BackupDirectRestoreReceipt(
    @PrimaryKey val slot: Int,
    val operationId: String,
    val backupId: String,
    val snapshotCutId: String,
    val photos: Int,
    val includesTrash: Boolean,
    val committed: Int,
) {
    fun validated(): BackupDirectRestoreReceipt {
        if (slot != 1 || committed !in 0..1 || photos !in 0..MAX_BACKUP_DOCUMENTS ||
            !isUuid(operationId) || !isUuid(backupId) || !isUuid(snapshotCutId)) {
            throw BackupDirectRestoreNeedsReview()
        }
        return this
    }

    private fun isUuid(value: String): Boolean =
        runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    companion object {
        fun pending(cut: BackupCut) = BackupDirectRestoreReceipt(
            1, UUID.randomUUID().toString(), cut.backupId, cut.snapshotCutId, cut.documents.size, cut.includesTrash, 0,
        ).validated()
    }
}

internal class BackupDirectRestoreNeedsReview : IOException("The previous direct restore result needs review")

@Dao
internal interface BackupDirectRestoreReceiptDao {
    @Query("SELECT * FROM backup_direct_restore_receipt LIMIT 2")
    suspend fun rows(): List<BackupDirectRestoreReceipt>

    @Insert
    suspend fun reserve(receipt: BackupDirectRestoreReceipt)

    @Query("""UPDATE backup_direct_restore_receipt SET committed = 1
        WHERE slot = 1 AND operationId = :operationId AND backupId = :backupId
          AND snapshotCutId = :cutId AND committed = 0""")
    suspend fun complete(operationId: String, backupId: String, cutId: String): Int

    @Query("""DELETE FROM backup_direct_restore_receipt
        WHERE slot = 1 AND operationId = :operationId AND backupId = :backupId
          AND snapshotCutId = :cutId AND committed = :committed""")
    suspend fun acknowledge(operationId: String, backupId: String, cutId: String, committed: Int): Int
}

internal suspend fun BackupDirectRestoreReceiptDao.validatedSlot(): BackupDirectRestoreReceipt? {
    val entries = rows()
    if (entries.size > 1) throw BackupDirectRestoreNeedsReview()
    return entries.singleOrNull()?.validated()
}
