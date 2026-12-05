package cz.craftplan.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry

internal fun exerciseTreeTrashUserControls(
    context: Context, storage: DocumentStorage, customer: OrganizationNode,
    first: OrganizationNode, second: OrganizationNode,
) {
    val inst = InstrumentationRegistry.getInstrumentation()
    val app = context.applicationContext as Application
    check(app.wideBackupEnabled() && Build.MODEL == "SM-X936B")
    val owners = ViewModelStore()
    val launched = inst.startActivitySync(Intent(app, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
    try {
        lateinit var observer: PhotoEditorState
        inst.runOnMainSync {
            val state = PhotoEditorState(app, storage.synthetic, storage)
            observer = PhotoEditorState(app, storage.synthetic, storage)
            owners.put("isolated-trash-visible", state)
            owners.put("isolated-trash-observer", observer)
            state.restoreOrganizationLocation(true, customer.id)
            observer.restoreOrganizationLocation(true, first.id)
            state.refreshImports()
            observer.watchTreeTrashChanges()
            launched.setContent {
                MaterialTheme {
                    OrganizationHome(state, Modifier, onCapture = {}, onBuiltInCapture = {}, onCameraSeries = {},
                        onStopCameraWait = {})
                }
            }
        }
        val automation = inst.uiAutomation
        fun find(text: String, hasAction: Int = 0): AccessibilityNodeInfo? {
            if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
            val root = automation.rootInActiveWindow ?: return null
            val pending = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                if (!node.refresh()) continue
                if (node.isVisibleToUser && node.packageName?.toString() == app.packageName &&
                    (node.text?.toString() == text || node.contentDescription?.toString() == text)) {
                    if (hasAction == 0) return node
                    var candidate: AccessibilityNodeInfo? = node
                    while (candidate != null) {
                        if (candidate.isEnabled && (if (hasAction == AccessibilityNodeInfo.ACTION_LONG_CLICK)
                                candidate.isLongClickable else candidate.isClickable)) return candidate
                        candidate = candidate.parent
                    }
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
            }
            return null
        }
        fun wait(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(120)
            }
            error("Timed out: $label")
        }
        fun click(label: String, long: Boolean = false) = wait(label) {
            val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
            find(label, hasAction = action)?.performAction(action) == true
        }
        fun clickLabel(id: Int) = click(app.getString(id))
        fun observe(hidesFirst: Boolean) = wait("independent organization state refreshed") {
            var done = false
            inst.runOnMainSync {
                val list = observer.organizationNodes
                done = list != null && list.any { it.id == first.id } != hidesFirst &&
                    observer.organizationNodeId == customer.id
            }
            done
        }
        click(checkNotNull(first.name), long = true)
        click(checkNotNull(second.name))
        clickLabel(R.string.organization_selection_actions)
        clickLabel(R.string.organization_trash_move)
        wait("branch confirmation") { find(app.getString(R.string.organization_trash_confirm_branches, 2)) != null }
        clickLabel(R.string.organization_trash_move)
        observe(hidesFirst = true)
        wait("both removed from active list") {
            find(checkNotNull(first.name)) == null && find(checkNotNull(second.name)) == null
        }
        clickLabel(R.string.organization_back)
        clickLabel(R.string.organization_back)
        clickLabel(R.string.organization_menu)
        clickLabel(R.string.organization_trash)
        val label = app.getString(R.string.organization_trash_branch_label,
            app.getString(R.string.organization_trash_type_job), checkNotNull(first.name))
        wait("named first branch in the common Trash") { find(label) != null }
        wait("original location shown") {
            find(app.getString(R.string.organization_trash_original_path, checkNotNull(customer.name))) != null
        }
        // Find the semantic action attached to this exact branch, not the
        // bulk photo button or the adjacent branch's identical visible text.
        click(app.getString(R.string.organization_trash_restore_named, label))
        observe(hidesFirst = false)
        wait("restored branch disappears from Trash") { find(label) == null }
    } finally {
        inst.runOnMainSync { owners.clear(); launched.finishAndRemoveTask() }
        inst.waitForIdleSync()
    }
}
