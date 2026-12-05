package cz.craftplan.app

import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test

class BackupWorkspaceWindowAdmissionTest {
    @Test fun noSecondWindowUntilLastWorkFinishes() {
        val gate = BackupWorkspaceWindowAdmission()
        val first = Job()
        val inFlight = Job(first)
        val second = Job()
        assertTrue(gate.admit(first))
        assertFalse(gate.admit(second))
        first.complete()
        assertFalse(first.isCompleted)
        assertFalse(gate.admit(second))
        inFlight.complete()
        assertTrue(first.isCompleted)
        assertTrue(gate.admit(second))
        second.complete()
        val third = Job()
        assertTrue(gate.admit(third))
        third.complete()
    }

    @Test fun rejectedOrAlreadyCancelledOwnerDoesNotOccupyOrReleaseFirstWindow() {
        val gate = BackupWorkspaceWindowAdmission()
        val first = Job()
        val rejected = Job()
        assertTrue(gate.admit(first))
        assertFalse(gate.admit(rejected))
        rejected.cancel()
        val later = Job()
        assertFalse(gate.admit(later))
        first.cancel()
        assertFalse(gate.admit(rejected))
        assertTrue(gate.admit(later))
        later.cancel()
    }
}
