package cz.craftplan.app

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class ImportedCopyHistoryCodecTest {
    private fun id() = UUID.randomUUID().toString()

    private fun evidence(): ImportedCopyHistoryEvidence {
        val pins = List(3) {
            PhotoCopySourcePin(DocumentHead(id(), id(), id(), id()), id())
        }.sortedBy { it.head.documentId }
        val intent = OrganizationPhotoCopyIntent(UUID.randomUUID(), id(), pins)
        val links = pins.map { PhotoCopyOrigin(id(), it.head.documentId, requireNotNull(it.head.revisionId)) }
        val archiveOp = BackupCopyOperation(intent, PhotoCopyReceipt(intent.operationId, sha256(byteArrayOf(3)),
            intent.destination, links), setOf(links[0].targetId))
        val mapping = listOf(
            ImportedBackupCopyLink(links[0].targetId, null, null, null),
            ImportedBackupCopyLink(links[1].targetId, id(), id(), id()),
            ImportedBackupCopyLink(links[2].targetId, id(), id(), null),
        )
        return ImportedCopyHistoryEvidence(UUID.randomUUID(), id(), id(), sha256(byteArrayOf(4)),
            listOf(ImportedBackupCopyAudit(archiveOp, id(), mapping)), setOf(checkNotNull(mapping[2].localTargetId)))
    }

    private fun decode(bytes: ByteArray, evidence: ImportedCopyHistoryEvidence) =
        ImportedCopyHistoryCodec.decode(bytes, evidence.importOperation, evidence.archiveSha256)

    @Test
    fun roundTripDistinguishesLiveSourceRetiredAndLocallyRetiredTargets() {
        val before = evidence()
        val encoded = ImportedCopyHistoryCodec.encode(before)
        val after = decode(encoded, before)
        assertEquals(before, after)
        assertArrayEquals(encoded, ImportedCopyHistoryCodec.encode(after))
        val audit = after.audit.single()
        assertNull(audit.links[0].localTargetId)
        assertTrue(audit.links[0].archiveTargetId in audit.archiveOperation.retiredTargetIds)
        assertTrue(audit.links[1].localTargetId !in after.locallyRetiredTargets)
        assertTrue(audit.links[2].localTargetId in after.locallyRetiredTargets)
        assertNull(audit.links[2].localSourceRevisionId)
        assertThrows(IllegalArgumentException::class.java) { OrganizationPhotoCopyIntentCodec.decode(encoded) }
    }

    @Test
    fun refusesOtherImportsDamagedPayloadAndTruncation() {
        val evidence = evidence()
        val encoded = ImportedCopyHistoryCodec.encode(evidence)
        assertThrows(InvalidPortableBackup::class.java) { decode(encoded, evidence.copy(importOperation = UUID.randomUUID())) }
        assertThrows(InvalidPortableBackup::class.java) { decode(encoded, evidence.copy(archiveSha256 = sha256(byteArrayOf(6)))) }
        val changed = encoded.copyOf().apply { this[24] = (this[24].toInt() xor 1).toByte() }
        assertThrows(InvalidPortableBackup::class.java) { decode(changed, evidence) }
        assertThrows(InvalidPortableBackup::class.java) { decode(encoded.copyOf(encoded.size - 1), evidence) }
        assertThrows(InvalidPortableBackup::class.java) { decode(ByteArray(4 * 1024 * 1024 + 1), evidence) }
    }

    @Test
    fun refusesUnknownFormatAndOversizedCountEvenWithMatchingChecksum() {
        val evidence = evidence()
        val encoded = ImportedCopyHistoryCodec.encode(evidence)
        fun resign(change: (ByteBuffer) -> Unit): ByteArray {
            val payload = encoded.copyOf(encoded.size - 32)
            change(ByteBuffer.wrap(payload))
            return payload + MessageDigest.getInstance("SHA-256").digest(payload)
        }
        assertThrows(InvalidPortableBackup::class.java) { decode(resign { it.putInt(4, -1) }, evidence) }
        val countOffset = 8 + 16 * 3 + 2 + 64
        assertThrows(InvalidPortableBackup::class.java) {
            decode(resign { it.putInt(countOffset, Int.MAX_VALUE) }, evidence)
        }
    }

    @Test
    fun rejectsAliasShuffledOriginsAndRetiringAnUnrelatedLocalPhoto() {
        val evidence = evidence()
        val item = evidence.audit.single()
        fun withLiveLink(link: ImportedBackupCopyLink): ImportedCopyHistoryEvidence =
            evidence.copy(audit = listOf(item.copy(links = listOf(item.links[0], link, item.links[2]))))
        val archiveIdUsedAsLocal = withLiveLink(item.links[1].copy(localTargetId = item.links[0].archiveTargetId))
        val reusedLocal = withLiveLink(item.links[1].copy(localSourceId = item.links[2].localTargetId))
        val orphanedRevision = withLiveLink(item.links[1].copy(localSourceId = null))
        val shuffled = evidence.copy(audit = listOf(item.copy(links = item.links.reversed())))
        val unrelatedRetirement = evidence.copy(locallyRetiredTargets = setOf(id()))
        for (invalid in listOf(archiveIdUsedAsLocal, reusedLocal, orphanedRevision, shuffled, unrelatedRetirement)) {
            assertThrows(InvalidPortableBackup::class.java) { ImportedCopyHistoryCodec.encode(invalid) }
        }
    }
}
