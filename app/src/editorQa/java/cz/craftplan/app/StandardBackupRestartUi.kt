package cz.craftplan.app

import android.app.UiAutomation
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/** Do not interact with anything outside the exact isolated test package. */
internal class StandardBackupRestartUi(private val automation: UiAutomation, private val context: Context) {
    private fun visibleNodes(): List<AccessibilityNodeInfo>? {
        if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
        val root = automation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != context.packageName) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        val visible = mutableListOf<AccessibilityNodeInfo>()
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.packageName?.toString() != context.packageName) continue
            if (node.isVisibleToUser) visible.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
        }
        return visible
    }

    private fun matches(node: AccessibilityNodeInfo, text: String): Boolean =
        node.text?.toString() == text || node.contentDescription?.toString() == text

    fun await(label: Int, enabled: Boolean = false): AccessibilityNodeInfo = await(context.getString(label), enabled)

    fun await(text: String, enabled: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            visibleNodes()?.firstOrNull { matches(it, text) && (!enabled || it.isEnabled) }?.let { return it }
            SystemClock.sleep(70)
        }
        error("Unable to find expected isolated QA control: $text")
    }

    fun assertAbsent(vararg labels: Int) {
        val nodes = checkNotNull(visibleNodes()) { "Expected active isolated app window" }
        for (label in labels) {
            val text = context.getString(label)
            check(nodes.none { matches(it, text) }) { "Write/navigation control was visible during failed startup: $text" }
        }
    }

    fun click(label: Int) {
        var node: AccessibilityNodeInfo? = await(label)
        while (node != null && node.packageName?.toString() == context.packageName) {
            if (node.isVisibleToUser && node.isEnabled && node.isClickable &&
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                return
            }
            node = node.parent
        }
        error("Expected an actionable control in the isolated QA package: ${context.getString(label)}")
    }
}
