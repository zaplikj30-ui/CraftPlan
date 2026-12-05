package cz.craftplan.app

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PortableBackupShareCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun preservesPublishedCopiesAndRefusesAtAggregateCap() = runBlocking<Unit> {
        val root = folder.newFolder()
        val shareRoot = File(root, PortableBackupShareCache.DIRECTORY).apply { mkdir() }
        val legacy = File(File(shareRoot, "share-123").apply { mkdir() }, PortableBackupShareCache.FINAL)
            .apply { writeBytes(ByteArray(25) { 3 }) }
        val source = folder.newFile().apply { writeBytes(ByteArray(24) { 4 }) }
        val share = PortableBackupShareCache(root, { Long.MAX_VALUE }, cacheMaxBytes = 50)
        val published = share.verifiedCopy(source) { it }
        assertArrayEquals(source.readBytes(), published.readBytes())
        assertThrowsSuspend<BackupShareCacheLimit> { share.verifiedCopy(source) { fail("unexpected handoff") } }
        assertArrayEquals(ByteArray(25) { 3 }, legacy.readBytes())
        assertArrayEquals(source.readBytes(), published.readBytes())
        assertEquals(2, shareRoot.listFiles()!!.count(File::isDirectory))
    }

    @Test
    fun capacityAndCountRefuseWithoutPublishing() = runBlocking<Unit> {
        val root = folder.newFolder()
        val source = folder.newFile().apply { writeBytes(ByteArray(24)) }
        val noSpace = PortableBackupShareCache(root, { 39 }, freeSpaceReserve = 16)
        assertThrowsSuspend<PhotoSpaceUnavailable> { noSpace.verifiedCopy(source) { fail("unexpected handoff") } }
        val one = PortableBackupShareCache(root, { Long.MAX_VALUE }, cacheMaxCopies = 1)
        val published = one.verifiedCopy(source) { it }
        assertThrowsSuspend<BackupShareCacheLimit> { one.verifiedCopy(source) { fail("unexpected handoff") } }
        assertTrue(published.isFile)
    }

    @Test
    fun cleansOnlyNeverGrantedCopiesAndFailedHandoff() = runBlocking<Unit> {
        val root = folder.newFolder()
        val shareRoot = File(root, PortableBackupShareCache.DIRECTORY).apply { mkdir() }
        fun dir(name: String) = File(shareRoot, name).apply { mkdir() }
        fun pending(parent: File) = File(parent, PortableBackupShareCache.PENDING).apply { writeText("not offered") }

        val abandoned = pending(dir("bounded-123"))
        val foreign = pending(dir("unowned"))
        val former = pending(dir("share-456"))
        val unknownSibling = dir("bounded-555")
        val preserve = pending(unknownSibling)
        File(unknownSibling, "keep").writeText("do not remove")
        val source = folder.newFile().apply { writeBytes(ByteArray(24)) }
        val share = PortableBackupShareCache(root, { Long.MAX_VALUE })
        assertThrowsSuspend<IOException> { share.verifiedCopy(source) { throw IOException("chooser failure") } }
        assertFalse(abandoned.parentFile!!.exists())
        assertEquals("not offered", preserve.readText())
        assertEquals("not offered", foreign.readText())
        assertEquals("not offered", former.readText())
        assertEquals(3, shareRoot.listFiles()!!.count(File::isDirectory))
    }

    @Test
    fun refusesLargeAndCannotBeRedirectedBySymlink() = runBlocking<Unit> {
        val root = folder.newFolder()
        val source = folder.newFile().apply { writeBytes(ByteArray(24)) }
        // Sparse logical file; no allocation of many gigabytes.
        java.io.RandomAccessFile(source, "rw").use { it.setLength(MAX_BACKUP_FILE_BYTES + 1) }
        val share = PortableBackupShareCache(root, { Long.MAX_VALUE })
        assertThrowsSuspend<BackupHandoffUnverified> { share.verifiedCopy(source) { fail("unexpected handoff") } }
        val shareRoot = File(root, PortableBackupShareCache.DIRECTORY)
        assertEquals(0, shareRoot.listFiles()!!.count(File::isDirectory))
        val real = folder.newFolder()
        val otherCache = folder.newFolder()
        Files.createSymbolicLink(File(otherCache, PortableBackupShareCache.DIRECTORY).toPath(), real.toPath())
        val symlinked = PortableBackupShareCache(otherCache, { Long.MAX_VALUE })
        assertThrowsSuspend<BackupHandoffUnverified> { symlinked.verifiedCopy(source) { fail("unexpected handoff") } }
        assertTrue(real.listFiles()!!.isEmpty())
    }

    private suspend inline fun <reified E : Exception> assertThrowsSuspend(crossinline action: suspend () -> Unit) {
        try {
            action()
            fail("Expected ${E::class.java.simpleName}")
        } catch (e: Exception) {
            if (e !is E) throw e
        }
    }
}
