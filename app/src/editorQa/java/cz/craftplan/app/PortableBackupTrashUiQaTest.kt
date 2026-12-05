package cz.craftplan.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

class PortableBackupTrashUiQaTest {
    @Test
    fun warnsAndRemembersExplicitTrashChoiceWhenOpeningAnotherDialog() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        check(BuildConfig.DEBUG && Build.MODEL == "SM-X936B" && app.packageName == "cz.craftplan.app.m2qa")
        check(InstrumentationRegistry.getArguments().getString("craftplanTrashScopeQa") == "true")
        val key = "trash-scope-qa-${UUID.randomUUID()}"
        val preferences = app.getSharedPreferences(key, Context.MODE_PRIVATE)
        val activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        fun openDialog(): PortableBackupUiState {
            lateinit var state: PortableBackupUiState
            instrumentation.runOnMainSync {
                state = PortableBackupUiState(app, scope, backupStore = { error("Must not open storage") },
                    mayStart = { true }, pausePhotoRefresh = {}, operationEnded = {},
                    wideCandidate = true, trashOptionsOverride = preferences)
                activity.setContent { MaterialTheme { PortableBackupDialog(state, onDismiss = {}) } }
            }
            return state
        }
        fun waitFor(label: Int, click: Boolean = false): AccessibilityNodeInfo {
            val text = app.getString(label)
            val deadline = SystemClock.uptimeMillis() + 10_000
            val observations = linkedSetOf<String>()
            while (SystemClock.uptimeMillis() < deadline) {
                val automation = instrumentation.uiAutomation
                if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
                val root = automation.rootInActiveWindow
                val nodes = ArrayDeque<AccessibilityNodeInfo>()
                if (root != null) nodes.add(root)
                while (nodes.isNotEmpty()) {
                    val node = nodes.removeFirst()
                    if (node.packageName?.toString() == app.packageName) {
                        val match = node.text?.contains(text) == true || node.contentDescription?.contains(text) == true
                        if (match || node.className?.toString() == "android.widget.Switch") {
                            observations += "role=${node.className} match=$match textLength=${node.text?.length} " +
                                "descriptionLength=${node.contentDescription?.length} visible=${node.isVisibleToUser} " +
                                "enabled=${node.isEnabled} checkable=${node.isCheckable} clickable=${node.isClickable} " +
                                "actions=${node.actionList.map { it.id }} " +
                                "parentActions=${node.parent?.actionList?.map { it.id }}"
                        }
                    }
                    if (node.isVisibleToUser && node.packageName?.toString() == app.packageName &&
                        (node.text?.toString() == text || node.contentDescription?.toString() == text)) {
                        if (!click) return node
                        // Compose can expose the visible label as a separate TextView.
                        // On this tablet the immediate parent owns the actual switch action.
                        listOfNotNull(node, node.parent).firstOrNull { target ->
                            target.isVisibleToUser && target.isEnabled &&
                                target.packageName?.toString() == app.packageName &&
                                target.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                        }?.let { return it }
                    }
                    for (n in 0 until node.childCount) node.getChild(n)?.let(nodes::add)
                }
                SystemClock.sleep(120)
            }
            error("Expected visible dialog entry $text; observation=$observations")
        }
        try {
            val first = openDialog()
            waitFor(R.string.backup_trash_included)
            assertFalse(preferences.contains("include_trash"))
            assertTrue(waitFor(R.string.backup_include_trash_option, click = true)
                .performAction(AccessibilityNodeInfo.ACTION_CLICK))
            waitFor(R.string.backup_trash_omitted)
            instrumentation.runOnMainSync { assertFalse(first.includeTrash) }
            val reopened = openDialog()
            waitFor(R.string.backup_trash_omitted)
            instrumentation.runOnMainSync { assertFalse(reopened.includeTrash) }
            assertTrue(waitFor(R.string.backup_include_trash_option, click = true)
                .performAction(AccessibilityNodeInfo.ACTION_CLICK))
            waitFor(R.string.backup_trash_included)
            assertTrue(preferences.getBoolean("include_trash", false))
        } finally {
            scope.cancel()
            instrumentation.runOnMainSync { activity.finish() }
            app.deleteSharedPreferences(key)
        }
    }
}
