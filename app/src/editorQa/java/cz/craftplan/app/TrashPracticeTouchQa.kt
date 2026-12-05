package cz.craftplan.app

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking

/** Open the normal launcher and its menu. No Activity setContent override or injected fixture. */
internal fun exerciseTrashPracticeFromNormalEntry() {
    val inst = InstrumentationRegistry.getInstrumentation()
    val app = inst.targetContext
    check(Build.MODEL == "SM-X936B" && app.wideBackupEnabled() &&
        InstrumentationRegistry.getArguments().getString("craftplanIsolatedTabletQa") == "true")
    val main = inst.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    val automation = inst.uiAutomation
    fun find(label: String, click: Boolean = false): AccessibilityNodeInfo? {
        if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
        val root = automation.rootInActiveWindow ?: return null
        val nodes = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (nodes.isNotEmpty()) {
            val node = nodes.removeFirst()
            if (!node.refresh()) continue
            if (node.isVisibleToUser && node.packageName?.toString() == app.packageName &&
                (node.text?.toString() == label || node.contentDescription?.toString() == label)
            ) {
                if (!click) return node
                var ancestor: AccessibilityNodeInfo? = node
                while (ancestor != null) {
                    if (ancestor.isEnabled && ancestor.isClickable) return ancestor
                    ancestor = ancestor.parent
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let(nodes::add)
        }
        return null
    }
    fun wait(label: String, done: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < end) {
            if (done()) return
            SystemClock.sleep(120)
        }
        error("Timed out: $label")
    }
    fun press(label: String) = wait(label) {
        find(label, click = true)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }
    fun pressId(id: Int) = press(app.getString(id))
    try {
        pressId(R.string.organization_menu)
        pressId(R.string.trash_practice_title)
        wait("cvičný Koš declares automatic deletion off") {
            find(app.getString(R.string.trash_practice_automatic_off)) != null &&
                find(app.getString(R.string.trash_practice_description)) != null
        }
        val workspace = TrashPracticeStorage.open(app)
        check(workspace.backup?.canConfirmFixtureTrashPurge == true)
        check(AppDocumentStorage.get(app).backup?.canConfirmFixtureTrashPurge == false)
        val org = checkNotNull(workspace.organization)
        val prior = runBlocking { org.nodes().mapTo(hashSetOf()) { it.id } }
        pressId(R.string.trash_practice_add)
        lateinit var job: OrganizationNode
        wait("practice sample visible") {
            val fresh = runBlocking { org.nodes().firstOrNull { it.kind == OrganizationKind.JOB && it.id !in prior } }
            if (fresh == null) false else {
                job = fresh
                find(app.getString(R.string.trash_practice_move_job, fresh.name), click = true) != null
            }
        }
        val label = checkNotNull(job.name)
        val move = app.getString(R.string.trash_practice_move_job, label)
        val row = app.getString(R.string.organization_trash_branch_label,
            app.getString(R.string.organization_trash_type_job), label)
        press(move)
        pressId(R.string.trash_practice_open_trash)
        press(app.getString(R.string.organization_trash_restore_named, row))
        wait("restored sample") { runBlocking { org.nodes().any { it.id == job.id } } }
        pressId(android.R.string.cancel)
        press(move)
        pressId(R.string.trash_practice_open_trash)
        press(app.getString(R.string.organization_trash_choose_named, row))
        pressId(R.string.organization_trash_open_purge_preview)
        wait("exact one-job one-photo scope") {
            find(app.getString(R.string.organization_trash_purge_preview_counts, 1, 1)) != null
        }
        pressId(R.string.organization_trash_purge_back)
        wait("back left the branch") { find(row) != null }
        pressId(R.string.organization_trash_open_purge_preview)
        pressId(R.string.organization_trash_purge_confirm)
        wait("practice job permanently removed") {
            find(app.getString(R.string.organization_trash_purge_complete)) != null && find(row) == null
        }
    } finally {
        // The practice Activity is normally on the same task as the launcher.
        inst.runOnMainSync { main.finishAndRemoveTask() }
    }
}
