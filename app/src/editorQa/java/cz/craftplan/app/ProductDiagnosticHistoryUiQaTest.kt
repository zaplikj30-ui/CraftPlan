package cz.craftplan.app

import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ProductDiagnosticHistoryUiQaTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun settingsCanPreviewAndDeleteOnlySelectedReportsWhileOff() {
        check(InstrumentationRegistry.getArguments().getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        val app = instrumentation.targetContext
        val directory = File(app.noBackupFilesDir, "editor-diagnostics")
        check(!directory.exists()) { "Expected disposable, unused history" }
        val store = ProductDiagnosticHistory(directory, syncDirectory = ::syncPrivateDirectory)
        fun seed(event: ProductEditorDiagnosticBuffer.Event) = store.save(ProductDiagnosticCapture(
            listOf(ProductEditorDiagnosticBuffer.Sample(event, 1_000_000L)), 0,
        )).first()
        val a = seed(ProductEditorDiagnosticBuffer.Event.UNDO_APPLIED)
        val b = seed(ProductEditorDiagnosticBuffer.Event.REDO_APPLIED)
        val activity = instrumentation.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try {
            fun label(res: Int) = app.getString(res)
            fun click(res: Int) = await("click ${label(res)}") { clickNode(label(res)) }

            click(R.string.editor_settings)
            await("camera and import quality buttons have a vertical gap") {
                val tree = nodes()
                fun button(res: Int) = tree.firstOrNull {
                    it.isVisibleToUser && it.isClickable && it.contentDescription?.toString() == label(res)
                }
                val top = button(R.string.photo_quality_camera_default)
                val bottom = button(R.string.photo_quality_import_default)
                if (top == null || bottom == null) {
                    tree.firstOrNull { it.isVisibleToUser && it.isScrollable }?.performAction(
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                    )
                    false
                } else {
                    val topBounds = Rect().also(top::getBoundsInScreen)
                    val bottomBounds = Rect().also(bottom::getBoundsInScreen)
                    val minGap = (6 * app.resources.displayMetrics.density).toInt()
                    bottomBounds.top - topBounds.bottom >= minGap
                }
            }
            nodes().firstOrNull { it.isVisibleToUser && it.isScrollable }
                ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            click(R.string.product_diagnostics_history)
            await("OFF visible") { nodes().any { it.text?.toString() == label(R.string.product_diagnostics_off) } }
            await("select one report") {
                val entry = nodes().firstOrNull {
                    it.isVisibleToUser && it.text?.toString()?.contains("události: 1") == true
                }
                entry != null && performClick(entry)
            }
            click(R.string.product_diagnostics_preview)
            await("only second report in the preview") {
                nodes().any { it.isVisibleToUser && it.text?.toString()?.contains("REDO_APPLIED") == true }
            }
            assertFalse(nodes().any { it.isVisibleToUser && it.text?.toString()?.contains("UNDO_APPLIED") == true })
            click(android.R.string.cancel)
            click(R.string.product_diagnostics_delete_selected)
            click(R.string.product_diagnostics_delete_confirm)
            await("only older report remains") { store.list() == listOf(a) }
            assertNotEquals(a.id, b.id)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
            check(directory.deleteRecursively())
        }
    }

    private fun clickNode(label: String): Boolean {
        val window = nodes()
        for (node in window) {
            if (node.isVisibleToUser && (node.text?.toString() == label ||
                    node.contentDescription?.toString() == label) && performClick(node)) return true
        }
        // Some compact screens need to show the bottom actions first.
        return false.also {
            if (window.none { it.isVisibleToUser && it.text?.toString() == label }) {
                window.firstOrNull { it.isVisibleToUser && it.isScrollable }?.performAction(
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                )
            }
        }
    }

    private fun performClick(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable && current.isEnabled &&
                current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = current.parent
        }
        return false
    }

    private fun nodes(): List<AccessibilityNodeInfo> {
        val automation = instrumentation.uiAutomation
        if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
        val root = automation.rootInActiveWindow ?: return emptyList()
        return buildList {
            fun visit(node: AccessibilityNodeInfo) {
                if (!node.refresh()) return
                add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
            }
            visit(root)
        }
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(120)
        }
        fail("Did not observe: $description")
    }
}
