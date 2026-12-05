package cz.craftplan.app

import android.content.Context
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Created only by explicit isolated QA preparation, never by opening storage. */
@Entity(tableName = "trash_retirement_workspace")
internal data class TrashRetirementWorkspace(@PrimaryKey val slot: Int, val workspaceId: String)

/** Atomic evidence of catalog retirement only. Files are not removed here.
 * No normal app caller is given the QA capability. */
@Entity(tableName = "trash_photo_retirement", indices = [androidx.room3.Index("batchOperation")])
internal data class TrashPhotoRetirementReceipt(
    @PrimaryKey val operationId: String,
    val workspaceId: String,
    val scopeSha256: String,
    val requestSha256: String,
    val documentId: String,
    val mediaId: String,
    val mediaSha256: String,
    val mediaBytes: Int,
    val cleanupName: String? = null,
    val cleanupFileKey: String? = null,
    val cleanupPhase: Int? = null,
    val batchOperation: String? = null,
) {
    fun mediaProof(): PortableBackupRestoreJournal.Media {
        val name = cleanupName ?: throw TrashPhotoRetirementConflict()
        val key = cleanupFileKey ?: throw TrashPhotoRetirementConflict()
        if (!TRASH_MEDIA_NAME.matches(name) || !name.startsWith("photo-$documentId-$mediaSha256.") ||
            key.length !in 1..96 || key.any { it !in ' '..'~' } || mediaBytes !in 1..MAX_PHOTO_BYTES
        ) throw TrashPhotoRetirementConflict()
        return PortableBackupRestoreJournal.Media(name, mediaBytes, key)
    }
}

private val TRASH_MEDIA_NAME = Regex(
    """photo-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-[0-9a-f]{64}\.(jpg|png|heic)""",
)

internal const val TRASH_MEDIA_PENDING = 0
internal const val TRASH_MEDIA_ARMED = 1
internal const val TRASH_MEDIA_COMPLETE = 2
// Batch members may only be advanced by the future batch cleanup protocol.
internal const val TRASH_MEDIA_BATCH_DEFERRED = 3

internal enum class TrashFileProgress { WAITING, REMOVED_UNCONFIRMED, COMPLETE, UNVERIFIED }

internal data class TrashGroupProgress(
    val removedNodeCount: Int,
    // Order matches the immutable receipt order. Never expose storage paths or identifiers in the UI.
    val files: List<TrashFileProgress>,
)

@Dao
internal interface TrashPhotoRetirementDao {
    @Query("SELECT * FROM trash_retirement_workspace WHERE slot = 0")
    suspend fun workspace(): TrashRetirementWorkspace?

    @Insert
    suspend fun insertWorkspace(workspace: TrashRetirementWorkspace)

    @Query("SELECT * FROM trash_photo_retirement WHERE operationId = :operation")
    suspend fun receipt(operation: String): TrashPhotoRetirementReceipt?

    @Query("SELECT EXISTS(SELECT 1 FROM trash_photo_retirement)")
    suspend fun hasAnyRetirement(): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM trash_photo_retirement WHERE cleanupPhase IS NOT $TRASH_MEDIA_COMPLETE)")
    suspend fun hasPendingMediaCleanup(): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM trash_photo_retirement WHERE documentId = :id OR mediaId = :media)")
    suspend fun hasRetiredIdentity(id: String, media: String?): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM trash_photo_retirement WHERE documentId = :id AND cleanupPhase = $TRASH_MEDIA_COMPLETE)")
    suspend fun hasCompletedPhotoRetirement(id: String): Boolean

    @Query("""UPDATE trash_photo_retirement SET cleanupPhase = :next
        WHERE operationId = :operation AND cleanupPhase = :expected""")
    suspend fun advanceCleanup(operation: String, expected: Int, next: Int): Int

    @Query("DELETE FROM document_revision WHERE documentId = :id AND storageGeneration = :generation")
    suspend fun retireTrashRevisions(id: String, generation: String): Int

    @Query("DELETE FROM document_head WHERE documentId = :id AND storageGeneration = :generation AND revisionId = :revision")
    suspend fun retireTrashHead(id: String, generation: String, revision: String): Int

    @Query("DELETE FROM photo_import WHERE photoId = :id")
    suspend fun retireTrashCatalogEntry(id: String): Int

    @Insert
    suspend fun record(receipt: TrashPhotoRetirementReceipt)

    @Query("SELECT * FROM trash_group_retirement WHERE operationId = :operation")
    suspend fun groupReceipt(operation: String): TrashGroupRetirementReceipt?

    @Query("SELECT * FROM trash_photo_retirement WHERE batchOperation = :operation ORDER BY documentId")
    suspend fun groupPhotos(operation: String): List<TrashPhotoRetirementReceipt>

    @Query("SELECT * FROM trash_node_retirement WHERE operationId = :operation ORDER BY nodeId")
    suspend fun groupNodes(operation: String): List<TrashNodeRetirement>

    @Query("""SELECT DISTINCT batchOperation FROM trash_photo_retirement
        WHERE batchOperation IS NOT NULL AND cleanupPhase IS NOT $TRASH_MEDIA_COMPLETE ORDER BY batchOperation""")
    suspend fun pendingGroupOperations(): List<String>

    @Insert
    suspend fun recordGroup(receipt: TrashGroupRetirementReceipt)

    @Insert
    suspend fun retireNode(node: TrashNodeRetirement)

    @Query("DELETE FROM organization_node WHERE id = :id AND parentId IS :parentId")
    suspend fun deleteRetiredNode(id: String, parentId: String?): Int
}

internal data class BackupCutDaos(
    val organization: OrganizationDao,
    val photos: PhotoImportDao,
    val backups: BackupCatalogDao,
    val copies: PhotoCopyDao,
    val photoTrash: PhotoTrashDao,
    val organizationTrash: OrganizationTreeTrashDao,
)

internal data class TrashRetirementDaos(val records: TrashPhotoRetirementDao, val cut: BackupCutDaos)

internal class TrashPhotoRetirementConflict : IOException("The Trash confirmation no longer matches")

internal data class PreparedTrashPhotoRetirement(
    val workspaceId: String,
    val operationId: UUID,
    val selected: PhotoTrashEntry,
    val scopeSha256: String,
)

internal class TrashPhotoRetirementQa private constructor(
    val editors: TrashEditorAccess,
    val afterDurableCommit: () -> Unit,
    val afterMediaUnlink: () -> Unit,
    private val cache: File,
    private val practice: File? = null,
    private val developmentFiles: File? = null,
) {
    /** Restrict even a mistaken QA caller to its private temporary fixture. */
    fun checkFixtureDirectory(directory: File) {
        val root = directory.canonicalFile
        val approved = when {
            developmentFiles != null -> root == developmentFiles
            practice != null -> root == practice
            else -> root.parentFile == cache && root.name.startsWith("storage-qa-")
        }
        check(approved && Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
    }

    fun expectedDatabase(directory: File): File {
        checkFixtureDirectory(directory)
        val name = if (developmentFiles == null) "documents.db" else "m1-documents.db"
        return File(directory.canonicalFile, name)
    }

    companion object {
        const val PRACTICE_DIRECTORY = "craftplan-trash-practice-v1"

        fun forPractice(context: Context, editors: TrashEditorAccess): TrashPhotoRetirementQa {
            check(context.wideBackupEnabled())
            val directory = File(context.noBackupFilesDir.canonicalFile, PRACTICE_DIRECTORY)
            return TrashPhotoRetirementQa(editors, {}, {}, context.cacheDir.canonicalFile, directory)
        }

        fun forDevelopmentApp(context: Context, editors: TrashEditorAccess): TrashPhotoRetirementQa {
            check(context.wideBackupEnabled())
            return TrashPhotoRetirementQa(editors, {}, {}, context.cacheDir.canonicalFile,
                developmentFiles = context.filesDir.canonicalFile)
        }

        fun forFixture(context: Context, editors: TrashEditorAccess,
            afterDurableCommit: () -> Unit = {}, afterMediaUnlink: () -> Unit = {}): TrashPhotoRetirementQa {
            check(context.wideBackupEnabled())
            return TrashPhotoRetirementQa(editors, afterDurableCommit, afterMediaUnlink, context.cacheDir.canonicalFile)
        }
    }
}

internal fun PreparedTrashPhotoRetirement.requestFingerprint(): String {
    val data = ByteArrayOutputStream()
    DataOutputStream(data).use { out ->
        out.writeUTF("craftplan-trash-photo-request-1")
        out.writeUTF(workspaceId)
        out.writeUTF(operationId.toString())
        out.writeUTF(scopeSha256)
        out.writeUTF(selected.photoId)
        out.writeUTF(selected.token)
        out.writeBoolean(selected.originalNodeId != null)
        selected.originalNodeId?.let(out::writeUTF)
        out.writeLong(selected.trashedAt)
        out.writeBoolean(selected.restoredToRecovery)
    }
    return sha256(data.toByteArray())
}

/** Bind the original marker and every confirmed revision. Only a single,
 * standalone photo from explicit Trash is in scope at this stage. */
internal fun TrashPurgePreview.Scope.singlePhotoRetirementFingerprint(): String {
    val marker = selection.photos.single()
    val item = documents.single()
    require(selection.branches.isEmpty() && nodes.isEmpty() && photosKeepingMissingOriginal.isEmpty() &&
        !marker.restoredToRecovery && marker.photoId == item.head.documentId && item.placement == null)
    val data = ByteArrayOutputStream()
    DataOutputStream(data).use { out ->
        fun string(value: String?) {
            out.writeBoolean(value != null)
            if (value != null) out.writeUTF(value)
        }
        out.writeUTF("craftplan-trash-photo-retirement-1")
        string(marker.photoId)
        string(marker.originalNodeId)
        string(marker.token)
        out.writeLong(marker.trashedAt)
        string(item.head.storageGeneration)
        string(item.head.revisionId)
        string(item.head.previousRevisionId)
        string(item.media.mediaId.toString())
        string(item.media.sha256)
        out.writeInt(item.media.size)
        out.writeInt(item.revisionDigests.size)
        for ((revision, digest) in item.revisionDigests) {
            string(revision)
            string(digest)
        }
    }
    return sha256(data.toByteArray())
}
