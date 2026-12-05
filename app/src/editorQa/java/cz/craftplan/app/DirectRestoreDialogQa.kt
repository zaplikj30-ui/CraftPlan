package cz.craftplan.app

import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*

/** Render the production dialog over the restarted synthetic Room workspace,
 * without touching the application workspace behind MainActivity. */
internal fun checkRestartedDirectRestoreDialog(backup: PortableBackupStore, confirmed: Boolean) {
    val inst = InstrumentationRegistry.getInstrumentation()
    val app = inst.targetContext
    check(app.standardBackupTrialEnabled() && Build.MODEL == "SM-X936B" &&
        InstrumentationRegistry.getArguments().getString("craftplanStandardTabletQa") == "true")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val activity = inst.startActivitySync(Intent(app, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
    try {
        lateinit var state: PortableBackupUiState
        inst.runOnMainSync {
            val startup = PortableBackupStartup { backup.reconcileZip64CandidatePublication() }
            state = PortableBackupUiState(app, scope, backupStore = { backup }, mayStart = { true },
                pausePhotoRefresh = {}, operationEnded = {}, wideCandidate = true, startupGate = { startup })
            activity.setContent { MaterialTheme { PortableBackupDialog(state, onDismiss = {}) } }
        }
        fun find(id: Int): AccessibilityNodeInfo? {
            if (Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache()
            val root = inst.uiAutomation.rootInActiveWindow ?: return null
            val label = app.getString(id)
            val nodes = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            while (nodes.isNotEmpty()) {
                val node = nodes.removeFirst()
                if (node.isVisibleToUser && node.packageName?.toString() == app.packageName &&
                    (node.text?.toString() == label || node.contentDescription?.toString() == label)) return node
                for (i in 0 until node.childCount) node.getChild(i)?.let(nodes::add)
            }
            return null
        }
        fun await(test: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 8_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (test()) return
                SystemClock.sleep(80)
            }
            fail("Timed out waiting for direct restore dialog")
        }
        fun clickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
            var n = node
            while (!n.isClickable && n.parent != null) n = checkNotNull(n.parent)
            return n
        }
        val wanted = if (confirmed) R.string.backup_restored else R.string.backup_direct_restore_not_done
        val other = if (confirmed) R.string.backup_direct_restore_not_done else R.string.backup_restored
        val acknowledge = R.string.backup_direct_restore_acknowledge
        await { find(wanted) != null && find(acknowledge)?.let { clickable(it).isEnabled } == true }
        assertNull(find(other))
        await { find(R.string.backup_close)?.let { clickable(it).isEnabled } == true }
        inst.runOnMainSync { assertFalse(state.canOpenDirectRestore) }

        val hit = Rect().also(clickable(checkNotNull(find(acknowledge)))::getBoundsInScreen)
        assertFalse(hit.isEmpty)
        val time = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action,
                hit.exactCenterX(), hit.exactCenterY(), 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(inst.uiAutomation.injectInputEvent(event, true))
            } finally { event.recycle() }
        }
        await {
            var checked = false
            inst.runOnMainSync { checked = state.canOpenDirectRestore && state.directRestoreResult == null }
            checked && find(acknowledge) == null && find(wanted) == null
        }
    } finally {
        scope.cancel()
        inst.runOnMainSync { activity.finish() }
        inst.waitForIdleSync()
    }
}
