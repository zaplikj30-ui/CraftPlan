package cz.craftplan.app

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One record per independent copy. Source IDs remain meaningful even if the
 * source is later moved or removed. There is deliberately no source FK. */
internal data class PhotoCopyOrigin(
    val targetId: String,
    val sourceId: String,
    val sourceRevision: String,
)

internal data class PhotoCopyReceipt(
    val operationId: UUID,
    val fingerprint: String,
    val destination: String,
    val origins: List<PhotoCopyOrigin>,
)

/** The adapter must use one serialized, durable database transaction for all
 * operations in the block. The receipt and copy rows commit or roll back together. */
internal interface PhotoCopyDatabase {
    suspend fun <T> write(block: suspend PhotoCopyWriter.() -> T): T
    suspend fun receipt(operationId: UUID): PhotoCopyReceipt?
}

internal interface PhotoCopyWriter {
    suspend fun receipt(operationId: UUID): PhotoCopyReceipt?
    suspend fun acceptsDestination(id: String): Boolean
    suspend fun sourceIsUnchanged(source: BackupDocument, photo: StoredPhoto): Boolean
    suspend fun targetIsUnused(id: String): Boolean
    suspend fun insertCopy(target: BackupDocument, photo: StoredPhoto)
    suspend fun insertReceipt(receipt: PhotoCopyReceipt)
}

internal class PhotoCopyConflict : IOException("The photo copy requests, source or destination differ")
internal class PhotoCopyNeedsVerification(cause: Exception) : IOException("Verify this copy operation before retrying", cause)

/** Storage core only: the app adapter must reserve the same validated plan/UUID
 * durably before any media write, and supply its existing media/fsync helpers.
 * Failure never deletes a media file: even apparently missing acknowledgment
 * must not invalidate committed copies. Cleanup of unused files needs proof of
 * ownership and absence of publication under the same writer. */
internal class OrganizationPhotoCopyPublication(
    private val database: PhotoCopyDatabase,
    private val prepareMedia: (source: StoredPhoto, target: StoredPhoto) -> Unit,
    private val syncDatabaseDirectory: () -> Unit,
) {
    suspend fun publish(plan: OrganizationPhotoCopyPlan): PhotoCopyReceipt {
        val operationId = plan.intent.operationId
        val expected = fingerprint(operationId, plan)
        val context = currentCoroutineContext()
        var mayHaveCommitted = false
        try {
            database.write {
                val prior = receipt(operationId)
                if (prior != null) {
                    if (prior != expected) throw PhotoCopyConflict()
                } else {
                    if (!acceptsDestination(plan.destination)) throw PhotoCopyConflict()
                    val copies = plan.photos.sortedBy { it.source.head.documentId }
                    for (copy in copies) {
                        context.ensureActive()
                        if (!sourceIsUnchanged(copy.source, copy.sourcePhoto) ||
                            !targetIsUnused(copy.target.head.documentId)) throw PhotoCopyConflict()
                    }
                    for (copy in copies) {
                        context.ensureActive()
                        prepareMedia(copy.sourcePhoto, copy.targetPhoto)
                        insertCopy(copy.target, copy.targetPhoto)
                    }
                    insertReceipt(expected)
                }
                context.ensureActive()
                mayHaveCommitted = true
            }
            syncDatabaseDirectory()
            if (database.receipt(operationId) != expected) throw PhotoCopyConflict()
            return expected
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (mayHaveCommitted) throw PhotoCopyNeedsVerification(error)
            throw error
        }
    }

    private fun fingerprint(operationId: UUID, plan: OrganizationPhotoCopyPlan): PhotoCopyReceipt {
        val copies = plan.photos.sortedBy { it.source.head.documentId }
        val sources = copies.map { it.source.head.documentId }.toSet()
        val targets = copies.map { it.target.head.documentId }.toSet()
        require(copies.isNotEmpty() && sources.size == copies.size && targets.size == copies.size)
        require(sources.intersect(targets).isEmpty())
        require(plan.intent.sources == copies.map { PhotoCopySourcePin(it.source.head, it.source.nodeId) })
        val origins = mutableListOf<PhotoCopyOrigin>()
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeUTF("CraftPlan/organization-photo-copy/1")
            out.writeUTF(operationId.toString())
            out.writeUTF(plan.destination)
            out.writeInt(copies.size)
            for (copy in copies) {
                val origin = PhotoCopyOrigin(copy.target.head.documentId, copy.source.head.documentId,
                    checkNotNull(copy.source.head.revisionId))
                require(copy.target.nodeId == plan.destination && copy.sourcePhoto.id.documentId == origin.sourceId &&
                    copy.targetPhoto.id.documentId == origin.targetId && copy.sourcePhoto.mediaId != copy.targetPhoto.mediaId)
                require(copy.sourcePhoto.copy(id = copy.targetPhoto.id, mediaId = copy.targetPhoto.mediaId) == copy.targetPhoto)
                origins += origin
                for (value in listOf(
                    origin.sourceId, origin.sourceRevision, copy.source.head.storageGeneration,
                    copy.source.nodeId.orEmpty(), copy.sourcePhoto.mediaId.toString(), copy.sourcePhoto.sha256,
                    origin.targetId, checkNotNull(copy.target.head.revisionId), copy.target.head.storageGeneration,
                    copy.targetPhoto.mediaId.toString(),
                )) out.writeUTF(value)
                for (document in listOf(copy.source, copy.target)) {
                    out.writeInt(document.revisions.size)
                    for (row in document.revisions) {
                        out.writeUTF(row.revisionId)
                        out.writeUTF(row.previousRevisionId.orEmpty())
                        out.writeUTF(row.saveOperationId)
                        out.writeLong(row.editGeneration)
                        check(row.snapshotDigest == sha256(row.snapshot))
                        out.writeUTF(row.snapshotDigest)
                    }
                }
            }
        }
        return PhotoCopyReceipt(operationId, sha256(buffer.toByteArray()), plan.destination, origins.toList())
    }
}
