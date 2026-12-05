package cz.craftplan.app

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class TrashPracticePathTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun acceptsPrivateDatabaseButRejectsDatabaseAndJournalAliases() {
        val root = folder.newFolder("practice").canonicalFile
        val expected = File(root, "documents.db")
        val unrelated = folder.newFile("unrelated-db").also { it.writeText("untouched") }

        rejectTrashFixtureDatabaseLinks(expected)
        Files.createSymbolicLink(expected.toPath(), unrelated.toPath())
        assertTrue(runCatching { rejectTrashFixtureDatabaseLinks(expected) }.exceptionOrNull() is IllegalStateException)
        Files.delete(expected.toPath())
        check(expected.createNewFile())
        val sidecar = File(root, "documents.db-journal")
        Files.createSymbolicLink(sidecar.toPath(), unrelated.toPath())
        assertTrue(runCatching { rejectTrashFixtureDatabaseLinks(expected) }.exceptionOrNull() is IllegalStateException)
        assertTrue(unrelated.readText() == "untouched")
    }
}
