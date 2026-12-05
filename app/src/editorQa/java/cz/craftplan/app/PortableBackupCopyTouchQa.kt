package cz.craftplan.app

import android.app.Application
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID

/** Real Home/Settings and real touch coordinates resolved exclusively from the
 * isolated app or an exact synthetic download in the trusted system picker. */
internal suspend fun exerciseWideBackupCopyTouch(
    storage: DocumentStorage,
    checkpoint: PortableBackupCopyAttempt,
    archive: File?,
    restartedWithCommit: Boolean? = null,
    expectedTreeTrash: Boolean = false,
    expectedCounts: List<Int>? = null,
    expectedWithoutTrash: Boolean = false,
    expectedRestoreNotice: Int? = null,
    expectedRepeatRestoreNotice: Int? = null,
    beforeRestore: suspend () -> Unit = {},
    checkCopied: suspend () -> Unit,
) {
    val inst = InstrumentationRegistry.getInstrumentation()
    val app = inst.targetContext.applicationContext as Application
    check(app.wideBackupEnabled() && Build.MODEL == "SM-X936B" &&
        InstrumentationRegistry.getArguments().getString("craftplanCopyTouchQa") == "true")
    check((archive == null) == (restartedWithCommit != null))
    if (restartedWithCommit != null) {
        check(InstrumentationRegistry.getArguments().getString("craftplanCandidateCopyKillQa") == "true")
        check(checkpoint.read() != null)
    }
    val resolver = app.contentResolver
    val name = "CraftPlan-QA-" + UUID.randomUUID().toString() + ".zip"
    var media = if (archive == null) null else checkNotNull(resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, PortableBackupAndroidDocuments.ZIP_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
    var activity: MainActivity? = null
    val owners = ViewModelStore()
    try {
        if (archive != null) {
            val row = checkNotNull(media)
            android.os.ParcelFileDescriptor.AutoCloseOutputStream(
                checkNotNull(resolver.openFileDescriptor(row, "w"))
            ).use { out ->
                archive.inputStream().use { check(it.copyTo(out) == archive.length()) }
                out.fd.sync()
            }
            check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null, null) == 1)
        }
        val launched = inst.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        activity = launched
        inst.runOnMainSync {
            val state = PhotoEditorState(app, storage.synthetic, storage, copyCheckpointOverride = checkpoint)
            owners.put("isolated-copy-touch", state)
            launched.setContent {
                MaterialTheme {
                    OrganizationHome(state, Modifier, onCapture = {}, onBuiltInCapture = {}, onCameraSeries = {},
                        onStopCameraWait = {})
                }
            }
        }
        val automation = inst.uiAutomation
        fun findNode(text: String, picker: Boolean = false): AccessibilityNodeInfo {
            val deadline = SystemClock.uptimeMillis() + 15_000
            var lastPackage: String? = null
            while (SystemClock.uptimeMillis() < deadline) {
                if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
                val root = automation.rootInActiveWindow
                val pkg = root?.packageName?.toString()
                lastPackage = pkg
                val accepted = if (picker) {
                    pkg in setOf("com.android.documentsui", "com.google.android.documentsui") &&
                        app.packageManager.getApplicationInfo(checkNotNull(pkg), 0).flags and
                        (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                } else pkg == app.packageName
                if (root != null && accepted) {
                    val nodes = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
                    while (nodes.isNotEmpty()) {
                        val node = nodes.removeFirst()
                        val match = node.text?.toString() == text || node.contentDescription?.toString() == text
                        if (match && node.isVisibleToUser && node.packageName?.toString() == pkg) {
                            if (!Rect().also(node::getBoundsInScreen).isEmpty) return node
                        }
                        for (i in 0 until node.childCount) node.getChild(i)?.let(nodes::add)
                    }
                }
                SystemClock.sleep(120)
            }
            error("Expected exact visible QA item '$text' in ${if (picker) "system picker" else "QA app"}; active package=$lastPackage")
        }
        fun find(text: String): Rect = Rect().also(findNode(text)::getBoundsInScreen)
        fun selectExactPickerRow() {
            var node: AccessibilityNodeInfo? = findNode(name, picker = true)
            val trusted = node?.packageName?.toString()
            while (node != null && node.packageName?.toString() == trusted) {
                if (node.isVisibleToUser && node.isEnabled && node.isClickable &&
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                    check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        "Trusted picker did not dispatch the exact synthetic file row"
                    }
                    return
                }
                node = node.parent
            }
            error("Synthetic picker row had no actionable ancestor")
        }
        fun tap(bounds: Rect) {
            val now = SystemClock.uptimeMillis()
            for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, bounds.exactCenterX(),
                    bounds.exactCenterY(), 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    check(automation.injectInputEvent(event, true))
                } finally { event.recycle() }
            }
        }
        fun tapLabel(id: Int) = tap(find(app.getString(id)))
        tapLabel(R.string.organization_menu)
        tapLabel(R.string.editor_settings)
        tapLabel(R.string.backup_settings)
        if (expectedRestoreNotice != null) {
            check(archive != null && restartedWithCommit == null)
            suspend fun restoreFromVisibleDialog(notice: Int, before: suspend () -> Unit) {
                tapLabel(R.string.backup_restore)
                selectExactPickerRow()
                find(app.getString(R.string.backup_restore_confirmation_title))
                if (expectedWithoutTrash) find(app.getString(R.string.backup_trash_restore_caveat))
                before()
                tapLabel(R.string.backup_restore_now)
                find(app.getString(notice))
                checkCopied()
            }
            restoreFromVisibleDialog(expectedRestoreNotice, beforeRestore)
            // Both actions use the same onscreen dialog and exact same ZIP.
            // Recreating the Activity here would test focus/transition timing,
            // not the refusal to replace an already restored workspace.
            expectedRepeatRestoreNotice?.let { restoreFromVisibleDialog(it, checkCopied) }
            return
        }
        if (restartedWithCommit == null) {
            tapLabel(R.string.backup_import_copy)
            selectExactPickerRow()
            if (expectedCounts != null) {
                check(expectedCounts.size == 5)
                find(app.getString(R.string.backup_import_copy_summary, *expectedCounts.toTypedArray()))
            } else if (expectedTreeTrash) {
                find(app.getString(R.string.backup_import_copy_summary, 1, 1, 1, 1, 1))
                find(app.getString(R.string.backup_import_copy_trash, 1, 1, 1))
            } else {
                find(app.getString(R.string.backup_import_copy_summary, 0, 0, 0, 1, 1))
            }
            if (expectedWithoutTrash) find(app.getString(R.string.backup_trash_omitted))
            check(checkpoint.read() == null) // No confirmation or write at preflight.
            // Preflight already owns a verified private copy. Remove the exact
            // temporary public row before a test can kill this process.
            check(resolver.delete(checkNotNull(media), null, null) == 1)
            media = null
            tapLabel(R.string.backup_import_copy_confirm)
        }
        if (restartedWithCommit == false) {
            find(app.getString(R.string.backup_import_copy_not_done))
        } else {
            val photoCount = expectedCounts?.get(3) ?: 1
            val nodeCount = expectedCounts?.take(3)?.sum() ?: if (expectedTreeTrash) 3 else 0
            find(app.getString(R.string.backup_import_copy_done, photoCount, nodeCount))
        }
        checkCopied()
        tapLabel(R.string.backup_import_copy_acknowledge)
        find(app.getString(R.string.backup_import_copy))
    } finally {
        try {
            inst.runOnMainSync { owners.clear(); activity?.finish() }
            val deadline = SystemClock.uptimeMillis() + 5_000
            var destroyed = activity == null
            while (!destroyed && SystemClock.uptimeMillis() < deadline) {
                inst.runOnMainSync { destroyed = activity?.isDestroyed != false }
                if (!destroyed) SystemClock.sleep(30)
            }
            check(destroyed) { "Isolated Activity did not finish" }
        } finally {
            media?.let { check(resolver.delete(it, null, null) == 1) }
        }
    }
}
