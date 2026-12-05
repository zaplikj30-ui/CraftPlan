package cz.craftplan.app

import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class BackupShareProvider : FileProvider()

/** System file-picker bridge. No destination discovery, crash-prone replacement,
 * arbitrary bridges to filesystem paths, or implicit external communication. */
internal class PortableBackupAndroidDocuments(private val context: Context) {
    private val resolver: ContentResolver get() = context.contentResolver
    internal val canUseOrganizationTrashCandidate: Boolean get() = context.wideBackupEnabled()

    /** [createdDocument] comes ONLY from the user's CreateDocument result. */
    suspend fun saveNewDocument(privateZip: File, createdDocument: Uri): BackupHandoffReceipt =
        saveDocument(privateZip, createdDocument, wideQa = false)

    internal suspend fun saveZip64CandidateDocument(privateZip: File, createdDocument: Uri): BackupHandoffReceipt {
        check(BuildConfig.DEBUG && context.packageName == "cz.craftplan.app.m2qa")
        return saveDocument(privateZip, createdDocument, wideQa = true)
    }

    private suspend fun saveDocument(
        privateZip: File, createdDocument: Uri, wideQa: Boolean,
    ): BackupHandoffReceipt = withContext(Dispatchers.IO) {
        requireSafDocument(createdDocument)
        val write: () -> java.io.OutputStream = {
            resolver.openOutputStream(createdDocument, "wt") ?: throw IOException("The new document is not writable")
        }
        val read: () -> java.io.InputStream = {
            resolver.openInputStream(createdDocument) ?: throw BackupHandoffUnverified()
        }
        if (wideQa) saveAndReadBackZip64Candidate(privateZip, write, read)
        else saveAndReadBackPortableBackup(privateZip, write, read)
    }

    /** Caller invokes only after a deliberate OpenDocument choice and confirmation. */
    suspend fun restoreFromDocument(
        store: PortableBackupStore, selectedDocument: Uri, control: PortableBackupRestoreControl,
    ): BackupCut = readSelectedDocument(selectedDocument) { store.restoreFromDocument(control, it) }

    /** Only the separately packaged tablet QA may exercise the wide transport path. */
    internal suspend fun restoreZip64CandidateFromDocument(
        store: PortableBackupStore, selectedDocument: Uri, control: PortableBackupRestoreControl? = null,
    ): BackupCut {
        check(BuildConfig.DEBUG && context.packageName == "cz.craftplan.app.m2qa")
        return readSelectedDocument(selectedDocument) { store.restoreZip64CandidateFromDocument(control, it) }
    }

    internal suspend fun restoreOrganizationTrashCandidateFromDocument(
        store: PortableBackupStore, selectedDocument: Uri, control: PortableBackupRestoreControl,
    ): BackupCut {
        check(canUseOrganizationTrashCandidate)
        return readSelectedDocument(selectedDocument) { store.restoreOrganizationTrashCandidateFromDocument(control, it) }
    }

    /** Returns the private staged handle on the caller's IO dispatcher, so
     * the caller can adopt or close it before crossing a cancellation boundary. */
    internal suspend fun prepareZip64CopyFromDocument(
        store: PortableBackupStore, selectedDocument: Uri, control: PortableBackupRestoreControl,
    ): PortableBackupPreparedCopy {
        check(context.wideBackupEnabled())
        requireSafDocument(selectedDocument)
        return store.prepareZip64CopyCandidate(control) {
            resolver.openInputStream(selectedDocument)
                ?: throw IOException("The selected document is not readable")
        }
    }

    private suspend fun readSelectedDocument(
        selectedDocument: Uri, restore: suspend (() -> java.io.InputStream) -> BackupCut,
    ): BackupCut = withContext(Dispatchers.IO) {
        requireSafDocument(selectedDocument)
        restore {
            resolver.openInputStream(selectedDocument)
                ?: throw IOException("The selected document is not readable")
        }
    }

    /** Caller shows the returned chooser only after the user chose Share.
     * The cache copy is private until a read-only URI grant is issued by Android. */
    suspend fun prepareShareChooser(privateZip: File, chooserTitle: String): Intent =
        withContext(Dispatchers.IO) {
            PortableBackupShareCache(context.cacheDir, { StatFs(it.absolutePath).availableBytes })
                .verifiedCopy(privateZip) { copy ->
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.backup-share", copy)
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = ZIP_MIME_TYPE
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newRawUri("CraftPlan", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    Intent.createChooser(share, chooserTitle)
                }
        }

    private fun requireSafDocument(uri: Uri) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isDocumentUri(context, uri))
    }

    companion object {
        const val ZIP_MIME_TYPE = "application/zip"
    }
}
