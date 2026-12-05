package cz.craftplan.app

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private fun syncJournalDir(path: File) = FileChannel.open(path.toPath(), READ).use { it.force(true) }
private fun example() = PortableBackupRestoreJournal.Attempt(
    UUID(1, 2), listOf(PortableBackupRestoreJournal.Media("photo-${UUID(3, 4)}-${"1".repeat(64)}.png", 37, "test-file-key")),
)

class PortableBackupRestoreJournalTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun wideRestoreJournalRoundTripsBeyondLegacyAndCopyBounds() {
        val root = folder.newFolder()
        val attempt = PortableBackupRestoreJournal.Attempt(UUID(3, 5),
            List(MAX_ZIP64_DOCUMENTS) { i ->
                PortableBackupRestoreJournal.Media("photo-${UUID(0, i.toLong())}-${"a".repeat(64)}.heic",
                    MAX_PHOTO_BYTES, "k".repeat(96))
            })
        val journal = PortableBackupRestoreJournal(root, ::syncJournalDir)
        journal.reserve(attempt)
        assertEquals(attempt, journal.read())
        journal.finish(attempt)
        assertNull(journal.read())
        val copy = PortableBackupRestoreJournal(root, ::syncJournalDir, PortableBackupRestoreJournal.Mode.COPY)
        assertThrows(IOException::class.java) { copy.reserve(attempt) }
        assertNull(copy.read())
    }

    @Test
    fun restartKeepsRecordAfterWriterIsKilledAndOrdinaryScratchIsCleaned() {
        val directory = folder.newFolder()
        val ready = File(directory, "child-ready")
        val classpath = listOf(PortableBackupRestoreJournalChild::class.java, PortableBackupRestoreJournal::class.java,
            Unit::class.java).map {
            File(checkNotNull(it.protectionDomain).codeSource.location.toURI()).absolutePath
        }.distinct().joinToString(File.pathSeparator)
        val child = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-cp", classpath,
            PortableBackupRestoreJournalChild::class.java.name, directory.absolutePath)
            .redirectErrorStream(true).start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!ready.isFile && child.isAlive && System.nanoTime() < deadline) Thread.sleep(25)
            assertTrue("Child did not persist its record", ready.isFile)
            assertThrows(IOException::class.java) { PortableBackupScratch.acquire(directory) }
        } finally {
            child.destroyForcibly()
            assertTrue(child.waitFor(10, TimeUnit.SECONDS))
        }
        PortableBackupScratch.acquire(directory).use { scratch ->
            val journal = PortableBackupRestoreJournal(scratch.directory, ::syncJournalDir)
            assertFalse(File(scratch.directory, ".craftplan-restore-234").exists())
            assertEquals(example(), journal.read())
            assertThrows(IOException::class.java) { journal.reserve(example().copy(id = UUID(7, 8))) }
            assertThrows(IOException::class.java) { journal.finish(example().copy(id = UUID(7, 8))) }
            assertEquals(example(), journal.read())
            journal.finish(example())
            assertNull(journal.read())
        }
    }

    @Test
    fun deletesOnlyExactMovedFileAndKeepsSameBytesWithAnotherIdentity() {
        val scratch = folder.newFolder()
        val destination = folder.newFolder()
        val journal = PortableBackupRestoreJournal(scratch, ::syncJournalDir)
        val bytes = "small disposable fixture".toByteArray()
        val staged = File(scratch, "staged").apply { writeBytes(bytes) }
        val name = "photo-${UUID(3, 4)}-${sha256(bytes)}.jpg"
        val target = File(destination, name)
        val attempt = PortableBackupRestoreJournal.Attempt(
            UUID(1, 2), listOf(PortableBackupRestoreJournal.mediaForStage(name, bytes.size, staged)),
        )
        journal.reserve(attempt)
        Files.move(staged.toPath(), target.toPath())
        val replacement = File(destination, "other-file").apply { writeBytes(bytes) }
        assertFalse(Files.isSameFile(replacement.toPath(), target.toPath()))
        val original = File(destination, "hold-original-inode")
        Files.move(target.toPath(), original.toPath())
        Files.move(replacement.toPath(), target.toPath())
        assertThrows(IOException::class.java) { journal.discardUncommitted(attempt, destination) }
        assertArrayEquals(bytes, target.readBytes())
        assertEquals(attempt, journal.read())
        Files.move(target.toPath(), replacement.toPath())
        Files.move(original.toPath(), target.toPath())
        journal.discardUncommitted(attempt, destination)
        assertFalse(target.exists())
        assertArrayEquals(bytes, replacement.readBytes())
        assertNull(journal.read())
    }

    @Test
    fun damagedRecordAndSymlinkAreNotTreatedAsAnAbsentJournal() {
        val root = folder.newFolder()
        val journal = PortableBackupRestoreJournal(root, ::syncJournalDir)
        journal.reserve(example())
        val record = File(root, PortableBackupRestoreJournal.FILE)
        record.writeBytes(record.readBytes().let { it.copyOf(it.size - 1) })
        assertThrows(IOException::class.java) { journal.read() }
        assertThrows(IOException::class.java) { journal.reserve(example()) }
        assertTrue(record.isFile)
        Files.delete(record.toPath())
        val external = folder.newFile().apply { writeText("unchanged") }
        Files.createSymbolicLink(record.toPath(), external.toPath())
        assertThrows(IOException::class.java) { journal.read() }
        assertThrows(IOException::class.java) { journal.reserve(example()) }
        assertEquals("unchanged", external.readText())
    }

    @Test
    fun copyAndWholeRestoreUseSeparateJournalNamesAndFormats() {
        val root = folder.newFolder()
        val copy = PortableBackupRestoreJournal(root, ::syncJournalDir, PortableBackupRestoreJournal.Mode.COPY)
        val restore = PortableBackupRestoreJournal(root, ::syncJournalDir)
        copy.reserve(example())
        assertNull(restore.read())
        assertEquals(example(), copy.read())
        val copyFile = File(root, PortableBackupRestoreJournal.Mode.COPY.fileName)
        val restoreFile = File(root, PortableBackupRestoreJournal.FILE)
        copyFile.copyTo(restoreFile)
        assertThrows(IOException::class.java) { restore.read() }
        assertEquals(example(), copy.read())
    }

    @Test
    fun failsBeforePublicationWhenJournalCannotBeSyncedAndRejectsUnsupportedEntries() {
        val root = folder.newFolder()
        val journal = PortableBackupRestoreJournal(root, { throw IOException("test directory sync fault") })
        val invalid = example().copy(media = listOf(PortableBackupRestoreJournal.Media("../unrelated.jpg", 1, "test-key")))
        assertThrows(IOException::class.java) { journal.reserve(invalid) }
        assertNull(journal.read())
        assertThrows(IOException::class.java) { journal.reserve(example()) }
        // The atomic name may already exist, but the caller has not been
        // granted permission to publish any media.
        assertEquals(example(), journal.read())
    }
}

object PortableBackupRestoreJournalChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val root = File(args.single())
        PortableBackupScratch.acquire(root).use { scratch ->
            File(scratch.directory, ".craftplan-restore-234").apply {
                check(mkdir())
                File(this, "incoming.zip").writeText("disposable")
            }
            PortableBackupRestoreJournal(scratch.directory, ::syncJournalDir).reserve(example())
            File(root, "child-ready").createNewFile()
            Thread.sleep(120_000L)
        }
    }
}
