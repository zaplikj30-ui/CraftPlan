package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class PortableBackupDirectRestoreReceiptTest {
    private val pending = BackupDirectRestoreReceipt(1, id(), id(), id(), 0, true, 0)
    private val published = pending.copy(committed = 1)

    @Test
    fun onlyACompletePairRepresentsAnOutcomeIncludingMetadataOnly() {
        assertNull(validatedDirectRestoreSlot(emptyList(), emptyList()))
        for (row in listOf(pending, published)) {
            assertEquals(row, validatedDirectRestoreSlot(listOf(row), listOf(BackupDirectRestoreEvidence.from(row))))
        }
    }

    @Test
    fun largeDirectRestoreReceiptIsBoundToExactPhotoCount() {
        val maximum = published.copy(photos = MAX_ZIP64_DOCUMENTS)
        val evidence = BackupDirectRestoreEvidence.from(maximum)
        assertEquals(maximum, validatedDirectRestoreSlot(listOf(maximum), listOf(evidence)))
        reject(listOf(maximum.copy(photos = MAX_ZIP64_DOCUMENTS + 1)), listOf(evidence))
        reject(listOf(maximum.copy(photos = MAX_ZIP64_DOCUMENTS - 1)), listOf(evidence))
    }

    @Test
    fun lostOrUnrelatedEvidenceIsNotAResult() {
        val evidence = BackupDirectRestoreEvidence.from(published)
        reject(listOf(published), emptyList()) // Includes a v16 receipt.
        reject(emptyList(), listOf(evidence))
        reject(listOf(published), listOf(evidence.copy(slot = 2)))
        reject(listOf(published), listOf(evidence.copy(fingerprint = "0".repeat(64))))
        reject(listOf(published), listOf(evidence, evidence.copy(slot = 2)))
        reject(listOf(published, pending), listOf(evidence))
    }

    @Test
    fun anyAlteredFieldOrPhaseRequiresReview() {
        val evidence = BackupDirectRestoreEvidence.from(published)
        for (changed in listOf(pending, published.copy(operationId = id()), published.copy(backupId = id()),
            published.copy(snapshotCutId = id()), published.copy(photos = 1), published.copy(includesTrash = false),
            published.copy(slot = 2))) {
            reject(listOf(changed), listOf(evidence))
        }
        reject(listOf(published), listOf(BackupDirectRestoreEvidence.from(pending)))
    }

    private fun reject(receipts: List<BackupDirectRestoreReceipt>, evidence: List<BackupDirectRestoreEvidence>) {
        assertThrows(BackupDirectRestoreNeedsReview::class.java) {
            validatedDirectRestoreSlot(receipts, evidence)
        }
    }

    private fun id() = UUID.randomUUID().toString()
}
