package cz.craftplan.app

import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PortableBackupCopyAttemptTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun restartReadsResultWithoutReplayAndAcknowledgesOnlyTheObservedAttempt() = runBlocking {
        val root = folder.newFolder()
        val attempt = BackupCopyAttempt(UUID.randomUUID(), "a".repeat(64))
        var syncs = 0
        PortableBackupCopyAttempt(root) { syncs++ }.persist(attempt)
        assertEquals(1, syncs)
        val restarted = PortableBackupCopyAttempt(root) { syncs++ }
        assertEquals(BackupCopyAttemptStatus(attempt, null), restarted.status { id ->
            assertEquals(attempt.id, id)
            null
        })
        val receipt = BackupCopyReceipt(attempt.id.toString(), attempt.archiveSha256, 1, 2)
        assertEquals(BackupCopyAttemptStatus(attempt, receipt), restarted.status { receipt })
        assertThrows(BackupCopyAttemptNeedsReview::class.java) {
            restarted.persist(attempt.copy(id = UUID.randomUUID()))
        }
        assertThrows(BackupCopyAttemptNeedsReview::class.java) {
            restarted.acknowledge(attempt.copy(id = UUID.randomUUID()))
        }
        assertEquals(attempt, restarted.read())
        restarted.acknowledge(attempt)
        assertEquals(2, syncs)
        assertNull(PortableBackupCopyAttempt(root) {}.status { error("No receipt lookup without checkpoint") })
    }

    @Test
    fun changedReceiptAndTornCheckpointNeverBecomeSuccessOrAuthorizeReplacement() = runBlocking {
        val root = folder.newFolder()
        val attempt = BackupCopyAttempt(UUID.randomUUID(), "a".repeat(64))
        val journal = PortableBackupCopyAttempt(root) {}
        journal.persist(attempt)
        assertTrue(runCatching {
            journal.status { BackupCopyReceipt(it.toString(), "b".repeat(64), 1, 2) }
        }.exceptionOrNull() is BackupCopyAttemptNeedsReview)
        val file = File(root, "backup-copy-confirmation-v1")
        val raw = file.readText()
        file.writeText((if (raw[0] == '0') "1" else "0") + raw.substring(1))
        assertThrows(BackupCopyAttemptNeedsReview::class.java) { journal.read() }
        file.writeText("interrupted")
        assertThrows(BackupCopyAttemptNeedsReview::class.java) { journal.persist(attempt) }
        assertEquals("interrupted", file.readText())
    }

    @Test
    fun failedDirectoryBarrierDoesNotReturnConfirmationAndCanBeReadAfterRestart() {
        val root = folder.newFolder()
        val attempt = BackupCopyAttempt(UUID.randomUUID(), "c".repeat(64))
        val journal = PortableBackupCopyAttempt(root) { throw IOException("test directory barrier") }
        assertThrows(IOException::class.java) { journal.persist(attempt) }
        assertEquals(attempt, PortableBackupCopyAttempt(root) {}.read())
    }
}
