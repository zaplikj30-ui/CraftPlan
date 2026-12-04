package cz.craftplan.app

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OrganizationPhotoCopyMediaTest {
    @get:Rule val folder = TemporaryFolder()

    private val bytes = byteArrayOf(21, 22, 23)
    private val source = StoredPhoto.synthetic.copy(id = PhotoId(UUID.randomUUID().toString()),
        mediaId = UUID.randomUUID(), size = bytes.size, sha256 = sha256(bytes))
    private val target = source.copy(id = PhotoId(UUID.randomUUID().toString()), mediaId = UUID.randomUUID())

    @Test
    fun copiesVerifiedBytesAndRetriesWithoutRewritingOrChangingSource() {
        val existing = File(folder.root, source.mediaFileName()).apply { writeBytes(bytes) }
        val destination = File(folder.root, target.mediaFileName())
        var renames = 0
        var syncs = 0
        val media = OrganizationPhotoCopyMedia(folder.root, { syncs++ }) { from, to ->
            renames++
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        media.prepare(source, target)
        media.prepare(source, target)
        assertEquals(1, renames)
        assertEquals(2, syncs)
        assertArrayEquals(bytes, existing.readBytes())
        assertArrayEquals(bytes, destination.readBytes())
    }

    @Test
    fun corruptTargetOrSourceDoesNotReplaceAnyExistingFile() {
        val existing = File(folder.root, source.mediaFileName()).apply { writeBytes(bytes) }
        val bad = byteArrayOf(34, 35, 36)
        val destination = File(folder.root, target.mediaFileName()).apply { writeBytes(bad) }
        val media = OrganizationPhotoCopyMedia(folder.root, {}) { _, _ -> error("must not overwrite") }
        assertThrows(StorageFailure::class.java) { media.prepare(source, target) }
        assertArrayEquals(bad, destination.readBytes())
        assertArrayEquals(bytes, existing.readBytes())

        // Even a target left by a previous attempt is not a substitute for a corrupt source.
        destination.writeBytes(bytes)
        existing.writeBytes(bad)
        assertThrows(StorageFailure::class.java) { media.prepare(source, target) }
        assertArrayEquals(bytes, destination.readBytes())
        assertArrayEquals(bad, existing.readBytes())
    }

    @Test
    fun discardTouchesOnlyExpectedTargetAndRepeatsDirectoryBarrierWhenAlreadyAbsent() {
        val existing = File(folder.root, source.mediaFileName()).apply { writeBytes(bytes) }
        val destination = File(folder.root, target.mediaFileName()).apply { writeBytes(bytes) }
        val unrelated = folder.newFile("unrelated").apply { writeBytes(bytes) }
        var syncs = 0
        val media = OrganizationPhotoCopyMedia(folder.root, {
            if (++syncs == 1) throw java.io.IOException("interrupted after unlink")
        }) { _, _ -> error("discard must not rename") }
        assertThrows(java.io.IOException::class.java) { media.discardUnpublished(target) }
        assertFalse(destination.exists())
        media.discardUnpublished(target)
        assertEquals(2, syncs)
        assertArrayEquals(bytes, existing.readBytes())
        assertArrayEquals(bytes, unrelated.readBytes())
    }

    @Test
    fun discardDoesNotRemoveCorruptOrSymbolicTarget() {
        val existing = File(folder.root, source.mediaFileName()).apply { writeBytes(bytes) }
        val bad = byteArrayOf(34, 35, 36)
        val destination = File(folder.root, target.mediaFileName()).apply { writeBytes(bad) }
        val media = OrganizationPhotoCopyMedia(folder.root, { error("must not sync an unverified target") }) {
                _, _ -> error("discard must not rename")
        }
        assertThrows(StorageFailure::class.java) { media.discardUnpublished(target) }
        assertArrayEquals(bad, destination.readBytes())
        Files.delete(destination.toPath())
        Files.createSymbolicLink(destination.toPath(), existing.toPath())
        assertThrows(PhotoCopyConflict::class.java) { media.discardUnpublished(target) }
        assertTrue(Files.isSymbolicLink(destination.toPath()))
        assertArrayEquals(bytes, existing.readBytes())
    }
}
