package cz.craftplan.app

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Test package only until the startup, SAF and device gates have passed. */
internal fun Context.wideBackupEnabled(): Boolean =
    BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS && packageName == "cz.craftplan.app.m2qa"

/** Activity startup and restore share a process-wide permit. Every new
 * Activity checks again after any earlier restore or reconciliation has left
 * the permit, even if the earlier Activity/ViewModel was destroyed. */
internal class PortableBackupStartup(private val reconcile: suspend () -> Unit) {
    private val mutex = Mutex()

    suspend fun ensureReady() = mutex.withLock { reconcile() }

    suspend fun <T> duringRestore(block: suspend () -> T): T = mutex.withLock { block() }
}
