package cz.craftplan.app

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PortableBackupScratchTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun restartReclaimsOnlyItsOwnStagesAfterProcessDies() {
        val privateRoot = folder.newFolder()
        val outside = File(privateRoot, "confirmed-photo.jpg").apply { writeText("confirmed") }
        val legacy = File(privateRoot, ".craftplan-backup-123.zip").apply { writeText("old, not owned") }
        val workspace = File(privateRoot, PortableBackupScratch.DIRECTORY_NAME)
        val ready = File(privateRoot, "child-ready")
        val classes = listOf(PortableBackupScratchChild::class.java, PortableBackupScratch::class.java,
            Unit::class.java).map {
            File(it.protectionDomain.codeSource.location.toURI()).absolutePath
        }.distinct().joinToString(File.pathSeparator)
        val child = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-cp", classes,
            PortableBackupScratchChild::class.java.name, privateRoot.absolutePath)
            .redirectErrorStream(true).start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!ready.isFile && child.isAlive && System.nanoTime() < deadline) Thread.sleep(25)
            assertTrue("Child did not acquire the backup lease", ready.isFile)
            assertThrows(IOException::class.java) { PortableBackupScratch.acquire(privateRoot) }
            assertTrue(File(workspace, ".craftplan-backup-123.zip").isFile)
            assertTrue(File(workspace, ".craftplan-restore-123/incoming.zip").isFile)
        } finally {
            child.destroyForcibly()
            assertTrue(child.waitFor(10, TimeUnit.SECONDS))
        }
        PortableBackupScratch.acquire(privateRoot).use {
            assertFalse(File(workspace, ".craftplan-backup-123.zip").exists())
            assertFalse(File(workspace, ".craftplan-restore-123").exists())
            assertTrue(File(workspace, ".craftplan-restore-456/unknown").isFile)
            assertFalse(File(workspace, ".craftplan-restore-456/incoming.zip").exists())
            assertArrayEquals("confirmed".toByteArray(), outside.readBytes())
            assertArrayEquals("old, not owned".toByteArray(), legacy.readBytes())
            assertTrue(Files.isSymbolicLink(File(workspace, ".craftplan-backup-456.zip").toPath()))
        }
    }

    @Test
    fun refusesToTraverseASymlinkInPlaceOfTheWorkDirectory() {
        val other = folder.newFolder()
        val parent = folder.newFolder()
        Files.createSymbolicLink(File(parent, PortableBackupScratch.DIRECTORY_NAME).toPath(), other.toPath())
        val sentinel = File(other, ".craftplan-backup-123.zip").apply { writeText("do not remove") }
        assertThrows(IOException::class.java) { PortableBackupScratch.acquire(parent) }
        assertEquals("do not remove", sentinel.readText())
    }
}

object PortableBackupScratchChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val parent = File(args.single())
        PortableBackupScratch.acquire(parent).use { scratch ->
            val stage = scratch.directory
            File(stage, ".craftplan-backup-123.zip").writeText("incomplete export")
            val restore = File(stage, ".craftplan-restore-123").apply { check(mkdir()) }
            File(restore, "incoming.zip").writeText("incomplete restore")
            File(restore, UUID.randomUUID().toString()).writeText("staged photo")
            val unknown = File(stage, ".craftplan-restore-456").apply { check(mkdir()) }
            File(unknown, "incoming.zip").writeText("incomplete")
            File(unknown, "unknown").writeText("not owned")
            Files.createSymbolicLink(File(stage, ".craftplan-backup-456.zip").toPath(),
                File(parent, "confirmed-photo.jpg").toPath())
            File(parent, "child-ready").writeText("ready")
            Thread.sleep(120_000L)
        }
    }
}
