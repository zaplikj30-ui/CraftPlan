package cz.craftplan.app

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

class PortableBackupArchiveTest {
    @get:Rule val folder = TemporaryFolder()

    private val sample = byteArrayOf(1, 2, 3, 4)
    private fun id() = UUID.randomUUID().toString()

    private fun cut(): BackupCut {
        val customer = OrganizationNode(id(), null, OrganizationKind.CUSTOMER.code, "Cvičný", null, null, 1)
        val job = OrganizationNode(id(), customer.id, OrganizationKind.JOB.code, "Zakázka", null, null, 2)
        val folder = OrganizationNode(id(), job.id, OrganizationKind.FOLDER.code, "Složka", null, null, 3)
        return BackupCut(id(), id(), listOf(folder, customer, job), listOf(document(null), document(folder.id)))
    }

    private fun document(nodeId: String?): BackupDocument {
        val photo = StoredPhoto.synthetic.copy(id = PhotoId(id()), mediaId = UUID.randomUUID(),
            size = sample.size, sha256 = sha256(sample))
        val generation = id()
        val old = id()
        val current = id()
        val dimension = PhotoDimension(UUID.randomUUID(), photo.id, PhotoAnchor(.1f, .2f), PhotoAnchor(.9f, .8f),
            note = "Přesné", labelT = .3f).withManualLength("1/3 in")
        val firstSnapshot = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, photo))
        val nextSnapshot = SnapshotCodec.encode(DocumentSnapshot(listOf(dimension), false, photo))
        return BackupDocument(DocumentHead(photo.id.name, generation, current, old), nodeId, listOf(
            DocumentRevision(current, photo.id.name, generation, old, id(), 2, sha256(nextSnapshot), nextSnapshot),
            DocumentRevision(old, photo.id.name, generation, null, id(), 1, sha256(firstSnapshot), firstSnapshot),
        ))
    }

    @Test
    fun roundTripRetainsActualMediaAndEveryRevision() {
        val cut = cut()
        val file = folder.newFile()
        PortableBackupArchive.write(file, cut) { sample }
        val media = mutableMapOf<PhotoId, ByteArray>()
        val restored = PortableBackupArchive.read(file) { photo, bytes -> media[photo.id] = bytes }
        assertEquals(cut.backupId, restored.backupId)
        assertEquals(cut.snapshotCutId, restored.snapshotCutId)
        assertEquals(cut.nodes, restored.nodes)
        assertEquals(cut.documents.map { it.head to it.nodeId }, restored.documents.map { it.head to it.nodeId })
        for ((expected, actual) in cut.documents.zip(restored.documents)) {
            for ((before, after) in expected.revisions.zip(actual.revisions)) {
                assertEquals(before.copy(snapshot = after.snapshot), after)
                assertArrayEquals(before.snapshot, after.snapshot)
                assertEquals(SnapshotCodec.decode(before.snapshot), SnapshotCodec.decode(after.snapshot))
            }
            assertArrayEquals(sample, media.getValue(PhotoId(expected.head.documentId)))
        }
    }

    @Test
    fun copyPlanUsesDisjointIdentitiesAndKeepsExactMeasurementsAndMedia() {
        val original = cut()
        val plan = planPortableBackupCopy(original)
        assertNotEquals(original.backupId, plan.remapped.backupId)
        assertNotEquals(original.snapshotCutId, plan.remapped.snapshotCutId)
        val allOldNodes = original.nodes.map { it.id }.toSet()
        assertTrue(plan.remapped.nodes.none { it.id in allOldNodes })
        val newByName = plan.remapped.nodes.associateBy { it.name }
        assertEquals(newByName.getValue("Zakázka").id, newByName.getValue("Složka").parentId)
        assertEquals(newByName.getValue("Cvičný").id, newByName.getValue("Zakázka").parentId)
        assertEquals(listOf(null, newByName.getValue("Složka").id), plan.remapped.documents.map { it.nodeId })
        for ((old, copied) in original.documents.zip(plan.remapped.documents)) {
            assertNotEquals(old.head.documentId, copied.head.documentId)
            assertNotEquals(old.head.storageGeneration, copied.head.storageGeneration)
            assertTrue(old.revisions.map { it.revisionId }.intersect(copied.revisions.map { it.revisionId }.toSet()).isEmpty())
            for ((before, after) in old.revisions.zip(copied.revisions)) {
                assertNotEquals(before.saveOperationId, after.saveOperationId)
                assertEquals(before.editGeneration, after.editGeneration)
                val oldSnapshot = SnapshotCodec.decode(before.snapshot)
                val newSnapshot = SnapshotCodec.decode(after.snapshot)
                assertEquals(plan.photosBySourceMediaId.getValue(oldSnapshot.photo.mediaId), newSnapshot.photo)
                assertNotEquals(oldSnapshot.photo.mediaId, newSnapshot.photo.mediaId)
                assertEquals(oldSnapshot.photo.sha256, newSnapshot.photo.sha256)
                assertEquals(oldSnapshot.showNotes, newSnapshot.showNotes)
                for ((a, b) in oldSnapshot.dimensions.zip(newSnapshot.dimensions)) {
                    assertNotEquals(a.id, b.id)
                    assertEquals(a.copy(id = b.id, photoId = b.photoId), b)
                    assertEquals(newSnapshot.photo.id, b.photoId)
                }
            }
        }
    }

    @Test
    fun consumesLegacyArchiveAndRoundTripsCompletedCopyProvenanceOnlyInVersionTwo() {
        val original = cut()
        val legacy = folder.newFile()
        PortableBackupArchive.write(legacy, original) { sample }
        assertEquals(1, formatVersion(legacy))
        assertTrue(PortableBackupArchive.read(legacy) { _, _ -> }.copyOperations.isEmpty())

        val destination = original.nodes.single { it.kind == OrganizationKind.FOLDER }
        val plan = planOrganizationPhotoCopy(original.documents, destination)
        val links = plan.photos.map { copy ->
            PhotoCopyOrigin(copy.target.head.documentId, copy.source.head.documentId,
                checkNotNull(copy.source.head.revisionId))
        }.sortedBy { it.sourceId }
        val receipt = PhotoCopyReceipt(plan.intent.operationId, sha256(sample), destination.id, links)
        val upgraded = original.copy(documents = original.documents + plan.photos.map { it.target },
            copyOperations = listOf(BackupCopyOperation(plan.intent, receipt)))
        val file = folder.newFile()
        PortableBackupArchive.write(file, upgraded) { sample }
        assertEquals(2, formatVersion(file))
        val media = mutableMapOf<PhotoId, ByteArray>()
        val restored = PortableBackupArchive.read(file) { photo, bytes -> media[photo.id] = bytes }
        assertEquals(upgraded.copyOperations, restored.copyOperations)
        assertEquals(upgraded.documents.map { it.head }, restored.documents.map { it.head })
        assertEquals(4, media.size)
        media.values.forEach { assertArrayEquals(sample, it) }

        val selfReference = links.first().copy(targetId = links.first().sourceId)
        val forged = upgraded.copy(copyOperations = listOf(BackupCopyOperation(plan.intent,
            receipt.copy(origins = listOf(selfReference, links.last())))))
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.write(folder.newFile(), forged) { sample }
        }
        val missingTarget = upgraded.copy(documents = original.documents)
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.write(folder.newFile(), missingTarget) { sample }
        }
    }

    private fun formatVersion(file: File): Int = ZipFile(file).use { zip ->
        java.io.DataInputStream(zip.getInputStream(zip.getEntry("craftplan-backup.bin"))).use { input ->
            assertEquals(0x4350424B, input.readInt())
            input.readInt()
        }
    }

    @Test
    fun twoPhotosCannotShareTheSameDimensionIdentity() {
        val cut = cut()
        val shared = SnapshotCodec.decode(cut.documents.first().revisions.first().snapshot).dimensions.single().id
        val second = cut.documents.last()
        val head = second.revisions.first()
        val decoded = SnapshotCodec.decode(head.snapshot)
        val changed = SnapshotCodec.encode(decoded.copy(dimensions = listOf(decoded.dimensions.single().copy(id = shared))))
        val forged = second.copy(revisions = listOf(head.copy(snapshot = changed, snapshotDigest = sha256(changed))) +
            second.revisions.drop(1))
        val file = folder.newFile()
        val exception = assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.write(file, cut.copy(documents = listOf(cut.documents.first(), forged))) { sample }
        }
        assertEquals("Shared dimension ID", exception.message)
        assertEquals(0L, file.length())
    }

    @Test
    fun replacedMediaWithValidZipCrcStillFailsDeclaredDigest() {
        val file = folder.newFile()
        PortableBackupArchive.write(file, cut()) { sample }
        var changed = false
        val forged = rezip(file) { name, bytes ->
            if (!changed && name.startsWith("media/")) {
                changed = true
                bytes.copyOf().apply { this[0] = 9 }
            } else bytes
        }
        assertTrue(changed)
        assertThrows(InvalidPortableBackup::class.java) { PortableBackupArchive.read(forged) }
    }

    @Test
    fun incompleteExtraAndUnsupportedArchiveDataIsRejectedBeforeStaging() {
        val file = folder.newFile()
        PortableBackupArchive.write(file, cut()) { sample }
        val bytes = file.readBytes()
        val truncated = folder.newFile().also { it.writeBytes(bytes.copyOf(bytes.size - 1)) }
        val extra = rezip(file, extra = true) { _, payload -> payload }
        val compressed = rezip(file, stored = false) { _, payload -> payload }
        val badManifest = rezip(file) { name, payload ->
            if (name == "craftplan-backup.bin") payload.copyOf().apply { this[0] = 0 } else payload
        }
        for (invalid in listOf(truncated, extra, compressed, badManifest)) {
            var staged = false
            assertThrows(InvalidPortableBackup::class.java) {
                PortableBackupArchive.read(invalid) { _, _ -> staged = true }
            }
            assertFalse(staged)
        }
    }

    @Test
    fun damagedGraphAndBrokenPreviousLinkAreNotExportable() {
        val base = cut()
        val saved = base.documents.last()
        val file = folder.newFile()
        val variants = listOf(
            base.copy(documents = base.documents + saved),
            base.copy(documents = listOf(saved.copy(nodeId = id()))),
            base.copy(documents = listOf(saved.copy(revisions = saved.revisions.take(1)))),
            base.copy(nodes = base.nodes.map { if (it.kind == OrganizationKind.FOLDER) it.copy(parentId = it.id) else it }),
        )
        for (broken in variants) {
            assertThrows(InvalidPortableBackup::class.java) { PortableBackupArchive.write(file, broken) { sample } }
            assertEquals(0L, file.length())
        }
    }

    private fun rezip(file: File, extra: Boolean = false, stored: Boolean = true,
        change: (String, ByteArray) -> ByteArray,
    ): File = folder.newFile().also { output ->
        ZipFile(file).use { source ->
            ZipOutputStream(output.outputStream()).use { target ->
                fun writeEntry(name: String, bytes: ByteArray) {
                    val entry = ZipEntry(name)
                    if (stored) {
                        entry.method = ZipEntry.STORED
                        entry.size = bytes.size.toLong()
                        entry.compressedSize = entry.size
                        entry.crc = CRC32().apply { update(bytes) }.value
                    }
                    target.putNextEntry(entry); target.write(bytes); target.closeEntry()
                }
                for (entry in source.entries().asSequence()) {
                    writeEntry(entry.name, change(entry.name, source.getInputStream(entry).use { it.readBytes() }))
                }
                if (extra) writeEntry("unexpected.txt", byteArrayOf(1))
            }
        }
    }
}
