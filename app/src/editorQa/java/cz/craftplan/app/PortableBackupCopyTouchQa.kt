package cz.craftplan.app

import android.app.Application
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Bundle
import android.os.ParcelFileDescriptor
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
    saveAndInspect: ((File) -> Unit)? = null,
    useRealMainActivity: Boolean = false,
    retainedLocalBackup: QaLocalBackupFile? = null,
    beforeCopy: suspend () -> Unit = {},
    checkCopied: suspend () -> Unit,
) {
    val inst = InstrumentationRegistry.getInstrumentation()
    val app = inst.targetContext.applicationContext as Application
    check((if (useRealMainActivity) {
        app.portableBackupTrialEnabled() && !app.wideBackupEnabled() && !BuildConfig.ENABLE_STRESS_TOOLS &&
            storage === AppDocumentStorage.get(app) && !checkNotNull(storage.backup).canConfirmFixtureTrashPurge
    } else app.wideBackupEnabled()) && Build.MODEL == "SM-X936B" &&
        InstrumentationRegistry.getArguments().getString("craftplanCopyTouchQa") == "true")
    check((archive == null) == (restartedWithCommit != null || saveAndInspect != null))
    if (restartedWithCommit != null) {
        check(InstrumentationRegistry.getArguments().getString("craftplanCandidateCopyKillQa") == "true")
        check(checkpoint.read() != null)
    }
    val resolver = app.contentResolver
    check(retainedLocalBackup == null || useRealMainActivity)
    val name = retainedLocalBackup?.name ?: "CraftPlan-QA-" + UUID.randomUUID().toString() + ".zip"
    var media = if (archive == null || retainedLocalBackup != null) null else checkNotNull(resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, PortableBackupAndroidDocuments.ZIP_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
    var activity: MainActivity? = null
    val owners = ViewModelStore()
    val prefs = saveAndInspect?.let { app.getSharedPreferences("portable_backup_options", 0) }
    val originalChoice = prefs?.takeIf { it.contains("include_trash") }?.getBoolean("include_trash", true)
    try {
        if (archive != null && media != null) {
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
        if (!useRealMainActivity) inst.runOnMainSync {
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
        fun findNode(text: String, picker: Boolean = false, enabled: Boolean = false): AccessibilityNodeInfo {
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
                        if (match && node.isVisibleToUser && node.packageName?.toString() == pkg &&
                            (!enabled || node.isEnabled)) {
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
            if (useRealMainActivity) {
                val originalFlags = automation.serviceInfo.flags
                try {
                    automation.serviceInfo = automation.serviceInfo.apply {
                        flags = originalFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    }
                    val picker = QaLocalDocumentPicker(app)
                    picker.enterDownloads()
                    retainedLocalBackup?.let { picker.enterExactDownloadsFolder(it.folder) }
                    picker.click(picker.waitNode("exact synthetic ZIP missing") { picker.exact(it, name) })
                } finally {
                    automation.serviceInfo = automation.serviceInfo.apply { flags = originalFlags }
                }
                return
            }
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
        if (saveAndInspect != null) {
            if (prefs?.getBoolean("include_trash", true) == true) {
                find(app.getString(R.string.backup_trash_included))
                tapLabel(R.string.backup_include_trash_option)
            }
            find(app.getString(R.string.backup_trash_omitted))
            tapLabel(R.string.backup_prepare)
            find(app.getString(R.string.backup_prepared))
            val local = File.createTempFile("verified-save-qa-", ".zip", app.cacheDir)
            try {
                saveExactLocalQaDocument(app, retainedLocalBackup ?: QaLocalBackupFile(name), local,
                    retain = retainedLocalBackup != null, launch = { tapLabel(R.string.backup_save) }) {
                    find(app.getString(R.string.backup_saved_verified))
                }
                val manifest = PortableBackupArchive.readImportedHistoryCandidate(local).cut
                val persisted = checkNotNull(VerifiedBackupSummary.decode(
                    app.getSharedPreferences("portable_backup_verified_save", 0)
                        .getString("last_verified_save", null),
                ))
                check(persisted.bytes == local.length() && persisted.photos == manifest.documents.size &&
                    persisted.includesTrash == manifest.includesTrash)
                val date = java.util.Date(persisted.verifiedAtMillis)
                val time = android.text.format.DateFormat.getDateFormat(app).format(date) + " " +
                    android.text.format.DateFormat.getTimeFormat(app).format(date)
                find(app.getString(R.string.backup_last_verified_summary, time,
                    android.text.format.Formatter.formatFileSize(app, persisted.bytes), persisted.photos))
                find(app.getString(if (persisted.includesTrash) R.string.backup_summary_with_trash
                    else R.string.backup_summary_without_trash))
                saveAndInspect(local)
                checkCopied()
            } finally {
                check(local.delete())
            }
            tapLabel(R.string.backup_close)
            return
        }
        if (expectedRestoreNotice != null) {
            check(archive != null && restartedWithCommit == null)
            suspend fun restoreFromVisibleDialog(notice: Int, before: suspend () -> Unit) {
                val restore = findNode(app.getString(R.string.backup_restore), enabled = true)
                tap(Rect().also(restore::getBoundsInScreen))
                selectExactPickerRow()
                find(app.getString(R.string.backup_restore_confirmation_title))
                if (expectedWithoutTrash) find(app.getString(R.string.backup_trash_restore_caveat))
                before()
                tapLabel(R.string.backup_restore_now)
                find(app.getString(notice))
                checkCopied()
                if (app.backupDirectRestoreEvidenceEnabled() &&
                    (notice == R.string.backup_restored || notice == R.string.backup_restored_without_trash)) {
                    tapLabel(R.string.backup_direct_restore_acknowledge)
                }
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
            beforeCopy()
            // Preflight already owns a verified private copy. Remove the exact
            // temporary public row before a test can kill this process.
            if (retainedLocalBackup == null) {
                check(resolver.delete(checkNotNull(media), null, null) == 1)
                media = null
            }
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
            prefs?.edit()?.let {
                if (originalChoice == null) it.remove("include_trash")
                else it.putBoolean("include_trash", originalChoice)
                check(it.commit())
            }
        }
    }
}

/** Owns exactly one synthetic local document. Never removes other directory contents. */
internal class QaLocalBackupFile(val name: String = "CraftPlan-QA-" + UUID.randomUUID() + ".zip") {
    init { check(name.matches(Regex("CraftPlan-QA-[a-f0-9-]{36}[.]zip"))) }
    val folder = name.removeSuffix(".zip")
    private val directory = "/sdcard/Download/$folder"
    val path = "$directory/$name"
    fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ).use { it.bufferedReader().readText().trim() }
    fun createDirectory() {
        check(shell("stat -c %F $directory").isEmpty())
        shell("mkdir $directory")
        check(shell("stat -c %F $directory") == "directory") { "Could not create isolated Downloads folder" }
    }
    fun cleanUp() {
        shell("rm -f $path")
        shell("rmdir $directory")
        check(shell("stat -c %F $directory").isEmpty()) { "Isolated Downloads cleanup did not finish" }
    }
}

/** New local Downloads subdirectory, unique name, no overwrite or cloud provider. */
private fun saveExactLocalQaDocument(
    app: Application, backup: QaLocalBackupFile, local: File, retain: Boolean,
    launch: () -> Unit, awaitSaved: () -> Unit,
) {
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val (folder, name, path) = Triple(backup.folder, backup.name, backup.path)
    if (!retain) backup.createDirectory()
    val originalFlags = automation.serviceInfo.flags
    try {
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = originalFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        val picker = QaLocalDocumentPicker(app)
        launch()
        picker.enterDownloads()
        picker.enterExactDownloadsFolder(folder)
        val editor = picker.waitNode("file name field unavailable") { root ->
            picker.nodes(root).firstOrNull { it.isVisibleToUser && it.isEditable &&
                it.text?.toString()?.startsWith("CraftPlan-zaloha-") == true }
        }
        check(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, name)
        }))
        picker.click(picker.waitNode("exact name and directory not confirmed") { root ->
            val typedExactly = picker.nodes(root).any { it.isVisibleToUser && it.isEditable &&
                it.text?.toString() in setOf(name, folder) }
            val inFolder = picker.inDownloads(root) && picker.nodes(root).any {
                it.isVisibleToUser && it.viewIdResourceName?.endsWith(":id/breadcrumb_text") == true &&
                    it.text?.toString() == folder
            }
            val pkg = root.packageName.toString()
            if (!typedExactly || !inFolder) null else listOf("android:id/button1", "$pkg:id/button1",
                "$pkg:id/save_button").asSequence()
                .flatMap { root.findAccessibilityNodeInfosByViewId(it).asSequence() }
                .firstOrNull { it.isVisibleToUser && it.isEnabled && it.isClickable }
        })
        awaitSaved()
        val length = checkNotNull(backup.shell("stat -c %s $path").toLongOrNull())
        check(length in 1..16L * 1024 * 1024)
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("cat $path")).use { input ->
            val bytes = input.readNBytes(length.toInt() + 1)
            check(bytes.size.toLong() == length)
            local.writeBytes(bytes)
        }
    } finally {
        try {
            if (!retain) backup.cleanUp()
        } finally {
            automation.serviceInfo = automation.serviceInfo.apply { flags = originalFlags }
        }
    }
}


/** Restrict navigation to the trusted system picker and an explicit on-device location. */
internal class QaLocalDocumentPicker(private val app: Application) {
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    private fun trustedRoot(): AccessibilityNodeInfo? {
        if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
        val root = automation.rootInActiveWindow ?: return null
        val pkg = root.packageName.toString()
        if (pkg !in setOf("com.android.documentsui", "com.google.android.documentsui")) return null
        val flags = app.packageManager.getApplicationInfo(pkg, 0).flags
        return root.takeIf { flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 }
    }
    fun waitNode(stage: String, find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            trustedRoot()?.let { root ->
                find(root)?.takeIf { it.isVisibleToUser && it.isEnabled &&
                    it.packageName?.toString() == root.packageName?.toString() }?.let { return it }
            }
            SystemClock.sleep(120)
        }
        error("Local Android document picker: $stage")
    }
    fun click(node: AccessibilityNodeInfo) {
        val own = node.packageName?.toString()
        var candidate: AccessibilityNodeInfo? = node
        while (candidate != null && !candidate.isClickable && candidate.packageName?.toString() == own) {
            candidate = candidate.parent
        }
        check(candidate != null && candidate.packageName?.toString() == own && candidate.isVisibleToUser &&
            candidate.isEnabled && candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }
    fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        val pending = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            yield(next)
            for (i in 0 until next.childCount) next.getChild(i)?.let(pending::add)
        }
    }
    fun exact(root: AccessibilityNodeInfo, text: String) = nodes(root).firstOrNull {
        it.isVisibleToUser && it.text?.toString() == text
    }
    val downloadsLabels = setOf("Downloads", "Stahování", "Stažené", "Stažené soubory")
    fun inDownloads(root: AccessibilityNodeInfo) = nodes(root).any {
        it.isVisibleToUser && it.viewIdResourceName?.endsWith(":id/breadcrumb_text") == true &&
            it.text?.toString() in downloadsLabels
    }
    /** A later OpenDocument may reopen at the fixture already. In particular,
     * a provider's toolbar title is visible but is not a clickable root row. */
    fun selectExactProviderDocument(label: String, fileName: String) {
        fun rootRow(root: AccessibilityNodeInfo): AccessibilityNodeInfo? = nodes(root).firstOrNull {
            if (!it.isVisibleToUser || it.text?.toString() != label) false else {
                val pkg = root.packageName.toString()
                generateSequence(it) { current ->
                    current.parent?.takeIf { parent -> parent.packageName?.toString() == pkg }
                }.takeWhile { candidate -> candidate != root }.any { candidate ->
                    candidate.isVisibleToUser && candidate.isEnabled && candidate.isClickable &&
                        candidate.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK }
                }
            }
        }
        val destination = waitNode("exact synthetic document or its provider unavailable") { root ->
            exact(root, fileName) ?: rootRow(root) ?: drawer(root)
        }
        if (destination.text?.toString() == fileName) {
            click(destination)
            return
        }
        click(destination)
        if (destination.text?.toString() != label) {
            click(waitNode("isolated provider row unavailable", ::rootRow))
        }
        click(waitNode("isolated exact document unavailable") { root -> exact(root, fileName) })
    }

    fun enterExactProvider(label: String) {
        val destination = waitNode("isolated provider or navigation drawer unavailable") { root ->
            exact(root, label) ?: drawer(root)
        }
        if (destination.text?.toString() == label) {
            // A matching breadcrumb already means the provider is open.
            if (destination.viewIdResourceName?.endsWith(":id/breadcrumb_text") != true) click(destination)
        } else {
            click(destination)
            click(waitNode("isolated provider unavailable") { root -> exact(root, label) })
        }
    }

    private fun drawer(root: AccessibilityNodeInfo) = nodes(root).firstOrNull {
        it.isVisibleToUser && (it.viewIdResourceName == "android:id/home" ||
            it.contentDescription?.toString() in setOf("Show roots", "Open navigation drawer",
                "Zobrazit kořeny", "Zobrazit umístění", "Otevřít navigační nabídku",
                "Otevřít navigační panel", "Zobrazit další umístění"))
    }

    fun enterExactDownloadsFolder(folder: String) {
        fun breadcrumb(root: AccessibilityNodeInfo, value: (String) -> Boolean) = nodes(root).firstOrNull {
            it.isVisibleToUser && it.viewIdResourceName?.endsWith(":id/breadcrumb_text") == true &&
                it.text?.toString()?.let(value) == true
        }
        val destination = waitNode("exact Downloads directory unavailable") { root ->
            breadcrumb(root) { it == folder } ?: exact(root, folder) ?: run {
                val nested = breadcrumb(root) { it !in downloadsLabels }
                if (nested == null) null else breadcrumb(root) { it in downloadsLabels }
            }
        }
        if (destination.text?.toString() == folder &&
            destination.viewIdResourceName?.endsWith(":id/breadcrumb_text") == true) return
        if (destination.text?.toString() in downloadsLabels) {
            click(destination)
            click(waitNode("exact QA directory missing") { root -> exact(root, folder) })
        } else click(destination)
        waitNode("exact Downloads directory not entered") { root -> breadcrumb(root) { it == folder } }
    }

    fun enterDownloads() {
        val destination = waitNode("initial Downloads or navigation drawer unavailable") { root ->
            if (inDownloads(root)) root else drawer(root)
        }
        if (!inDownloads(destination)) {
            click(destination)
            click(waitNode("local Downloads unavailable") { root ->
                downloadsLabels.firstNotNullOfOrNull { exact(root, it) }
            })
        }
    }
}
