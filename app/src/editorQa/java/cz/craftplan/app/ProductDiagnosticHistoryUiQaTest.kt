package cz.craftplan.app

import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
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

    @Test
    fun settingsPhotoQualityButtonsHaveDistinctVisibleBounds() {
        check(InstrumentationRegistry.getArguments().getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        val app = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        var geometry = "settings quality nodes not located"
        try {
            await("open CraftPlan settings") { clickNode(app.getString(R.string.editor_settings)) }
            var lastScroll = SystemClock.uptimeMillis()
            var scrolls = 0
            await("both photo quality buttons visible in CraftPlan settings") {
                val tree = nodes().filter { it.packageName?.toString() == app.packageName }
                fun button(tag: String) = tree.firstOrNull {
                    it.isVisibleToUser && (it.viewIdResourceName == tag ||
                        it.extras.getString("androidx.compose.ui.semantics.testTag") == tag)
                }
                val top = button("settings_camera_quality")
                val bottom = button("settings_import_quality")
                if (top == null || bottom == null) {
                    if (scrolls < 2 && SystemClock.uptimeMillis() - lastScroll > 600) {
                        if (tree.firstOrNull { it.isVisibleToUser && it.isScrollable }?.performAction(
                                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                            ) == true) scrolls++
                        lastScroll = SystemClock.uptimeMillis()
                    }
                    false
                } else {
                    val topBounds = Rect().also(top::getBoundsInScreen)
                    val bottomBounds = Rect().also(bottom::getBoundsInScreen)
                    val minGap = (6 * app.resources.displayMetrics.density).toInt()
                    val gap = bottomBounds.top - topBounds.bottom
                    geometry = "camera=$topBounds import=$bottomBounds gapPx=$gap requiredPx=$minGap"
                    Log.i("CraftPlanQualityQa", geometry)
                    assertTrue(geometry, !topBounds.isEmpty && !bottomBounds.isEmpty && gap >= minGap)
                    true
                }
            }
        } catch (failure: AssertionError) {
            captureQualityFailure(geometry)
            throw failure
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    private fun captureQualityFailure(geometry: String) {
        // This method is called only from the guarded disposable emulator test.
        val automation = instrumentation.uiAutomation
        runCatching {
            val command = "screencap -p /data/local/tmp/craftplan-quality-qa.png"
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
        }
        runCatching {
            val tree = nodes().joinToString("\n", prefix = "$geometry\n") { node ->
                val bounds = Rect().also(node::getBoundsInScreen)
                val tag = node.extras.getString("androidx.compose.ui.semantics.testTag")
                "pkg=${node.packageName} visible=${node.isVisibleToUser} bounds=$bounds tag=$tag " +
                    "id=${node.viewIdResourceName} " +
                    "text=${node.text} description=${node.contentDescription}"
            }
            val (output, input) = automation.executeShellCommandRw("dd of=/data/local/tmp/craftplan-quality-qa.txt")
            ParcelFileDescriptor.AutoCloseInputStream(output).use { response ->
                ParcelFileDescriptor.AutoCloseOutputStream(input).bufferedWriter().use { it.write(tree) }
                response.readBytes()
            }
        }
    }

    private fun clickNode(label: String): Boolean {
        val app = instrumentation.targetContext.packageName
        val window = nodes().filter { it.packageName?.toString() == app }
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
