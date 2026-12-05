package cz.craftplan.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

/** The real Compose dialog, with restore deliberately paused before any I/O. */
class PortableBackupCancelUiQaTest {
    @Test
    fun realCancelButtonShowsStoppingThenCancelledAndNeverOpensStorage() = verify(finalizing = false)

    @Test
    fun publicationShowsFinalizingAndHidesCancel() = verify(finalizing = true)

    @Test
    fun restoreProgressAndLowSpaceAreVisible() = verify(finalizing = false, lowSpace = true)

    private fun verify(finalizing: Boolean, lowSpace: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        check(BuildConfig.DEBUG && Build.MODEL == "SM-X936B" && app.packageName == "cz.craftplan.app.m2qa")
        check(args.getString("craftplanCancelUiQa") == "true")
        val activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val release = CompletableDeferred<Unit>()
        val storageCalls = AtomicInteger()
        try {
            lateinit var state: PortableBackupUiState
            fun main(block: () -> Unit) = instrumentation.runOnMainSync { block() }
            main {
                state = PortableBackupUiState(app, scope, backupStore = {
                    storageCalls.incrementAndGet()
                    if (lowSpace) throw PhotoSpaceUnavailable()
                    error("This UI fixture must never reach storage")
                }, mayStart = { true }, pausePhotoRefresh = { release.await() }, operationEnded = {})
                activity.setContent {
                    MaterialTheme { PortableBackupDialog(state, onDismiss = {}) }
                }
                state.restoreSelected(Uri.EMPTY)
            }
            fun find(id: Int, vararg format: Any): AccessibilityNodeInfo? {
                val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
                val label = app.getString(id, *format)
                val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
                while (queue.isNotEmpty()) {
                    val node = queue.removeFirst()
                    if (node.isVisibleToUser && node.packageName?.toString() == app.packageName &&
                        (node.text?.toString() == label || node.contentDescription?.toString() == label)) return node
                    for (n in 0 until node.childCount) node.getChild(n)?.let(queue::add)
                }
                return null
            }
            fun wait(label: String, check: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 10_000
                while (SystemClock.uptimeMillis() < deadline) {
                    if (check()) return
                    SystemClock.sleep(120)
                }
                fail("Timed out: $label")
            }
            val cancel = R.string.backup_cancel_restore
            wait("visible cancel") { find(cancel) != null }
            if (lowSpace) {
                wait("receiving") { find(R.string.backup_restore_receiving) != null }
                main { checkNotNull(state.restoreControl).reportReceived(12) }
                wait("received 12 MiB") { find(R.string.backup_restore_received, 12L) != null }
                main { checkNotNull(state.restoreControl).beginValidation() }
                wait("validating") {
                    find(R.string.backup_restore_verifying) != null &&
                        find(R.string.backup_restore_received, 12L) == null
                }
                release.complete(Unit)
                wait("no-space receipt") { find(R.string.backup_no_space) != null && find(cancel) == null }
                main { assertFalse(state.busy) }
            } else if (finalizing) {
                main { checkNotNull(state.restoreControl).beginPublication() }
                wait("finalizing without cancel") { find(R.string.backup_restore_finalizing) != null && find(cancel) == null }
                main {
                    state.cancelRestore()
                    assertEquals(PortableBackupRestoreControl.Phase.FINALIZING, state.restoreControl?.phase?.value)
                }
            } else {
                var button = checkNotNull(find(cancel))
                while (!button.isClickable) button = checkNotNull(button.parent)
                assertTrue(button.isEnabled)
                assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                wait("stopping without cancel") { find(R.string.backup_restore_stopping) != null && find(cancel) == null }
                main { assertEquals(PortableBackupRestoreControl.Phase.STOPPING, state.restoreControl?.phase?.value) }
                release.complete(Unit)
                wait("visible cancellation receipt") { find(R.string.backup_restore_cancelled) != null }
                main { assertFalse(state.busy) }
                assertNull(find(cancel))
            }
            assertEquals(if (lowSpace) 1 else 0, storageCalls.get())
        } finally {
            scope.cancel()
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }
}
