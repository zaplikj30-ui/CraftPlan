package cz.craftplan.app

import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class BackupTargetNotEmpty : IOException("Restore requires a clean workspace")
internal class BackupSourceNeedsReview : IOException("Resolve pending photo work before exporting")
internal class BackupPublicationUncertain(cause: Exception) : IOException("Restore result must be verified", cause)

/** First backend slice only: portable export and restore to an empty workspace.
 * An occupied workspace is never a substitute for the later explicit copy path. */
internal class PortableBackupStore(
    private val directory: File,
    private val syncDirectory: (File) -> Unit,
    private val rename: (File, File) -> Unit,
    private val transactions: DocumentTransactions,
    private val organizationDao: OrganizationDao,
    private val photoDao: PhotoImportDao,
    private val backupDao: BackupCatalogDao,
    private val copyDao: PhotoCopyDao,
    private val trashDao: PhotoTrashDao,
    private val noRecoverableDrafts: suspend () -> Boolean,
    private val availableBytes: (() -> Long)? = null,
    private val scratchDirectory: () -> File = { directory },
    private val verifyPhoto: (StoredPhoto, ByteArray) -> Unit,
) {
    /** Make a single Room read snapshot. Existing confirmed media/revisions are
     * immutable; reversible trash only changes placement and its journal. Future purge must
     * coordinate an explicit pin before this reader transaction is released. */
    private suspend fun confirmedCut(): BackupCut = transactions.read {
        if (!noRecoverableDrafts() || copyDao.hasPending()) throw BackupSourceNeedsReview()
        val nodes = organizationDao.nodes()
        val placements = organizationDao.publishedPlacements().associate { it.photoId to it.nodeId }
        var snapshots = 0L
        var rows = 0
        val documents = confirmedPhotoIds().map { id ->
            currentCoroutineContext().ensureActive()
            val h = head(id) ?: throw InvalidPortableBackup("Missing document")
            val chain = mutableListOf<DocumentRevision>()
            val visited = hashSetOf<String>()
            var revisionId = h.revisionId
            while (revisionId != null) {
                val current = revisionId
                if (!visited.add(current) || ++rows > 20_000) throw InvalidPortableBackup("Unusable revision chain")
                val row = revision(current) ?: throw InvalidPortableBackup("Missing revision")
                snapshots += row.snapshot.size
                if (snapshots > MAX_BACKUP_SNAPSHOT_BYTES) throw InvalidPortableBackup("Snapshot size limit")
                chain += row
                revisionId = row.previousRevisionId
            }
            if (chain.size.toLong() != revisionCount(id)) throw InvalidPortableBackup("Unlinked revision")
            val catalog = photoDao.find(id) ?: throw InvalidPortableBackup("Missing photo catalog")
            val photo = SnapshotCodec.decode(catalog.metadata)
            if (photo.dimensions.isNotEmpty() || photo.photo.id.name != id ||
                photo.photo != SnapshotCodec.decode(chain.first().snapshot).photo) {
                throw InvalidPortableBackup("Inconsistent photo catalog")
            }
            BackupDocument(h, placements[id], chain)
        }
        val stored = copyDao.completed()
        if (stored.size > documents.size || stored.size != copyDao.nonCancelledCount()) throw BackupSourceNeedsReview()
        val operations = stored.map { row ->
            val intent = OrganizationPhotoCopyIntentCodec.decode(row.intent)
            if (intent.operationId.toString() != row.operationId) throw InvalidPortableBackup("Copy operation ID differs")
            val mapping = copyDao.origins(row.operationId).map {
                PhotoCopyOrigin(it.targetId, it.sourceId, it.sourceRevision)
            }
            BackupCopyOperation(intent, PhotoCopyReceipt(intent.operationId, checkNotNull(row.fingerprint),
                intent.destination, mapping))
        }
        BackupCut(UUID.randomUUID().toString(), UUID.randomUUID().toString(), nodes, documents, operations, trashDao.all())
    }

    /** Caller owns this private temporary file and must later copy or discard it.
     * Creating the archive never sends it or replaces a user's existing file. */
    suspend fun exportToPrivateStage(): File {
        val cut = confirmedCut()
        val context = currentCoroutineContext()
        val stage = Files.createTempFile(scratchDirectory().toPath(), ".craftplan-backup-", ".zip").toFile()
        var completed = false
        try {
            PortableBackupArchive.writeForExport(stage, cut, beforeWrite = ::requireBackupSpace,
                checkpoint = { context.ensureActive() }) { photo ->
                // A legacy confirmed JPG can still be viewable in the editor even
                // though its bytes fail strict admission. Do not promise that a
                // backup can be restored unless export uses the same media gate.
                store(photo).readConfirmed().also { verifyPhoto(photo, it) }
            }
            context.ensureActive()
            completed = true
            return stage
        } finally {
            if (!completed) stage.delete()
        }
    }

    /** Input is copied into a bounded private stage. Decode/validation has no
     * effect on live data, and publication uses the existing FULL writer. */
    suspend fun restoreClean(source: InputStream, control: PortableBackupRestoreControl? = null): BackupCut =
        restoreClean(PortableBackupArchivePolicy.CLASSIC, control) { receive -> receive(source) }

    /** The system document must close successfully before validation and publication.
     * Local stream callers retain ownership of their supplied stream. */
    suspend fun restoreFromDocument(
        control: PortableBackupRestoreControl,
        openSource: () -> InputStream,
    ): BackupCut = restoreClean(PortableBackupArchivePolicy.CLASSIC, control) { receive ->
        openSource().use(receive)
    }

    /** Isolated QA entry points; no regular UI enables this profile. */
    internal suspend fun restoreZip64CleanCandidate(source: InputStream): BackupCut =
        restoreClean(PortableBackupArchivePolicy.ZIP64_CANDIDATE, control = null) { receive -> receive(source) }

    internal suspend fun restoreZip64CandidateFromDocument(openSource: () -> InputStream): BackupCut =
        restoreClean(PortableBackupArchivePolicy.ZIP64_CANDIDATE, control = null) { receive ->
            openSource().use(receive)
        }

    private suspend fun restoreClean(
        policy: PortableBackupArchivePolicy,
        control: PortableBackupRestoreControl?,
        withSource: ((InputStream) -> Unit) -> Unit,
    ): BackupCut {
        control?.checkpoint()
        if (transactions.read { backupDao.hasNonSyntheticWork() } || !noRecoverableDrafts()) {
            throw BackupTargetNotEmpty()
        }
        val context = currentCoroutineContext()
        val work = scratchDirectory()
        // Candidate-only. Normal restore neither reads nor writes this record.
        val journal = if (policy == PortableBackupArchivePolicy.ZIP64_CANDIDATE)
            PortableBackupRestoreJournal(work, syncDirectory) else null
        if (journal?.read() != null) throw IOException("Previous restore publication needs reconciliation")
        var journaled: PortableBackupRestoreJournal.Attempt? = null
        val stage = Files.createTempDirectory(work.toPath(), ".craftplan-restore-").toFile()
        val file = File(stage, "incoming.zip")
        val media = linkedMapOf<StoredPhoto, File>()
        // Final media that were definitely introduced during this attempt.
        // On uncertain DB commit these are intentionally retained.
        val prepared = linkedSetOf<File>()
        var bodyReachedCommit = false
        try {
            withSource { source ->
                FileOutputStream(file).use { output ->
                    receivePortableBackup(source, output, policy.maxBytes, {
                        StatFs(stage.absolutePath).availableBytes
                    }, {
                        context.ensureActive()
                        control?.checkpoint()
                    }) { control?.reportReceived(it) }
                    output.fd.sync()
                }
            }
            control?.beginValidation()
            val beforeStagingMedia: (Long) -> Unit = {
                context.ensureActive()
                control?.checkpoint()
                requireBackupSpace(it)
            }
            val stageMedia: (StoredPhoto, ByteArray) -> Unit = { photo, bytes ->
                context.ensureActive()
                control?.checkpoint()
                verifyPhoto(photo, bytes)
                control?.checkpoint()
                val privateFile = File(stage, photo.mediaId.toString())
                media[photo] = privateFile
                FileOutputStream(privateFile).use { output ->
                    output.write(bytes)
                    output.fd.sync()
                }
            }
            val cut = when (policy) {
                PortableBackupArchivePolicy.CLASSIC ->
                    PortableBackupArchive.readForRestore(file, beforeStagingMedia, stageMedia)
                PortableBackupArchivePolicy.ZIP64_CANDIDATE ->
                    PortableBackupArchive.readZip64CandidateForRestore(file, beforeStagingMedia, stageMedia)
            }
            // The archive is closed and every byte required for publication
            // was independently validated and synced in this private stage.
            // Release only our own received ZIP before allocating final media;
            // this neither edits the source document nor relaxes rollback.
            context.ensureActive()
            Files.delete(file.toPath())

            // Android's sandbox disallows the desktop NIO file-store query.
            // Query this app-private path using StatFs, as photo import does.
            // Actual writes and rollback still cover quota and concurrent allocations.
            val remaining = media.keys.sumOf { it.size.toLong() } +
                cut.documents.sumOf { document -> document.revisions.sumOf { it.snapshot.size.toLong() } } +
                cut.copyOperations.sumOf { OrganizationPhotoCopyIntentCodec.encode(it.intent).size.toLong() }
            requireBackupSpace(remaining)
            context.ensureActive()
            control?.beginPublication()

            try {
                transactions.write {
                    if (backupDao.hasNonSyntheticWork() || !noRecoverableDrafts()) throw BackupTargetNotEmpty()
                    if (journal != null) {
                        val reserved = media.keys.mapNotNull { photo ->
                            val name = photo.mediaFileName()
                            if (Files.notExists(File(directory, name).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                                PortableBackupRestoreJournal.Media(name, photo.size)
                            else null
                        }
                        val attempt = PortableBackupRestoreJournal.Attempt(UUID.randomUUID(), reserved)
                        journal.reserve(attempt)
                        journaled = attempt
                    }
                    // ZIP need not order parent before child. Validation already
                    // proved a finite acyclic graph; traverse indexed children once.
                    val children = cut.nodes.groupBy(OrganizationNode::parentId)
                    val queue = ArrayDeque(children[null].orEmpty())
                    while (queue.isNotEmpty()) {
                        val node = queue.removeFirst()
                        organizationDao.insertNode(node)
                        queue.addAll(children[node.id].orEmpty())
                    }
                    val photosById = media.keys.associateBy { it.id.name }
                    for (doc in cut.documents) {
                        context.ensureActive()
                        val photo = photosById.getValue(doc.head.documentId)
                        val destination = File(directory, photo.mediaFileName())
                        val didNotExist = Files.notExists(destination.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        // No overwriting an existing file: an unusable matching path safely blocks.
                        if (didNotExist) prepared += destination
                        store(photo) { media.getValue(photo).inputStream().use { it.readNBytes(photo.size + 1) } }
                            .prepareForNewRevision()
                        val catalog = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, photo))
                        require(catalog.size <= MAX_IMPORT_CATALOG_BYTES)
                        photoDao.insert(PhotoImportRow(doc.head.documentId, catalog))
                        doc.revisions.asReversed().forEach { insertRevision(it) }
                        insertHead(doc.head)
                        doc.nodeId?.let { organizationDao.insertPlacement(PhotoPlacement(doc.head.documentId, it)) }
                    }
                    for ((intent, receipt) in cut.copyOperations) {
                        context.ensureActive()
                        val op = intent.operationId.toString()
                        copyDao.reserve(PhotoCopyOperationRow(op, OrganizationPhotoCopyIntentCodec.encode(intent), null))
                        for (origin in receipt.origins) {
                            copyDao.insertOrigin(PhotoCopyOriginRow(origin.targetId, op, origin.sourceId, origin.sourceRevision))
                        }
                        check(copyDao.complete(op, receipt.fingerprint) == 1)
                    }
                    for (entry in cut.trashEntries) {
                        context.ensureActive()
                        trashDao.save(entry)
                    }
                    context.ensureActive()
                    bodyReachedCommit = true
                }
            } catch (error: Exception) {
                if (journal == null && !bodyReachedCommit && prepared.isNotEmpty()) {
                    // Cleanup only under the same writer lock and only with positive
                    // evidence that nobody has since published any of these paths.
                    try {
                        withContext(NonCancellable) {
                            transactions.write {
                                if (!backupDao.hasNonSyntheticWork()) {
                                    prepared.forEach { Files.deleteIfExists(it.toPath()) }
                                    syncDirectory(directory)
                                }
                            }
                        }
                    } catch (cleanup: Exception) {
                        if (error !== cleanup) error.addSuppressed(cleanup)
                    }
                }
                if (error is kotlinx.coroutines.CancellationException || !bodyReachedCommit) throw error
                throw BackupPublicationUncertain(error)
            }
            try {
                syncDirectory(directory)
                if (journal != null) journal.finish(checkNotNull(journaled))
            } catch (error: Exception) {
                throw BackupPublicationUncertain(error)
            }
            return cut
        } finally {
            // Only the stage and known filenames owned by this invocation.
            media.values.forEach { it.delete() }
            file.delete()
            stage.delete()
        }
    }

    // Admission estimate only, not a reservation: actual writes and rollback
    // still handle block allocation, quotas and concurrent space use.
    private fun requireBackupSpace(requiredBytes: Long) {
        val available = availableBytes?.invoke() ?: StatFs(directory.absolutePath).availableBytes
        if (requiredBytes > available) throw PhotoSpaceUnavailable()
    }

    private fun store(photo: StoredPhoto, load: () -> ByteArray = { error("Missing staged photo") }) =
        PrivatePhotoStore(directory, syncDirectory, rename, photo, load)
}
