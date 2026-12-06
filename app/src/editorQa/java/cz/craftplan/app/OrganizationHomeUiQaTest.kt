package cz.craftplan.app

import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test

class OrganizationHomeUiQaTest {
    @Test
    fun homeControlsAndBothPhotoSettingsRoutes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        check(BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        check(
            (args.getString("craftplanDisposableQa") == "true" && Build.HARDWARE in setOf("ranchu", "goldfish")) ||
                (args.getString("craftplanIsolatedTabletQa") == "true" && app.packageName == "cz.craftplan.app.m2qa"),
        )
        val activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            fun findLabel(label: String, byDescription: Boolean = false): AccessibilityNodeInfo? {
                val automation = instrumentation.uiAutomation
                if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
                val root = automation.rootInActiveWindow ?: return null
                val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
                while (queue.isNotEmpty()) {
                    val node = queue.removeFirst()
                    if (!node.refresh()) continue
                    val text = if (byDescription) node.contentDescription else node.text
                    if (node.isVisibleToUser && node.packageName?.toString() == app.packageName && text?.toString() == label) {
                        return node
                    }
                    for (n in 0 until node.childCount) node.getChild(n)?.let(queue::add)
                }
                return null
            }
            fun waitFor(label: String, condition: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 8_000
                while (SystemClock.uptimeMillis() < deadline) {
                    if (condition()) return
                    SystemClock.sleep(120)
                }
                error("Timed out: " + label)
            }
            fun awaitLabel(label: String, byDescription: Boolean = false): AccessibilityNodeInfo {
                var node: AccessibilityNodeInfo? = null
                waitFor(label) { findLabel(label, byDescription).also { node = it } != null }
                return checkNotNull(node)
            }
            fun await(id: Int, byDescription: Boolean = false) = awaitLabel(app.getString(id), byDescription)
            fun clickLabel(label: String, byDescription: Boolean = false) = waitFor(label) {
                var node = findLabel(label, byDescription) ?: return@waitFor false
                while (!node.isClickable) node = node.parent ?: return@waitFor false
                node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            fun click(id: Int, byDescription: Boolean = false) = clickLabel(app.getString(id), byDescription)
            fun source(id: Int) = app.getString(R.string.organization_gallery_show, app.getString(id))
            fun bounds(id: Int, byDescription: Boolean = false) = Rect().also {
                await(id, byDescription).getBoundsInScreen(it)
            }
            fun checkPhotoSettings() {
                await(R.string.organization_photo_settings)
                await(R.string.photo_quality_camera_default, byDescription = true)
                await(R.string.photo_quality_import_default, byDescription = true)
                click(R.string.photo_camera_type, byDescription = true)
                await(R.string.photo_camera_craftplan)
                await(R.string.photo_camera_phone)
                instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                await(R.string.photo_camera_type, byDescription = true)
            }
            val menu = bounds(R.string.organization_menu, byDescription = true)
            val gallery = bounds(R.string.organization_gallery, byDescription = true)
            val add = bounds(R.string.organization_add, byDescription = true)
            val repeat = bounds(R.string.organization_repeat, byDescription = true)
            assertTrue(menu.right < gallery.left)
            assertTrue(bounds(R.string.organization_jobs).bottom <= bounds(R.string.organization_drafts).top)
            assertTrue(add.right < repeat.left && add.centerY() == repeat.centerY())
            assertTrue(add.width() == repeat.width() && add.height() == repeat.height())
            assertTrue(findLabel(app.getString(R.string.organization_add)) == null)
            assertTrue(findLabel(app.getString(R.string.organization_repeat)) == null)
            assertTrue(add.top > bounds(R.string.organization_drafts).bottom)

            click(R.string.organization_add, byDescription = true)
            await(R.string.photo_camera_shoot)
            await(R.string.photo_camera_series_start)
            await(R.string.import_photo)
            await(R.string.organization_new_job)
            click(R.string.organization_photo_settings, byDescription = true)
            checkPhotoSettings()
            click(R.string.organization_back, byDescription = true)
            await(R.string.photo_camera_shoot)
            instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            await(R.string.organization_add, byDescription = true)

            click(R.string.organization_menu, byDescription = true)
            click(R.string.organization_trash)
            await(R.string.organization_trash)
            await(android.R.string.cancel)
            click(android.R.string.cancel)
            click(R.string.organization_menu, byDescription = true)
            click(R.string.editor_settings)
            await(R.string.backup_settings)
            click(R.string.organization_photo_settings)
            checkPhotoSettings()
            click(R.string.organization_back, byDescription = true)
            await(R.string.backup_settings)
            click(R.string.dimension_move_done)

            click(R.string.organization_menu, byDescription = true)
            await(R.string.organization_home)
            click(R.string.organization_photo_settings)
            checkPhotoSettings()
            click(R.string.organization_back, byDescription = true)
            click(R.string.organization_home)
            click(R.string.organization_gallery, byDescription = true)
            await(R.string.organization_gallery)
            clickLabel(source(R.string.organization_all_photos))
            click(R.string.organization_drafts)
            awaitLabel(source(R.string.organization_drafts))

            fun modeLabel(id: Int) = app.getString(R.string.organization_view_mode, app.getString(id))
            val modes = listOf(R.string.organization_view_large, R.string.organization_view_small,
                R.string.organization_view_list, R.string.organization_view_names)
            var foundMode: Int? = null
            waitFor("initial gallery display mode") {
                foundMode = modes.firstOrNull { findLabel(modeLabel(it), byDescription = true) != null }
                foundMode != null
            }
            val initialMode = checkNotNull(foundMode)
            val chosenMode = modes.first { it != initialMode }
            clickLabel(modeLabel(initialMode), byDescription = true)
            click(chosenMode)
            awaitLabel(modeLabel(chosenMode), byDescription = true)
            awaitLabel(source(R.string.organization_drafts))
            clickLabel(source(R.string.organization_drafts))
            click(R.string.organization_jobs_folders)
            awaitLabel(source(R.string.organization_jobs_folders))
            await(R.string.organization_new_customer)
            awaitLabel(modeLabel(chosenMode), byDescription = true)
            click(R.string.organization_back)
            await(R.string.organization_jobs)
            // Application-wide mode is shared with the home screen. Restore
            // the isolated app's prior preference at the end of the check.
            clickLabel(modeLabel(chosenMode), byDescription = true)
            click(initialMode)
            awaitLabel(modeLabel(initialMode), byDescription = true)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }
}
