package cz.craftplan.app

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job

/** A single writable window per Android process. Closing a window may start
 * cancellation, but is not evidence that non-cancellable disk work has ended. */
internal class BackupWorkspaceWindowAdmission {
    private val occupied = AtomicBoolean()

    fun admit(owner: Job): Boolean {
        if (!owner.isActive || !occupied.compareAndSet(false, true)) return false
        owner.invokeOnCompletion { occupied.set(false) }
        return true
    }
}

internal val StandardBackupWorkspaceWindow = BackupWorkspaceWindowAdmission()
