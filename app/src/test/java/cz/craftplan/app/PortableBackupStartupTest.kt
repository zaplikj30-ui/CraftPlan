package cz.craftplan.app

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PortableBackupStartupTest {
    @Test fun startupDoesNotOpenConcurrentOperationsUntilRecoveryCompletes(): Unit = runBlocking {
        var calls = 0
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val startup = PortableBackupStartup { calls++; entered.complete(Unit); release.await() }
        val first = async { startup.ensureReady() }
        entered.await()
        val second = async { startup.ensureReady() }
        yield()
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)
        release.complete(Unit)
        first.await()
        second.await()
        startup.ensureReady()
        assertEquals(3, calls)
    }

    @Test fun unsuccessfulRecoveryLeavesStartupRetryable(): Unit = runBlocking {
        var calls = 0
        val startup = PortableBackupStartup { if (++calls == 1) throw IOException("temporary error") }
        val failed = runCatching { startup.ensureReady() }.exceptionOrNull()
        assertTrue(failed is IOException)
        startup.ensureReady()
        startup.ensureReady()
        assertEquals(3, calls)
    }
    @Test fun restartedActivityCannotPassWhileRestoreStillOwnsPermit(): Unit = runBlocking {
        var checked = 0
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val startup = PortableBackupStartup { checked++ }
        startup.ensureReady()
        val restore = async { startup.duringRestore { entered.complete(Unit); finish.await() } }
        entered.await()
        val restarted = async { startup.ensureReady() }
        yield()
        assertEquals(1, checked)
        assertFalse(restarted.isCompleted)
        finish.complete(Unit)
        restore.await()
        restarted.await()
        assertEquals(2, checked)
    }

}
