package cz.craftplan.app

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import javax.imageio.ImageIO
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Separate local disk QA. Never allocate large files during the regular test suite. */
class PortableBackupWideDiskQa {
    @Test
    fun writesAndReadsRealArchivesBeyondTwoAndFourGiB() {
        val configured = System.getenv("CRAFTPLAN_WIDE_BACKUP_QA_DIR")
        assumeTrue("Set an isolated disposable host directory to enable multi-GiB disk QA", !configured.isNullOrBlank())
        val workspace = Path.of(checkNotNull(configured)).toRealPath()
        val gib = 1024L * 1024 * 1024
        require(Files.isDirectory(workspace) && Files.getFileStore(workspace).usableSpace >= 8 * gib) {
            "Wide backup QA requires a disposable workspace with at least 8 GiB free"
        }
        val scratch = Files.createTempDirectory(workspace, "craftplan-wide-qa-")
        val mediaWidth = 3072
        val media = syntheticJpeg(mediaWidth)
        val hash = sha256(media)
        try {
            for ((gibBoundary, expectZip64) in listOf(2L to false, 4L to true)) {
                val boundary = gibBoundary * gib
                // A couple more entries ensure wide central offsets as well as an archive above 4 GiB.
                val count = (boundary / media.size).toInt() + 2
                require(count <= MAX_BACKUP_DOCUMENTS && count.toLong() * media.size < 5 * gib)
                val fixture = fixture(count, mediaWidth, media.size, hash)
                val output = Files.createFile(scratch.resolve("archive-$gibBoundary.zip")).toFile()
                try {
                    var requested = 0
                    PortableBackupArchive.writeZip64Candidate(output, fixture) {
                        requested++
                        media
                    }
                    assertEquals(count, requested)
                    assertTrue(output.length() > boundary && output.length() <= PortableBackupArchivePolicy.ZIP64_CANDIDATE.maxBytes)
                    RandomAccessFile(output, "r").use { file ->
                        file.seek(file.length() - 42)
                        assertEquals(expectZip64, file.readInt() == 0x504b0607)
                    }
                    var staged = 0
                    assertThrows(InvalidPortableBackup::class.java) {
                        PortableBackupArchive.read(output) { _, _ -> staged++ }
                    }
                    assertEquals(0, staged)
                    val seen = hashSetOf<String>()
                    val read = PortableBackupArchive.readZip64Candidate(output) { photo, bytes ->
                        assertEquals(media.size, bytes.size)
                        assertEquals(hash, sha256(bytes))
                        assertTrue(seen.add(photo.id.name))
                    }
                    assertEquals(fixture.snapshotCutId, read.snapshotCutId)
                    assertEquals(fixture.documents.map { it.head.documentId }.toSet(), seen)
                    val expected = fixture.documents.associateBy { it.head.documentId }
                    read.documents.forEach { actual ->
                        val original = expected.getValue(actual.head.documentId)
                        assertEquals(original.head, actual.head)
                        assertArrayEquals(original.revisions.single().snapshot, actual.revisions.single().snapshot)
                    }
                    println("CRAFTPLAN_WIDE_DISK_QA boundaryGiB=$gibBoundary size=${output.length()} photos=$count zip64=$expectZip64")
                } finally {
                    Files.deleteIfExists(output.toPath())
                }
            }
        } finally {
            Files.delete(scratch)
        }
    }

    private fun fixture(count: Int, edge: Int, size: Int, hash: String): BackupCut {
        fun id() = UUID.randomUUID().toString()
        val documents = List(count) {
            val photo = StoredPhoto.synthetic.copy(id = PhotoId(id()), mediaId = UUID.randomUUID(),
                size = size, sha256 = hash, width = edge, height = edge, anchorMapVersion = 2)
            val dim = PhotoDimension(UUID.randomUUID(), photo.id, PhotoAnchor(.1f, .2f),
                PhotoAnchor(.9f, .8f), note = "Izolované široké QA", labelT = .3f).withManualLength("1/3 in")
            val snapshot = SnapshotCodec.encode(DocumentSnapshot(listOf(dim), false, photo))
            val generation = id()
            val rev = id()
            BackupDocument(DocumentHead(photo.id.name, generation, rev, null), null,
                listOf(DocumentRevision(rev, photo.id.name, generation, null, id(), 1, sha256(snapshot), snapshot)))
        }
        return BackupCut(id(), id(), emptyList(), documents)
    }

    private fun syntheticJpeg(edge: Int): ByteArray {
        val image = BufferedImage(edge, edge, BufferedImage.TYPE_INT_RGB)
        val random = java.util.Random(417)
        val row = IntArray(edge)
        repeat(edge) { y ->
            for (x in row.indices) row[x] = random.nextInt(0x1000000)
            image.setRGB(0, y, edge, 1, row, 0, edge)
        }
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val buffer = ByteArrayOutputStream()
        try {
            ImageIO.createImageOutputStream(buffer).use { output ->
                writer.output = output
                val params = writer.defaultWriteParam
                params.compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
                params.compressionQuality = .95f
                writer.write(null, javax.imageio.IIOImage(image, null, null), params)
            }
        } finally {
            writer.dispose()
            image.flush()
        }
        return buffer.toByteArray().also { require(it.size in (4 * 1024 * 1024)..MAX_PHOTO_BYTES) }
    }
}
