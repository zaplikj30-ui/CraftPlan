package cz.craftplan.app

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PortableBackupTrashSelectionTest {
    @get:Rule val folder = TemporaryFolder()

    private val bytes = byteArrayOf(1, 2, 3, 4)
    private fun id() = UUID.randomUUID().toString()

    private fun photo(placement: String? = null): BackupDocument {
        val photo = StoredPhoto.synthetic.copy(id = PhotoId(id()), mediaId = UUID.randomUUID(),
            size = bytes.size, sha256 = sha256(bytes))
        val generation = id()
        val oldest = id()
        val newest = id()
        val dimension = PhotoDimension(UUID.randomUUID(), photo.id, PhotoAnchor(.1f, .2f),
            PhotoAnchor(.9f, .8f), note = "Přesné", labelT = .3f).withManualLength("1/3 in")
        val first = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, photo))
        val second = SnapshotCodec.encode(DocumentSnapshot(listOf(dimension), false, photo))
        return BackupDocument(DocumentHead(photo.id.name, generation, newest, oldest), placement, listOf(
            DocumentRevision(newest, photo.id.name, generation, oldest, id(), 2, sha256(second), second),
            DocumentRevision(oldest, photo.id.name, generation, null, id(), 1, sha256(first), first),
        ))
    }

    private fun copyReceipt(destination: String, pairs: List<Pair<BackupDocument, BackupDocument>>): BackupCopyOperation {
        val ordered = pairs.sortedBy { it.first.head.documentId }
        val op = UUID.randomUUID()
        val intent = OrganizationPhotoCopyIntent(op, destination, ordered.map { (source, _) ->
            PhotoCopySourcePin(source.head, source.nodeId)
        })
        return BackupCopyOperation(intent, PhotoCopyReceipt(op, "2".repeat(64), destination, ordered.map { (source, target) ->
            PhotoCopyOrigin(target.head.documentId, source.head.documentId, requireNotNull(source.head.revisionId))
        }))
    }

    private fun fixture(documents: List<BackupDocument>, copyOperations: List<BackupCopyOperation> = emptyList(),
        trashEntries: List<PhotoTrashEntry> = emptyList()): BackupCut =
        BackupCut(id(), id(), emptyList(), documents, copyOperations, trashEntries)

    private fun trash(document: BackupDocument, recovered: Boolean = false) =
        PhotoTrashEntry(document.head.documentId, id(), id(), 1, restoredToRecovery = recovered)

    @Test
    fun includeKeepsIdenticalCutAndExcludeKeepsRecoveredPhotosAndExactWork() {
        val active = photo()
        val discarded = photo()
        val recovered = photo()
        val recoveredEntry = trash(recovered, recovered = true)
        val original = fixture(listOf(active, discarded, recovered),
            trashEntries = listOf(trash(discarded), recoveredEntry))
        assertSame(original, selectPortableBackupTrash(original, includeTrash = true))
        val selected = selectPortableBackupTrash(original, includeTrash = false)
        assertEquals(listOf(active, recovered), selected.documents)
        assertEquals(listOf(recoveredEntry), selected.trashEntries)
        assertEquals(original.backupId, selected.backupId)
        assertEquals(original.snapshotCutId, selected.snapshotCutId)
        assertEquals(3, original.documents.size)

        val archive = folder.newFile()
        val emitted = mutableListOf<String>()
        PortableBackupArchive.write(archive, selected) { emitted += it.id.name; bytes }
        val roundTrip = PortableBackupArchive.read(archive)
        assertEquals(listOf(active.head.documentId, recovered.head.documentId), emitted)
        assertEquals(listOf(active.head, recovered.head), roundTrip.documents.map { it.head })
        for ((expected, actual) in selected.documents.zip(roundTrip.documents)) {
            for ((stored, imported) in expected.revisions.zip(actual.revisions)) {
                assertEquals(stored.revisionId, imported.revisionId)
                assertArrayEquals(stored.snapshot, imported.snapshot)
            }
        }
        assertEquals(listOf(recoveredEntry), roundTrip.trashEntries)
        assertFalse(roundTrip.includesTrash)
    }

    @Test
    fun legacyScopeZeroWithEmptyTrashRestoresAsIncluded() {
        val original = fixture(listOf(photo()))
        val archive = folder.newFile()
        PortableBackupArchive.write(archive, original) { bytes }
        ZipFile(archive).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("craftplan-backup.bin")).readBytes()
            assertEquals(0, manifest[scopeOffset(manifest)].toInt())
        }
        val restored = PortableBackupArchive.read(archive)
        assertTrue(restored.includesTrash)
        assertTrue(restored.trashEntries.isEmpty())
    }

    @Test
    fun explicitExclusionSurvivesRestoreEvenIfNothingWasInTrash() {
        val original = fixture(listOf(photo()))
        val selected = selectPortableBackupTrash(original, includeTrash = false)
        val archive = folder.newFile()
        PortableBackupArchive.write(archive, selected) { bytes }
        val restored = PortableBackupArchive.read(archive)
        assertFalse(restored.includesTrash)
        assertEquals(original.documents.map { it.head }, restored.documents.map { it.head })
        assertTrue(restored.trashEntries.isEmpty())
    }

    @Test
    fun changingScopeWithoutChangingDigestIsRejected() {
        val archive = folder.newFile()
        PortableBackupArchive.write(archive, fixture(listOf(photo()))) { bytes }
        val modified = rewriteScope(archive, 1, updateDigest = false)
        assertEquals("Manifest digest differs", assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.read(modified)
        }.message)
    }

    @Test
    fun unknownScopeIsRejectedEvenWithCorrectDigest() {
        val archive = folder.newFile()
        PortableBackupArchive.write(archive, fixture(listOf(photo()))) { bytes }
        val modified = rewriteScope(archive, 2, updateDigest = true)
        assertEquals("Unsupported backup scope", assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.read(modified)
        }.message)
    }

    @Test
    fun excludedScopeRejectsRealTrashOnBothWriteAndRead() {
        val discarded = photo()
        val full = fixture(listOf(discarded), trashEntries = listOf(trash(discarded)))
        val archive = folder.newFile()
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.write(archive, full.copy(includesTrash = false)) { bytes }
        }
        PortableBackupArchive.write(archive, full) { bytes }
        val modified = rewriteScope(archive, 1, updateDigest = true)
        assertEquals("Excluded trash is present in backup", assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.read(modified)
        }.message)
    }

    private fun scopeOffset(manifest: ByteArray): Int = ByteArrayInputStream(manifest).let { bytes ->
        DataInputStream(bytes).use { stream ->
            stream.readInt()
            stream.readInt()
            stream.readInt()
            stream.readUTF()
            stream.readUTF()
            manifest.size - bytes.available()
        }
    }

    private fun rewriteScope(source: File, scope: Int, updateDigest: Boolean): File =
        folder.newFile().also { rewritten ->
            ZipFile(source).use { input ->
                val manifest = input.getInputStream(input.getEntry("craftplan-backup.bin")).readBytes()
                manifest[scopeOffset(manifest)] = scope.toByte()
                ZipOutputStream(rewritten.outputStream()).use { output ->
                    input.entries().asSequence().forEach { oldEntry ->
                        val payload = when {
                            oldEntry.name == "craftplan-backup.bin" -> manifest
                            oldEntry.name == "craftplan-backup.sha256" && updateDigest ->
                                sha256(manifest).toByteArray(Charsets.US_ASCII)
                            else -> input.getInputStream(oldEntry).use { it.readBytes() }
                        }
                        val entry = ZipEntry(oldEntry.name).apply {
                            method = ZipEntry.STORED
                            size = payload.size.toLong()
                            compressedSize = size
                            crc = CRC32().apply { update(payload) }.value
                        }
                        output.putNextEntry(entry)
                        output.write(payload)
                        output.closeEntry()
                    }
                }
            }
        }

    @Test
    fun rejectsRemovalOfSourceOfAnIncludedCopyEvenThoughArchiveCanRepresentAbsentHistoricalSources() {
        val source = photo()
        val activeTarget = photo()
        val operation = copyReceipt(id(), listOf(source to activeTarget))
        val original = fixture(listOf(source, activeTarget), listOf(operation), listOf(trash(source)))
        assertThrows(BackupTrashSelectionConflict::class.java) {
            selectPortableBackupTrash(original, includeTrash = false)
        }
        assertEquals(listOf(operation), original.copyOperations)
    }

    @Test
    fun rejectsPartialRemovalOfTargetsFromOneAtomicCopyReceipt() {
        val first = photo()
        val second = photo()
        val trashedTarget = photo()
        val activeTarget = photo()
        val receipt = copyReceipt(id(), listOf(first to trashedTarget, second to activeTarget))
        val original = fixture(listOf(first, second, trashedTarget, activeTarget), listOf(receipt), listOf(trash(trashedTarget)))
        assertThrows(BackupTrashSelectionConflict::class.java) {
            selectPortableBackupTrash(original, includeTrash = false)
        }
    }

    @Test
    fun dropsOnlyWholeReceiptsWithNoRetainedTargetsAndPreservesOtherReceipts() {
        val source = photo()
        val removed = photo()
        val retained = photo()
        val omittedReceipt = copyReceipt(id(), listOf(source to removed))
        val includedReceipt = copyReceipt(id(), listOf(source to retained))
        val original = fixture(listOf(source, removed, retained), listOf(omittedReceipt, includedReceipt), listOf(trash(removed)))
        val selected = selectPortableBackupTrash(original, includeTrash = false)
        assertEquals(listOf(source, retained), selected.documents)
        assertEquals(listOf(includedReceipt), selected.copyOperations)
        assertTrue(selected.trashEntries.isEmpty())
        PortableBackupArchive.verifyManifest(selected)
    }

    @Test
    fun malformedOmittedDataIsNotSilentlyHidden() {
        val omitted = photo()
        val malformed = omitted.copy(revisions = emptyList())
        val original = fixture(listOf(malformed), trashEntries = listOf(trash(omitted)))
        assertThrows(InvalidPortableBackup::class.java) {
            selectPortableBackupTrash(original, includeTrash = false)
        }
    }
}
