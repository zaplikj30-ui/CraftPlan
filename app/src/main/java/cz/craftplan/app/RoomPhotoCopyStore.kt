package cz.craftplan.app

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// V4 has one nullable outcome column. NULL is pending, a SHA-256 is
// published, and this non-digest marker permanently retires a cancelled ID.
// The cancelled row stores no request payload and does not enter backups.
private const val PHOTO_COPY_CANCELLED = "cancelled"

internal enum class PhotoCopyCancellation { CANCELLED, ALREADY_PUBLISHED, NOT_FOUND }

@Entity(tableName = "photo_copy_operation")
internal data class PhotoCopyOperationRow(
    @PrimaryKey val operationId: String,
    val intent: ByteArray,
    val fingerprint: String?,
)

@Entity(
    tableName = "photo_copy_origin",
    foreignKeys = [ForeignKey(entity = PhotoCopyOperationRow::class, parentColumns = ["operationId"],
        childColumns = ["operationId"])],
    indices = [Index("operationId")],
)
internal data class PhotoCopyOriginRow(
    @PrimaryKey val targetId: String,
    val operationId: String,
    val sourceId: String,
    val sourceRevision: String,
)

/** Historical identity reservation. Does not authorize deleting any file. */
@Entity(
    tableName = "photo_copy_retired_target",
    foreignKeys = [ForeignKey(entity = PhotoCopyOriginRow::class, parentColumns = ["targetId"],
        childColumns = ["targetId"])],
)
internal data class PhotoCopyRetiredTarget(@PrimaryKey val targetId: String)

@Dao
internal interface PhotoCopyDao {
    @Query("""
        SELECT * FROM photo_copy_operation
        WHERE operationId = :id AND length(intent) <= 524288
    """)
    suspend fun operation(id: String): PhotoCopyOperationRow?

    @Query("SELECT EXISTS(SELECT 1 FROM photo_copy_operation WHERE operationId = :id)")
    suspend fun operationExists(id: String): Boolean

    @Insert
    suspend fun reserve(row: PhotoCopyOperationRow)

    @Query("""
        SELECT * FROM photo_copy_operation WHERE fingerprint IS NULL
        AND length(intent) <= 524288 ORDER BY rowid LIMIT 20
    """)
    suspend fun pending(): List<PhotoCopyOperationRow>

    @Query("SELECT EXISTS(SELECT 1 FROM photo_copy_operation WHERE fingerprint IS NULL)")
    suspend fun hasPending(): Boolean

    // Count malformed cancellation records too, so backup fails closed if
    // an invalid marker still contains an intent or an origin.
    @Query("""
        SELECT COUNT(*) FROM photo_copy_operation AS op
        WHERE fingerprint IS NULL OR fingerprint != '$PHOTO_COPY_CANCELLED'
        OR length(intent) != 0
        OR EXISTS(SELECT 1 FROM photo_copy_origin AS origin WHERE origin.operationId = op.operationId)
    """)
    suspend fun nonCancelledCount(): Int

    @Query("""
        SELECT * FROM photo_copy_operation WHERE fingerprint IS NOT NULL AND fingerprint != '$PHOTO_COPY_CANCELLED' AND length(intent) <= 524288
        ORDER BY operationId LIMIT ${MAX_BACKUP_DOCUMENTS + MAX_BACKUP_RETIRED_COPY_TARGETS + 1}
    """)
    suspend fun completed(): List<PhotoCopyOperationRow>

    @Query("SELECT * FROM photo_copy_origin WHERE operationId = :id ORDER BY sourceId, targetId LIMIT 2001")
    suspend fun origins(id: String): List<PhotoCopyOriginRow>

    @Query("""SELECT EXISTS(SELECT 1 FROM photo_copy_origin AS origin LEFT JOIN photo_copy_operation AS op
        ON op.operationId = origin.operationId WHERE op.operationId IS NULL)""")
    suspend fun hasDanglingOrigins(): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM photo_copy_origin WHERE targetId = :id)")
    suspend fun originExists(id: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM photo_copy_origin WHERE sourceId = :id)")
    suspend fun refersToSourcePhoto(id: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM photo_copy_origin WHERE sourceRevision = :id)")
    suspend fun refersToSourceRevision(id: String): Boolean

    @Insert
    suspend fun insertOrigin(row: PhotoCopyOriginRow)

    @Query("""SELECT r.targetId FROM photo_copy_retired_target AS r JOIN photo_copy_origin AS o
        ON o.targetId = r.targetId WHERE o.operationId = :operation ORDER BY r.targetId LIMIT 2001""")
    suspend fun retiredTargetsForOperation(operation: String): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM photo_copy_retired_target WHERE targetId = :id)")
    suspend fun hasRetiredTarget(id: String): Boolean

    @Query("SELECT COUNT(*) FROM photo_copy_retired_target")
    suspend fun retiredTargetCount(): Int

    @Insert
    suspend fun insertRetiredTarget(row: PhotoCopyRetiredTarget)

    @Query("UPDATE photo_copy_operation SET fingerprint = :digest WHERE operationId = :id AND fingerprint IS NULL")
    suspend fun complete(id: String, digest: String): Int

    @Query("""
        UPDATE photo_copy_operation SET fingerprint = '$PHOTO_COPY_CANCELLED', intent = X''
        WHERE operationId = :id AND fingerprint IS NULL
        AND NOT EXISTS(SELECT 1 FROM photo_copy_origin WHERE operationId = :id)
    """)
    suspend fun cancelPending(id: String): Int
}

/** Persist the original intent before touching media. This path is not a
 * gallery action until migration, restart recovery and backup are exercised. */
internal class RoomPhotoCopyStore(
    private val transactions: DocumentTransactions,
    private val organization: OrganizationDao,
    private val catalog: PhotoImportDao,
    private val journal: PhotoCopyDao,
    private val photoTrash: PhotoTrashDao,
    private val prepareMedia: (StoredPhoto, StoredPhoto) -> Unit,
    private val syncDatabaseDirectory: () -> Unit,
    private val discardUnpublishedMedia: (StoredPhoto) -> Unit,
    private val treeTrash: OrganizationTreeTrashDao? = null,
) : OrganizationPhotoCopies {
    override suspend fun pin(
        id: UUID, expected: Map<PhotoId, String?>, destination: String,
    ): OrganizationPhotoCopyIntent = transactions.read {
        require(expected.isNotEmpty())
        val hidden = treeTrash.hiddenNodesInTransaction(organization)
        verifyDestination(destination, hidden)
        val sources = expected.entries.sortedBy { it.key.documentId }.map { (photo, location) ->
            val pinned = head(photo.documentId) ?: throw PhotoCopyConflict()
            if (photo == PhotoId.SYNTHETIC_WORKBENCH || pinned.revisionId == null ||
                organization.placement(photo.documentId) != location || location in hidden ||
                !catalog.exists(photo.documentId) || photoTrash.isTrashed(photo.documentId)) throw PhotoCopyConflict()
            PhotoCopySourcePin(pinned, location)
        }
        OrganizationPhotoCopyIntent(id, destination, sources).also { OrganizationPhotoCopyIntentCodec.encode(it) }
    }

    override suspend fun lookup(id: UUID): OrganizationCopyWork? = transactions.read {
        val token = id.toString()
        val row = journal.operation(token) ?: run {
            if (journal.operationExists(token)) throw PhotoCopyConflict()
            return@read null
        }
        if (row.fingerprint == PHOTO_COPY_CANCELLED) {
            if (row.intent.isNotEmpty() || journal.origins(token).isNotEmpty()) throw PhotoCopyConflict()
            return@read null
        }
        val intent = row.intentOf(id)
        OrganizationCopyWork(intent, readReceipt(intent))
    }

    override suspend fun reserve(intent: OrganizationPhotoCopyIntent) {
        val token = intent.operationId.toString()
        val bytes = OrganizationPhotoCopyIntentCodec.encode(intent)
        transactions.write {
            val existing = journal.operation(token)
            if (existing != null) {
                if (existing.fingerprint == PHOTO_COPY_CANCELLED || !existing.intent.contentEquals(bytes)) {
                    throw PhotoCopyConflict()
                }
            } else {
                if (journal.operationExists(token)) throw PhotoCopyConflict()
                val hidden = treeTrash.hiddenNodesInTransaction(organization)
                val destination = verifyDestination(intent.destination, hidden)
                for (pin in intent.sources) {
                    if (head(pin.head.documentId) != pin.head ||
                        organization.placement(pin.head.documentId) != pin.placement || pin.placement in hidden ||
                        !catalog.exists(pin.head.documentId) || photoTrash.isTrashed(pin.head.documentId)) throw PhotoCopyConflict()
                }
                // Catch deterministic retired targets before a reservation
                // can block backups. No source or target files are opened.
                // For workspaces without a receipt retain the lightweight path.
                if (transactions.hasRetiredPhotos()) {
                    val plan = planOrganizationPhotoCopy(intent, readSources(intent, hidden = hidden), destination)
                    for (copy in plan.photos) {
                        val target = copy.targetPhoto
                        if (transactions.isRetiredPhotoIdentity(target.id.documentId, target.mediaId)) {
                            throw PhotoCopyConflict()
                        }
                    }
                }
                journal.reserve(PhotoCopyOperationRow(token, bytes, null))
            }
        }
        // No media can be prepared until the reservation itself survives the barrier.
        syncDatabaseDirectory()
        transactions.read { requireReservation(intent) }
    }

    override suspend fun pending(): List<OrganizationPhotoCopyIntent> = transactions.read {
        val pending = journal.pending()
        if (pending.isEmpty() && journal.hasPending()) throw PhotoCopyConflict()
        pending.map { row -> row.intentOf(UUID.fromString(row.operationId)) }
    }

    override suspend fun resume(operationId: UUID): PhotoCopyReceipt {
        val intent = transactions.read {
            val row = journal.operation(operationId.toString()) ?: throw PhotoCopyConflict()
            row.intentOf(operationId)
        }
        // Re-establish the reservation barrier even after an uncertain earlier ACK.
        syncDatabaseDirectory()
        val (confirmed, plan) = transactions.read {
            val receipt = readReceipt(intent)
            if (receipt != null) receipt to null
            else {
                val hidden = treeTrash.hiddenNodesInTransaction(organization)
                receipt to planOrganizationPhotoCopy(intent, readSources(intent, hidden = hidden),
                    verifyDestination(intent.destination, hidden))
            }
        }
        if (confirmed != null) return confirmed
        return OrganizationPhotoCopyPublication(databaseFor(intent), prepareMedia, syncDatabaseDirectory)
            .publish(checkNotNull(plan))
    }

    override suspend fun cancel(operationId: UUID): PhotoCopyCancellation {
        val token = operationId.toString()
        val outcome = transactions.write {
            val row = journal.operation(token) ?: run {
                if (journal.operationExists(token)) throw PhotoCopyConflict()
                return@write PhotoCopyCancellation.NOT_FOUND
            }
            if (row.fingerprint == PHOTO_COPY_CANCELLED) {
                if (row.intent.isNotEmpty() || journal.origins(token).isNotEmpty()) throw PhotoCopyConflict()
                return@write PhotoCopyCancellation.CANCELLED
            }
            val intent = row.intentOf(operationId)
            if (readReceipt(intent) != null) return@write PhotoCopyCancellation.ALREADY_PUBLISHED

            // Reconstruct from the original immutable pins, not the current
            // placement, current head, or continued existence of the destination.
            val targets = reconstructOrganizationPhotoCopy(intent, readSources(intent, requireCurrent = false))
                .photos.map { it.targetPhoto }
            val discardable = mutableListOf<StoredPhoto>()
            for (target in targets) {
                currentCoroutineContext().ensureActive()
                // For an old reservation which would now be refused, close
                // the operation without touching anything that Trash owns.
                if (transactions.isRetiredPhotoIdentity(target.id.documentId, target.mediaId)) continue
                if (!unusedTarget(target)) throw PhotoCopyConflict()
                discardable += target
            }
            // Same serialized Room writer as publication. With no committed
            // record, delete only verified private target files. If interrupted,
            // the reservation remains and the next cancellation can finish.
            for (target in discardable) {
                currentCoroutineContext().ensureActive()
                discardUnpublishedMedia(target)
            }
            if (journal.cancelPending(token) != 1) throw PhotoCopyConflict()
            PhotoCopyCancellation.CANCELLED
        }
        if (outcome != PhotoCopyCancellation.NOT_FOUND) syncDatabaseDirectory()
        return outcome
    }

    private fun PhotoCopyOperationRow.intentOf(operationId: UUID): OrganizationPhotoCopyIntent {
        if (fingerprint == PHOTO_COPY_CANCELLED) throw PhotoCopyConflict()
        return OrganizationPhotoCopyIntentCodec.decode(intent).also {
            if (it.operationId != operationId || this.operationId != operationId.toString()) throw PhotoCopyConflict()
        }
    }

    private suspend fun requireReservation(intent: OrganizationPhotoCopyIntent): PhotoCopyOperationRow =
        (journal.operation(intent.operationId.toString()) ?: throw PhotoCopyConflict()).also {
            if (it.intentOf(intent.operationId) != intent) throw PhotoCopyConflict()
        }

    private suspend fun readReceipt(intent: OrganizationPhotoCopyIntent): PhotoCopyReceipt? {
        val existing = requireReservation(intent)
        val rows = journal.origins(existing.operationId)
        val digest = existing.fingerprint
        if (digest == null) {
            if (rows.isNotEmpty()) throw PhotoCopyConflict()
            return null
        }
        val originalVersions = intent.sources.map { it.head.documentId to it.head.revisionId }
        val originalIds = originalVersions.mapTo(hashSetOf()) { it.first }
        if (digest.length != 64 || digest.any { it !in '0'..'9' && it !in 'a'..'f' } ||
            rows.map { it.sourceId to it.sourceRevision } != originalVersions ||
            rows.any { it.targetId in originalIds || !isCopyUuid(it.targetId) }) throw PhotoCopyConflict()
        return PhotoCopyReceipt(intent.operationId, digest, intent.destination, rows.map {
            PhotoCopyOrigin(it.targetId, it.sourceId, it.sourceRevision)
        })
    }

    private fun isCopyUuid(value: String): Boolean =
        value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    private suspend fun verifyDestination(id: String, hidden: Set<String>): OrganizationNode =
        organization.node(id)?.takeIf { id !in hidden && it.kind in setOf(OrganizationKind.JOB, OrganizationKind.FOLDER) }
            ?: throw PhotoCopyConflict()

    private suspend fun DocumentDao.readSources(
        intent: OrganizationPhotoCopyIntent, requireCurrent: Boolean = true, hidden: Set<String> = emptySet(),
    ): List<BackupDocument> {
        var totalRows = 0
        var totalBytes = 0L
        return intent.sources.map { source ->
            val h = source.head
            if (requireCurrent && (head(h.documentId) != h || organization.placement(h.documentId) != source.placement ||
                    source.placement in hidden || photoTrash.isTrashed(h.documentId))) {
                throw PhotoCopyConflict()
            }
            val chain = mutableListOf<DocumentRevision>()
            val visited = hashSetOf<String>()
            var revisionId = h.revisionId
            while (revisionId != null) {
                currentCoroutineContext().ensureActive()
                val current = revisionId
                if (!visited.add(current) || ++totalRows > MAX_BACKUP_REVISIONS) throw PhotoCopyConflict()
                val row = revision(current) ?: throw PhotoCopyConflict()
                totalBytes += row.snapshot.size
                if (totalBytes > MAX_BACKUP_SNAPSHOT_BYTES) throw PhotoCopyConflict()
                chain += row
                revisionId = row.previousRevisionId
            }
            if (chain.isEmpty() || requireCurrent && revisionCount(h.documentId) != chain.size.toLong()) {
                throw PhotoCopyConflict()
            }
            val photo = SnapshotCodec.decode(chain.first().snapshot).photo
            if (requireCurrent && !catalogMatches(h.documentId, photo)) throw PhotoCopyConflict()
            BackupDocument(h, source.placement, chain)
        }
    }

    private suspend fun catalogMatches(id: String, expected: StoredPhoto): Boolean {
        val row = catalog.find(id) ?: return false
        val decoded = SnapshotCodec.decode(row.metadata)
        return decoded.dimensions.isEmpty() && decoded.photo == expected
    }

    private suspend fun DocumentDao.unusedTarget(photo: StoredPhoto): Boolean {
        val id = photo.id.documentId
        return !transactions.isRetiredPhotoIdentity(id, photo.mediaId) &&
            head(id) == null && !hasRevisions(id) && !catalog.exists(id) &&
            organization.placement(id) == null && !journal.originExists(id)
    }

    private fun databaseFor(intent: OrganizationPhotoCopyIntent): PhotoCopyDatabase = object : PhotoCopyDatabase {
        override suspend fun <T> write(block: suspend PhotoCopyWriter.() -> T): T = transactions.write {
            requireReservation(intent)
            val documents = this
            val hidden = treeTrash.hiddenNodesInTransaction(organization)
            block(object : PhotoCopyWriter {
                override suspend fun receipt(operationId: UUID): PhotoCopyReceipt? {
                    if (operationId != intent.operationId) throw PhotoCopyConflict()
                    return readReceipt(intent)
                }

                override suspend fun acceptsDestination(id: String): Boolean =
                    id == intent.destination && id !in hidden && organization.node(id)?.kind in setOf(OrganizationKind.JOB, OrganizationKind.FOLDER)

                override suspend fun sourceIsUnchanged(source: BackupDocument, photo: StoredPhoto): Boolean {
                    val id = source.head.documentId
                    return documents.head(id) == source.head && organization.placement(id) == source.nodeId &&
                        source.nodeId !in hidden && !photoTrash.isTrashed(id) &&
                        documents.revisionCount(id) == source.revisions.size.toLong() && catalogMatches(id, photo) &&
                        source.revisions.all { expected ->
                            val current = documents.revision(expected.revisionId) ?: return@all false
                            current == expected.copy(snapshot = current.snapshot) && current.snapshot.contentEquals(expected.snapshot)
                        }
                }

                override suspend fun targetIsUnused(photo: StoredPhoto): Boolean = documents.unusedTarget(photo)

                override suspend fun insertCopy(target: BackupDocument, photo: StoredPhoto) {
                    if (target.nodeId != intent.destination || target.head.documentId != photo.id.documentId) {
                        throw PhotoCopyConflict()
                    }
                    val id = target.head.documentId
                    val metadata = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, photo))
                    require(metadata.size <= MAX_IMPORT_CATALOG_BYTES)
                    catalog.insert(PhotoImportRow(id, metadata))
                    target.revisions.asReversed().forEach { documents.insertRevision(it) }
                    documents.insertHead(target.head)
                    organization.insertPlacement(PhotoPlacement(id, intent.destination))
                }

                override suspend fun insertReceipt(receipt: PhotoCopyReceipt) {
                    if (receipt.operationId != intent.operationId || receipt.destination != intent.destination) {
                        throw PhotoCopyConflict()
                    }
                    val op = intent.operationId.toString()
                    for (origin in receipt.origins) {
                        journal.insertOrigin(PhotoCopyOriginRow(origin.targetId, op, origin.sourceId, origin.sourceRevision))
                    }
                    if (journal.complete(op, receipt.fingerprint) != 1) throw PhotoCopyConflict()
                }
            })
        }

        override suspend fun receipt(operationId: UUID): PhotoCopyReceipt? = transactions.read {
            if (operationId != intent.operationId) throw PhotoCopyConflict()
            readReceipt(intent)
        }
    }
}
