package cz.craftplan.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class WorkspaceArchiveAccessTest {
    @Test
    fun maintenanceCannotReclaimWhileBackupStillReadsTheSource(): Unit = runBlocking {
        val gate = WorkspaceArchiveAccess()
        val finishedMedia = CompletableDeferred<Unit>()
        val backup = async(start = CoroutineStart.UNDISPATCHED) { gate.archive { finishedMedia.await() } }
        assertFalse(backup.isCompleted)
        assertNull(gate.tryMaintenance<String> { error("must not enter") })
        finishedMedia.complete(Unit)
        backup.await()
        assertEquals("free", gate.tryMaintenance { "free" })
    }

    @Test
    fun backupCannotReadDuringMaintenanceAndCancellationUnlocks(): Unit = runBlocking {
        val gate = WorkspaceArchiveAccess()
        val finish = CompletableDeferred<Unit>()
        val maintenance = async(start = CoroutineStart.UNDISPATCHED) { gate.tryMaintenance { finish.await() } }
        val competingBackup = async(start = CoroutineStart.UNDISPATCHED) { gate.archive { "copied" } }
        assertFalse(competingBackup.isCompleted)
        maintenance.cancelAndJoin()
        assertEquals("copied", withTimeout(1_000) { competingBackup.await() })
        assertEquals("free", gate.tryMaintenance { "free" })
    }
}
