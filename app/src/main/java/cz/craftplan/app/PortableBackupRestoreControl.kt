package cz.craftplan.app

import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class BackupRestoreCancelled : IOException("Restore cancelled before publication")

/** One token per restore. The UI's cancel request and the storage writer's
 * publication boundary use the same atomic transition. A user request does
 * not cancel the underlying coroutine while it is committing. */
internal class PortableBackupRestoreControl {
    enum class Phase { PREPARING, STOPPING, FINALIZING }

    private val current = MutableStateFlow(Phase.PREPARING)
    val phase = current.asStateFlow()

    fun requestCancellation(): Boolean = current.compareAndSet(Phase.PREPARING, Phase.STOPPING)

    fun checkpoint() {
        if (current.value == Phase.STOPPING) throw BackupRestoreCancelled()
    }

    fun beginPublication() {
        if (!current.compareAndSet(Phase.PREPARING, Phase.FINALIZING)) {
            checkpoint()
            error("Restore publication started twice")
        }
    }
}
