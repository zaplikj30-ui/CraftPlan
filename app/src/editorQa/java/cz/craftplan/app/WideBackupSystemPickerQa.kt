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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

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
