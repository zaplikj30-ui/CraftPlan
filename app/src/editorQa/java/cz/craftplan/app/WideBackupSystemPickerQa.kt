package cz.craftplan.app

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext

/** Exposes only one synthetic ZIP to the real platform chooser. No unrelated
 * files are selected, and only the single newly allocated row is deleted. */
internal suspend fun <T> withWideBackupFromSystemPicker(
    context: Context, archive: File, restore: suspend (Uri) -> T,
): T {
    val args = InstrumentationRegistry.getArguments()
    check(BuildConfig.DEBUG && context.packageName == "cz.craftplan.app.m2qa" &&
        args.getString("craftplanWideSystemPickerQa") == "true")
    val inst = InstrumentationRegistry.getInstrumentation()
    val resolver = context.contentResolver
    val name = "CraftPlan-QA-" + UUID.randomUUID().toString() + ".zip"
    val media = checkNotNull(resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, PortableBackupAndroidDocuments.ZIP_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
    try {
        val ctx = currentCoroutineContext()
        checkNotNull(resolver.openFileDescriptor(media, "w")).let { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                archive.inputStream().use { input ->
                    val buffer = ByteArray(128 * 1024)
                    var copied = 0L
                    while (true) {
                        ctx.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        copied += n
                    }
                    check(copied == archive.length())
                }
                output.fd.sync()
            }
        }
        check(resolver.update(media, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1)
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val open = ActivityResultContracts.OpenDocument()
        val intent = open.createIntent(context, arrayOf(PortableBackupAndroidDocuments.ZIP_MIME_TYPE)).apply {
            putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"))
        }
        val selected = CompletableDeferred<Uri?>()
        var launcher: androidx.activity.result.ActivityResultLauncher<Intent>? = null
        try {
            inst.runOnMainSync {
                launcher = activity.activityResultRegistry.register("isolated-wide-backup-qa",
                    ActivityResultContracts.StartActivityForResult()) {
                    selected.complete(open.parseResult(it.resultCode, it.data))
                }
                launcher!!.launch(intent)
            }
            val deadline = SystemClock.uptimeMillis() + 15_000
            var clicked = false
            while (!clicked && !selected.isCompleted && SystemClock.uptimeMillis() < deadline) {
                ctx.ensureActive()
                val root = inst.uiAutomation.rootInActiveWindow
                val pickerPackage = root?.packageName?.toString()
                val platformPicker = pickerPackage in setOf("com.android.documentsui", "com.google.android.documentsui") &&
                    context.packageManager.getApplicationInfo(checkNotNull(pickerPackage), 0).flags and
                        (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                if (root != null && platformPicker) {
                    var node = root.findAccessibilityNodeInfosByText(name).firstOrNull {
                        it.isVisibleToUser && it.text?.toString() == name && it.packageName?.toString() == pickerPackage
                    }
                    while (node != null && !node.isClickable && node.packageName?.toString() == pickerPackage) {
                        node = node.parent
                    }
                    clicked = node != null && node.packageName?.toString() == pickerPackage &&
                        node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                if (!clicked) SystemClock.sleep(120)
            }
            check(clicked) { "Synthetic backup was not selected in the trusted Android file picker" }
            val document = checkNotNull(withTimeout(10_000) { selected.await() })
            check(DocumentsContract.isDocumentUri(context, document))
            checkNotNull(resolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null)).use {
                check(it.moveToFirst() && it.getString(0) == name && it.getLong(1) == archive.length()) {
                    "Picker returned a different document or length"
                }
            }
            return restore(document)
        } finally {
            inst.runOnMainSync {
                launcher?.unregister()
                activity.finish()
            }
        }
    } finally {
        check(resolver.delete(media, null, null) == 1) { "Synthetic Downloads row cleanup failed" }
    }
}

/** Actual CreateDocument, production handoff, and verified length at the local destination. */
internal suspend fun saveWideBackupToSystemDocument(
    context: Context, archive: File, guard: WideQaDiskGuard? = null, afterSave: suspend (Uri) -> Unit = {},
): BackupHandoffReceipt = withNewWideBackupSystemDocument(context) { document ->
    val receipt = if (guard == null) {
        PortableBackupAndroidDocuments(context).saveZip64CandidateDocument(archive, document)
    } else withContext(Dispatchers.IO) {
        // Keep the real CreateDocument URI and the production streaming/SHA read-back
        // engine, injecting the live check at the only writable stream.
        guard.checkpoint(archive.length())
        saveAndReadBackZip64Candidate(archive, openNewDestination = {
            guard.output(checkNotNull(context.contentResolver.openOutputStream(document, "wt")))
        }, reopenDestination = {
            guard.input(checkNotNull(context.contentResolver.openInputStream(document)), forCopy = false)
        })
    }
    check(wideBackupSystemDocumentSize(context, document) == archive.length())
    afterSave(document)
    check(wideBackupSystemDocumentSize(context, document) == receipt.bytes)
    receipt
}

private fun wideBackupSystemDocumentSize(context: Context, document: Uri, name: String? = null): Long =
    checkNotNull(context.contentResolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
        null, null, null)).use {
        check(it.moveToFirst() && (name == null || it.getString(0) == name) && !it.isNull(1))
        it.getLong(1)
    }

/** Runs [use] only for a newly allocated synthetic, local, empty destination.
 * The callback never gets a cloud URI or an unexpected file. */
internal suspend fun <T> withNewWideBackupSystemDocument(
    context: Context, ownedConsumed: () -> Boolean = { false }, use: suspend (Uri) -> T,
): T {
    val args = InstrumentationRegistry.getArguments()
    val integratedCandidate = context.isolatedM2BackupCandidateQaEnabled() && android.os.Build.MODEL == "SM-X936B" &&
        args.getString("craftplanStartupOnlyQa") == "true"
    check(BuildConfig.DEBUG && (context.packageName == "cz.craftplan.app.m2qa" || integratedCandidate) &&
        args.getString("craftplanWideSystemSaveQa") == "true")
    val inst = InstrumentationRegistry.getInstrumentation()
    val name = "CraftPlan-QA-" + UUID.randomUUID().toString() + ".zip"
    val provider = "com.android.externalstorage.documents"
    val localDocumentId = "primary:Download/$name"
    val create = ActivityResultContracts.CreateDocument(PortableBackupAndroidDocuments.ZIP_MIME_TYPE)
    val intent = create.createIntent(context, name).apply {
        putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(provider, "primary:Download"))
    }
    // Keep an older verified document's transient grant alive while the QA
    // opens a second picker. Never reuse or finish that first Activity/task.
    val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
    val selected = CompletableDeferred<Uri?>()
    var launcher: androidx.activity.result.ActivityResultLauncher<Intent>? = null
    var owned: Uri? = null
    val automation = inst.uiAutomation
    val originalFlags = automation.serviceInfo.flags
    try {
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = originalFlags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        inst.runOnMainSync {
            val registered = activity.activityResultRegistry.register("isolated-wide-save-qa",
                ActivityResultContracts.StartActivityForResult()) {
                selected.complete(create.parseResult(it.resultCode, it.data))
            }
            launcher = registered
            registered.launch(intent)
        }
        val deadline = SystemClock.uptimeMillis() + 15_000
        var clicked = false
        while (!clicked && !selected.isCompleted && SystemClock.uptimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val root = automation.rootInActiveWindow
            val pkg = root?.packageName?.toString()
            if (root != null && pkg in setOf("com.android.documentsui", "com.google.android.documentsui")) {
                val flags = context.packageManager.getApplicationInfo(checkNotNull(pkg), 0).flags
                check(flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
                val confirmedName = root.findAccessibilityNodeInfosByText(name).any {
                    it.isVisibleToUser && it.isEditable &&
                        it.text?.toString() in setOf(name, name.removeSuffix(".zip"))
                }
                // AOSP DocumentsUI save button. Search only these known resource IDs.
                val button = listOf("android:id/button1", "$pkg:id/button1", "$pkg:id/save_button")
                    .asSequence().flatMap { root.findAccessibilityNodeInfosByViewId(it).asSequence() }
                    .firstOrNull { it.isVisibleToUser && it.isEnabled && it.isClickable &&
                        it.packageName?.toString() == pkg }
                if (confirmedName && button != null) clicked = button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            if (!clicked) SystemClock.sleep(120)
        }
        check(clicked) { "Could not press Save for the exact synthetic file name in Android's picker" }
        val document = checkNotNull(withTimeout(10_000) { selected.await() })
        // Exact randomized file path under local Downloads; never write/delete a
        // cloud document, an existing backup or an unexpected picker result.
        check(DocumentsContract.isDocumentUri(context, document) && document.authority == provider &&
            DocumentsContract.getDocumentId(document) == localDocumentId &&
            wideBackupSystemDocumentSize(context, document, name) == 0L)
        owned = document
        println("CRAFTPLAN_WIDE_QA_OWNED_DOCUMENT name=$name")
        return use(document)
    } finally {
        try {
            owned?.let { if (!ownedConsumed()) check(DocumentsContract.deleteDocument(context.contentResolver, it)) }
        } finally {
            try {
                automation.serviceInfo = automation.serviceInfo.apply { flags = originalFlags }
            } finally {
                inst.runOnMainSync {
                    launcher?.unregister()
                    activity.finishAndRemoveTask()
                }
            }
        }
    }
}
