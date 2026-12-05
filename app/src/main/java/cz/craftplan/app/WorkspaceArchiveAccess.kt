package cz.craftplan.app

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Room snapshots do not pin the private files read afterwards. Hold this
 * workspace permit from before catalog capture through the final media read.
 * Maintenance must decline rather than wait behind archival work. */
internal class WorkspaceArchiveAccess {
    private val permit = Mutex()

    suspend fun <T> archive(block: suspend () -> T): T = permit.withLock { block() }

    suspend fun <T : Any> tryMaintenance(block: suspend () -> T): T? {
        if (!permit.tryLock()) return null
        return try {
            block()
        } finally {
            permit.unlock()
        }
    }
}
