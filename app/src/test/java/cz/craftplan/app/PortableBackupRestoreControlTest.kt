package cz.craftplan.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PortableBackupRestoreControlTest {
    @Test
    fun cancellationBeforePublicationWinsAndCannotBecomeFinalization() {
        val restore = PortableBackupRestoreControl()
        assertTrue(restore.requestCancellation())
        assertFalse(restore.requestCancellation())
        assertEquals(PortableBackupRestoreControl.Phase.STOPPING, restore.phase.value)
        assertThrows(BackupRestoreCancelled::class.java, restore::checkpoint)
        assertThrows(BackupRestoreCancelled::class.java, restore::beginPublication)
    }

    @Test
    fun publicationBeforeCancellationWins() {
        val restore = PortableBackupRestoreControl()
        restore.beginPublication()
        assertFalse(restore.requestCancellation())
        assertEquals(PortableBackupRestoreControl.Phase.FINALIZING, restore.phase.value)
        restore.checkpoint()
    }

    @Test
    fun exactlyOneTransitionCanWinTheRace() {
        val threads = Executors.newFixedThreadPool(2)
        try {
            repeat(50) {
                val restore = PortableBackupRestoreControl()
                val start = CountDownLatch(1)
                val cancel = threads.submit<Boolean> { start.await(); restore.requestCancellation() }
                val publish = threads.submit<Boolean> {
                    start.await()
                    try { restore.beginPublication(); true } catch (_: BackupRestoreCancelled) { false }
                }
                start.countDown()
                val cancelled = cancel.get(5, TimeUnit.SECONDS)
                assertEquals(!cancelled, publish.get(5, TimeUnit.SECONDS))
                assertEquals(if (cancelled) PortableBackupRestoreControl.Phase.STOPPING
                    else PortableBackupRestoreControl.Phase.FINALIZING, restore.phase.value)
            }
        } finally {
            threads.shutdownNow()
        }
    }
}
