package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NativeProfileFilesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun publishesOnlyCompletedSystemResult() {
        val root = folder.root
        val source = File(File(root, "profiling").apply { mkdir() }, "result").apply { writeText("trace") }
        val result = NativeProfileFiles.publish(root, source.path)
        assertEquals(NativeProfileFiles.result(root), result)
        assertEquals("trace", result.readText())
        assertFalse(source.exists())
    }

    @Test fun rejectsOutsideAndEmptyFilesWithoutDeletingThem() {
        val root = folder.root
        val source = File(root, "photo").apply { writeText("photo") }
        val empty = File(File(root, "profiling").apply { mkdir() }, "empty").apply { createNewFile() }
        for (candidate in listOf(source, empty)) {
            assertThrows(IllegalArgumentException::class.java) { NativeProfileFiles.publish(root, candidate.path) }
            assertTrue(candidate.exists())
        }
        assertEquals("photo", source.readText())
        assertFalse(NativeProfileFiles.result(root).exists())
    }

    @Test fun doesNotReplacePreviousResult() {
        val root = folder.root
        val old = NativeProfileFiles.result(root).apply { writeText("old") }
        val source = File(File(root, "profiling").apply { mkdir() }, "new").apply { writeText("new") }
        assertThrows(IllegalStateException::class.java) { NativeProfileFiles.publish(root, source.path) }
        assertEquals("old", old.readText())
        assertEquals("new", source.readText())
    }
}
