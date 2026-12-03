package cz.craftplan.app

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FastCameraOutputTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun writesExactlyOnceAndDoesNotTouchMissingOrLinkedTargets() {
        val target = folder.newFile()
        val first = byteArrayOf(1, 2, 3)
        writeFastCameraOutput(target, first)
        assertArrayEquals(first, target.readBytes())
        assertTrue(runCatching { writeFastCameraOutput(target, byteArrayOf(4)) }.isFailure)
        assertArrayEquals(first, target.readBytes())

        val missing = folder.root.resolve("missing.jpg")
        assertTrue(runCatching { writeFastCameraOutput(missing, first) }.isFailure)
        assertFalse(missing.exists())

        val empty = folder.newFile()
        val link = folder.root.resolve("link.jpg")
        Files.createSymbolicLink(link.toPath(), empty.toPath())
        assertTrue(runCatching { writeFastCameraOutput(link, first) }.isFailure)
        assertEquals(0L, empty.length())
    }
}
