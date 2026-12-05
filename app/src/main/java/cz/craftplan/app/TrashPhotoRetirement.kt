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
import java.util.UUID

/** Created only by explicit isolated QA preparation, never by opening storage. */
@Entity(tableName = "trash_retirement_workspace")
internal data class TrashRetirementWorkspace(@PrimaryKey val slot: Int, val workspaceId: String)

/** Atomic evidence of catalog retirement only. Files are not removed here.
 * No normal app caller is given the QA capability. */
@Entity(tableName = "trash_photo_retirement")
internal data class TrashPhotoRetirementReceipt(
    @PrimaryKey val operationId: String,
    val workspaceId: String,
    val scopeSha256: String,
    val requestSha256: String,
    val documentId: String,
    val mediaId: String,
    val mediaSha256: String,
    val mediaBytes: Int,
)

@Dao
internal interface TrashPhotoRetirementDao {
    @Query("SELECT * FROM trash_retirement_workspace WHERE slot = 0")
    suspend fun workspace(): TrashRetirementWorkspace?

    @Insert
    suspend fun insertWorkspace(workspace: TrashRetirementWorkspace)

    @Query("SELECT * FROM trash_photo_retirement WHERE operationId = :operation")
    suspend fun receipt(operation: String): TrashPhotoRetirementReceipt?

    @Query("DELETE FROM document_revision WHERE documentId = :id AND storageGeneration = :generation")
    suspend fun retireTrashRevisions(id: String, generation: String): Int

    @Query("DELETE FROM document_head WHERE documentId = :id AND storageGeneration = :generation AND revisionId = :revision")
    suspend fun retireTrashHead(id: String, generation: String, revision: String): Int

    @Query("DELETE FROM photo_import WHERE photoId = :id")
    suspend fun retireTrashCatalogEntry(id: String): Int

    @Insert
    suspend fun record(receipt: TrashPhotoRetirementReceipt)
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
) {
    companion object {
        fun forFixture(context: Context, editors: TrashEditorAccess,
            afterDurableCommit: () -> Unit = {}): TrashPhotoRetirementQa {
            check(context.wideBackupEnabled())
            return TrashPhotoRetirementQa(editors, afterDurableCommit)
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
