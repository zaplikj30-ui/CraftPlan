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

/**
 * A separate local record, written with the reservation and replaced inside
 * the exact Room transaction that publishes the restored work. This is
 * consistency evidence, not authentication against a database writer.
 */
@Entity(tableName = "backup_direct_restore_evidence")
internal data class BackupDirectRestoreEvidence(
    @PrimaryKey val slot: Int,
    val fingerprint: String,
) {
    companion object {
        fun from(receipt: BackupDirectRestoreReceipt): BackupDirectRestoreEvidence {
            val r = receipt.validated()
            // Canonical UUIDs and decimal fields cannot contain the separator.
            val payload = listOf("craftplan.direct-restore.v1", r.slot, r.operationId, r.backupId,
                r.snapshotCutId, r.photos, if (r.includesTrash) 1 else 0, r.committed)
                .joinToString("|").encodeToByteArray()
            return BackupDirectRestoreEvidence(r.slot, sha256(payload))
        }
    }
}

internal class BackupDirectRestoreNeedsReview : IOException("The previous direct restore result needs review")

@Dao
internal interface BackupDirectRestoreReceiptDao {
    @Query("SELECT * FROM backup_direct_restore_receipt LIMIT 2")
    suspend fun rows(): List<BackupDirectRestoreReceipt>

    @Insert
    suspend fun reserve(receipt: BackupDirectRestoreReceipt)

    @Query("SELECT * FROM backup_direct_restore_evidence LIMIT 2")
    suspend fun evidenceRows(): List<BackupDirectRestoreEvidence>

    @Insert
    suspend fun insertEvidence(evidence: BackupDirectRestoreEvidence)

    @Query("""UPDATE backup_direct_restore_evidence SET fingerprint = :replacement
        WHERE slot = 1 AND fingerprint = :expected""")
    suspend fun replaceEvidence(expected: String, replacement: String): Int

    @Query("DELETE FROM backup_direct_restore_evidence WHERE slot = 1 AND fingerprint = :expected")
    suspend fun deleteEvidence(expected: String): Int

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
    return validatedDirectRestoreSlot(rows(), evidenceRows())
}

internal fun validatedDirectRestoreSlot(
    receipts: List<BackupDirectRestoreReceipt>,
    evidence: List<BackupDirectRestoreEvidence>,
): BackupDirectRestoreReceipt? {
    if (receipts.isEmpty() && evidence.isEmpty()) return null
    val receipt = receipts.singleOrNull()?.validated() ?: throw BackupDirectRestoreNeedsReview()
    if (evidence.singleOrNull() != BackupDirectRestoreEvidence.from(receipt)) {
        throw BackupDirectRestoreNeedsReview()
    }
    return receipt
}
