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
    first: OrganizationNode, second: OrganizationNode, protectedPhoto: PhotoId, previewMixed: Boolean = false,
    confirmMixed: Boolean = false, resumeMixed: Boolean = false, emptyAll: Boolean = false,
) {
    val inst = InstrumentationRegistry.getInstrumentation()
    val app = context.applicationContext as Application
    check(app.wideBackupEnabled() && Build.MODEL == "SM-X936B")
    val owners = ViewModelStore()
    fun launchWindow() = inst.startActivitySync(Intent(app, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
    val editingWindow = launchWindow()
    var listWindow: MainActivity? = null
    try {
        lateinit var editor: PhotoEditorState
        inst.runOnMainSync {
            editor = PhotoEditorState(app, storage.synthetic, storage)
            owners.put("isolated-trash-editor", editor)
            editor.openPhoto(protectedPhoto)
        }
        val launched = launchWindow().also { listWindow = it }
        check(launched !== editingWindow && launched.taskId != editingWindow.taskId)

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
        fun editorWhen(label: String, condition: () -> Boolean) = wait(label) {
            var ready = false
            inst.runOnMainSync { ready = condition() }
            ready
        }
        editorWhen("second activity loaded the cvičná photo") {
            editor.currentPhoto?.id == protectedPhoto && editor.photo != null && !editor.openingPhoto
        }
        inst.runOnMainSync {
            editor.openValue(editor.scene.dimensions.single())
            editor.valueDraft = checkNotNull(editor.valueDraft).type("597 mm")
            check(editor.saveStatus == DocumentSaveStatus.EDITING)
        }
        click(checkNotNull(first.name), long = true)
        click(checkNotNull(second.name))
        clickLabel(R.string.organization_selection_actions)
        clickLabel(R.string.organization_trash_move)
        wait("branch confirmation") { find(app.getString(R.string.organization_trash_confirm_branches, 2)) != null }
        clickLabel(R.string.organization_trash_move)
        wait("uncommitted edit blocks Trash in the other activity") {
            find(app.getString(R.string.organization_trash_close_editor)) != null
        }
        inst.runOnMainSync {
            check(editor.valueDraft?.input == "597 mm")
            check(editor.confirmValue())
        }
        editorWhen("exact edited value saved before close") {
            editor.saveStatus == DocumentSaveStatus.SAVED && !editor.hasUnsavedChanges
        }
        inst.runOnMainSync { editor.closePhoto() }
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
        if (previewMixed) {
            click(app.getString(R.string.organization_trash_choose_named, label))
            click(app.getString(R.string.organization_trash_photo, 1))
            clickLabel(R.string.organization_trash_open_purge_preview)
            wait("read-only warning and exact mixed selection") {
                find(app.getString(if (confirmMixed) R.string.organization_trash_purge_confirm_warning
                    else R.string.organization_trash_purge_preview_warning)) != null &&
                    find(app.getString(R.string.organization_trash_purge_preview_counts, 1, 2)) != null
            }
            clickLabel(R.string.organization_trash_purge_back)
            wait("original branch remains in Trash after preview") {
                find(label) != null && find("✓  " + app.getString(R.string.organization_trash_photo, 1)) != null
            }
            if (emptyAll) {
                // Starting with only one branch checked must still preview all items.
                clickLabel(R.string.organization_trash_empty_all)
                wait("empty all gives a separate exact preview including the unchecked branch") {
                    find(app.getString(R.string.organization_trash_purge_preview_counts, 2, 2)) != null &&
                        find(app.getString(R.string.organization_trash_empty_all)) != null
                }
                clickLabel(R.string.organization_trash_purge_back)
                wait("cancel retains items and previous selected subset") {
                    find(label) != null && find("✓  " + app.getString(R.string.organization_trash_photo, 1)) != null
                }
                clickLabel(R.string.organization_trash_empty_all)
                clickLabel(R.string.organization_trash_purge_confirm)
                wait("only explicit confirmation empties the Trash") {
                    find(app.getString(R.string.organization_trash_purge_complete)) != null &&
                        find(app.getString(R.string.organization_trash_empty)) != null &&
                        find(app.getString(R.string.organization_trash_empty_all)) == null
                }
                return
            }
            if (confirmMixed) {
                val otherLabel = app.getString(R.string.organization_trash_branch_label,
                    app.getString(R.string.organization_trash_type_job), checkNotNull(second.name))
                clickLabel(R.string.organization_trash_open_purge_preview)
                clickLabel(R.string.organization_trash_purge_confirm)
                if (resumeMixed) {
                    wait("do not claim a file cleanup that failed") {
                        find(app.getString(R.string.organization_trash_purge_pending)) != null &&
                            find(app.getString(R.string.organization_trash_purge_complete)) == null
                    }
                    wait("removed photograph is unconfirmed and remaining photograph is listed separately") {
                        find(app.getString(R.string.organization_trash_purge_progress_file, 1,
                            app.getString(R.string.organization_trash_file_unconfirmed))) != null &&
                            find(app.getString(R.string.organization_trash_purge_progress_file, 2,
                                app.getString(R.string.organization_trash_file_waiting))) != null
                    }
                    clickLabel(R.string.organization_trash_purge_resume)
                }
                wait("confirmed mixed purge only") {
                    find(app.getString(R.string.organization_trash_purge_complete)) != null &&
                        find(label) == null && find(otherLabel) != null
                }
                return
            }
            clickLabel(R.string.organization_trash_restore_selected_photos)
            wait("bulk photo undo leaves the selected job in Trash") {
                find(label) != null && find("✓  " + app.getString(R.string.organization_trash_photo, 1)) == null &&
                    find(app.getString(R.string.organization_trash_restored)) != null
            }
        }
        // Find the semantic action attached to this exact branch, not the
        // bulk photo button or the adjacent branch's identical visible text.
        click(app.getString(R.string.organization_trash_restore_named, label))
        observe(hidesFirst = false)
        wait("restored branch disappears from Trash") { find(label) == null }
    } finally {
        inst.runOnMainSync { owners.clear(); listWindow?.finishAndRemoveTask(); editingWindow.finishAndRemoveTask() }
        inst.waitForIdleSync()
    }
}
