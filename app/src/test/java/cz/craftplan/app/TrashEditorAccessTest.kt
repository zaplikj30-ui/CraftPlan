package cz.craftplan.app

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class TrashEditorAccessTest {
    @Test
    fun trashWaitsForEveryLiveEditorAndCloseIsIdempotent(): Unit = runBlocking {
        val gate = TrashEditorAccess()
        val editor1 = gate.openEditor()
        val editor2 = gate.openEditor()
        assertNull(gate.tryTrash())
        editor1.close()
        editor1.close()
        assertNull(gate.tryTrash())
        editor2.close()
        checkNotNull(gate.tryTrash()).use { assertNull(gate.tryTrash()) }
        checkNotNull(gate.tryTrash()).close()
    }

    @Test
    fun editorOpeningWaitsBehindTrashAndCanceledOpeningClaimsNothing(): Unit = runBlocking {
        val gate = TrashEditorAccess()
        val trash = checkNotNull(gate.tryTrash())
        val canceled = async(start = CoroutineStart.UNDISPATCHED) { gate.openEditor() }
        val retry = async(start = CoroutineStart.UNDISPATCHED) { gate.openEditor() }
        assertFalse(canceled.isCompleted)
        assertFalse(retry.isCompleted)
        canceled.cancelAndJoin()
        trash.close()
        withTimeout(1_000) { retry.await() }.use { assertNull(gate.tryTrash()) }
        checkNotNull(gate.tryTrash()).close()
    }
}
