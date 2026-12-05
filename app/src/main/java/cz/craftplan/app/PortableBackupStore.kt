package cz.craftplan.app

import android.os.StatFs
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class BackupCopyTargetChanged : IOException("A generated copy identity already exists")
internal class BackupCopyOperationConflict : IOException("Copy operation was confirmed for a different archive")
internal class BackupOrganizationTrashNeedsSupport : IOException("Workspace contains organization Trash that cannot yet be exported or updated by backup")
internal class BackupTargetNotEmpty : IOException("Restore requires a clean workspace")
internal class BackupImportedHistoryExportUnsupported : IOException("Export would omit local imported history evidence")
internal class BackupCopyTrashCleanupPending : IOException("Pending Trash cleanup blocks backup copy")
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
    private val copyReceiptDao: BackupCopyReceiptDao,
    private val organizationTrashDao: OrganizationTreeTrashDao,
    private val noRecoverableDrafts: suspend () -> Boolean,
    private val availableBytes: (() -> Long)? = null,
    private val scratchDirectory: () -> File = { directory },
    private val candidateCheckpoint: (CandidatePublicationPoint) -> Unit = {},
    private val trashRetirementQa: TrashPhotoRetirementQa? = null,
    private val publicationJournalDirectory: File = directory,
    private val allowOrganizationTrashCopy: Boolean = false,
    private val allowCopyHistoryForFixture: Boolean = false,
    private val verifyPhoto: (StoredPhoto, ByteArray) -> Unit,
) {
    private val copyPreparationOwner = Any()
    private val importedHistory get() = (transactions as? RoomDocumentTransactions)?.importedBackupHistory
    private val trashConfirmationOwner = Any()
    private val archiveAccess = if (directory.name.startsWith("storage-qa-")) fixtureArchiveAccess
        else WorkspaceArchiveAccess()

    private companion object {
        // All stores opened on a private retirement fixture share the permit,
        // including a store with no retirement capability doing an export.
        val fixtureArchiveAccess = WorkspaceArchiveAccess()
    }

    internal enum class CandidatePublicationPoint { AFTER_MEDIA_RENAME, BEFORE_DIRECT_RESTORE_COMMIT, AFTER_DATABASE_COMMIT }

    private fun directRestoreReceipts() =
        checkNotNull(transactions as? RoomDocumentTransactions).directRestoreReceipts

    /** Surface outcome only after successful filesystem reconciliation, under
     * the same archive exclusion used by a publisher. This receipt never
     * authorizes retaining or deleting a canonical media path. */
    internal suspend fun directRestoreResult(): BackupDirectRestoreReceipt? = archiveAccess.archive {
        reconcileZip64CandidatePublicationLocked()
        transactions.read { directRestoreReceipts().validatedSlot() }
    }

    internal suspend fun acknowledgeDirectRestore(expected: BackupDirectRestoreReceipt): Unit = archiveAccess.archive {
        reconcileZip64CandidatePublicationLocked()
        transactions.write {
            val dao = directRestoreReceipts()
            if (dao.validatedSlot() != expected ||
                dao.acknowledge(expected.operationId, expected.backupId, expected.snapshotCutId, expected.committed) != 1 ||
                dao.deleteEvidence(BackupDirectRestoreEvidence.from(expected).fingerprint) != 1) {
                throw BackupDirectRestoreNeedsReview()
            }
        }
    }

    /** Candidate only. Process-wide scratch lease and the same IMMEDIATE writer
     * serialize this with publication. We never infer ownership from a name alone. */
    internal suspend fun reconcileZip64CandidatePublication() =
        archiveAccess.archive { reconcileZip64CandidatePublicationLocked() }

    private suspend fun reconcileZip64CandidatePublicationLocked() {
        reconcileCopyCandidatePublication()
        val journal = PortableBackupRestoreJournal(scratchDirectory(), syncDirectory)
        transactions.write {
            val pending = journal.read() ?: return@write
            if (!noRecoverableDrafts()) throw IOException("Restore recovery found unresolved drafts")
            if (!backupDao.hasNonSyntheticWork()) {
                journal.discardUncommitted(pending, directory)
                return@write
            }
            // An occupied target may be a committed restore. Prove every journaled
            // object belongs to a current document before dropping the journal.
            // This branch never unlinks a photo.
            if (pending.media.isEmpty()) throw IOException("Restore outcome needs verification")
            for (record in pending.media) verifyPublishedMedia(journal, record)
            syncDirectory(directory)
            journal.finish(pending)
        }
    }

    private suspend fun DocumentDao.verifyPublishedMedia(
        journal: PortableBackupRestoreJournal, record: PortableBackupRestoreJournal.Media,
    ) {
        val catalog = photoDao.find(record.documentId) ?: throw IOException("Restore result lacks photo catalog")
        val photo = SnapshotCodec.decode(catalog.metadata).photo
        val head = head(record.documentId) ?: throw IOException("Restore result lacks document head")
        val revision = head.revisionId?.let { revision(it) } ?: throw IOException("Restore result lacks revision")
        if (photo.mediaFileName() != record.canonicalName || photo.size != record.size ||
            revision.documentId != record.documentId || revision.storageGeneration != head.storageGeneration ||
            sha256(revision.snapshot) != revision.snapshotDigest ||
            SnapshotCodec.decode(revision.snapshot).photo != photo ||
            !journal.matches(File(directory, record.canonicalName), record, requireFileKey = false)) {
            throw IOException("Restore result needs reconciliation")
        }
    }

    private fun copyJournal() = PortableBackupRestoreJournal(
        scratchDirectory(), syncDirectory, PortableBackupRestoreJournal.Mode.COPY)

    private suspend fun DocumentDao.isCopyDocumentClaimed(id: String): Boolean =
        transactions.isRetiredPhotoIdentity(id) || photoDao.exists(id) || head(id) != null || hasRevisions(id) ||
            organizationDao.placement(id) != null || trashDao.find(id) != null ||
            copyDao.originExists(id) || copyDao.refersToSourcePhoto(id)

    /** Room commits all organization/media ownership rows in one transaction.
     * With the startup gate closed, any mixed or inconsistent result is a
     * recovery failure, not a license to remove a file. */
    private suspend fun reconcileCopyCandidatePublication() {
        val journal = copyJournal()
        transactions.write {
            val pending = journal.read() ?: return@write
            if (pending.media.isEmpty() || !noRecoverableDrafts() || copyDao.hasPending()) {
                throw IOException("Copy recovery needs review")
            }
            val claimed = pending.media.map { isCopyDocumentClaimed(it.documentId) }
            when {
                claimed.none { it } -> journal.discardUncommitted(pending, directory)
                claimed.all { it } -> {
                    for (record in pending.media) verifyPublishedMedia(journal, record)
                    syncDirectory(directory)
                    journal.finish(pending)
                }
                else -> throw IOException("Copy has only partially verified ownership")
            }
        }
    }

    /** Make a single Room read snapshot. Existing confirmed media/revisions are
     * immutable; reversible trash only changes placement and its journal. Future purge must
     * coordinate an explicit pin before this reader transaction is released. */
    private suspend fun hasDetachedHistory() =
        importedHistory?.let { it.hasHistory() || it.hasArchived() } == true

    private suspend fun capturedBackup(
        allowOrganizationTrash: Boolean, includeTrash: Boolean, allowDetachedHistory: Boolean,
        policy: PortableBackupArchivePolicy,
    ): BackupWithImportedHistory = transactions.read {
        val detached = hasDetachedHistory()
        if (detached && !allowDetachedHistory) throw BackupImportedHistoryExportUnsupported()
        val full = readConfirmedCut(allowOrganizationTrash, policy = policy)
        val history = if (detached) projectDetachedRetirements(full, readDetachedHistory(checkNotNull(importedHistory)))
            else emptyList()
        val selected = selectPortableBackupTrash(full, includeTrash, policy)
        if (!includeTrash && history.isNotEmpty()) {
            // Validate before projecting so an opt-out cannot hide invalid evidence.
            PortableBackupArchive.verifyImportedHistory(full, history)
            BackupWithImportedHistory(selected, projectHistoryWithoutTrash(full, selected, history))
        } else BackupWithImportedHistory(selected, history)
    }

    private suspend fun projectDetachedRetirements(
        full: BackupCut, evidence: List<ImportedCopyHistoryEvidence>,
    ): List<ImportedCopyHistoryEvidence> {
        val room = checkNotNull(transactions as? RoomDocumentTransactions)
        val photoIds = full.documents.mapTo(hashSetOf()) { it.head.documentId }
        val nodeIds = full.nodes.mapTo(hashSetOf()) { it.id }
        val seen = hashMapOf<String, Boolean>()
        val seenNodes = hashMapOf<String, Boolean>()
        return evidence.map { bundle ->
            val retiredPhotos = hashSetOf<String>()
            val retiredNodes = hashSetOf<String>()
            for (record in bundle.audit) {
                currentCoroutineContext().ensureActive()
                val node = record.localDestinationId
                if (node != null && node !in nodeIds &&
                    (seenNodes[node] ?: organizationDao.isRetiredNode(node).also { seenNodes[node] = it })) retiredNodes += node
                for (link in record.links) for (id in listOfNotNull(link.localTargetId, link.localSourceId)) {
                    if (id !in photoIds && id !in bundle.locallyRetiredTargets &&
                        (seen[id] ?: room.hasCompletedPhotoRetirement(id).also { seen[id] = it })) retiredPhotos += id
                }
            }
            projectCompletedHistoryRetirements(full, bundle, retiredPhotos, retiredNodes)
        }
    }

    private suspend fun readDetachedHistory(dao: BackupImportHistoryDao): List<ImportedCopyHistoryEvidence> {
        val imported = dao.importedCount()
        val archived = dao.archivedCount()
        val bytes = dao.importedBytes() + dao.archivedBytes()
        if (imported + archived > PortableBackupArchive.MAX_HISTORY_BUNDLES ||
            bytes !in 0L..PortableBackupArchive.MAX_HISTORY_BYTES.toLong()) {
            throw InvalidPortableBackup("Detached history exceeds backup budget")
        }
        val importedBindings = dao.importedBindings()
        val archivedBindings = dao.archivedBindings()
        if (importedBindings.size.toLong() != imported || archivedBindings.size.toLong() != archived) {
            throw InvalidPortableBackup("Detached history binding is missing")
        }
        val result = ArrayList<ImportedCopyHistoryEvidence>(importedBindings.size + archivedBindings.size)
        suspend fun append(binding: BackupHistoryBundleBinding, raw: ByteArray?) {
            currentCoroutineContext().ensureActive()
            if (raw == null) throw InvalidPortableBackup("Detached history row is missing")
            result += ImportedCopyHistoryCodec.decode(raw, UUID.fromString(binding.operationId), binding.archiveSha256)
        }
        for (binding in importedBindings) append(binding, dao.evidence(binding.operationId))
        for (binding in archivedBindings) append(binding, dao.archivedEvidence(binding.operationId))
        return result.sortedBy { it.importOperation }
    }

    private suspend fun DocumentDao.readConfirmedCut(
        allowOrganizationTrash: Boolean,
        policy: PortableBackupArchivePolicy = PortableBackupArchivePolicy.CLASSIC,
        daos: BackupCutDaos = BackupCutDaos(organizationDao, photoDao, backupDao, copyDao, trashDao, organizationTrashDao),
    ): BackupCut {
        val (organizationDao, photoDao, backupDao, copyDao, trashDao, organizationTrashDao) = daos
        if (!allowOrganizationTrash && backupDao.hasOrganizationTrash()) throw BackupOrganizationTrashNeedsSupport()
        val organizationTrash = if (allowOrganizationTrash) organizationTrashDao.all() else emptyList()
        if (!noRecoverableDrafts() || copyDao.hasPending()) throw BackupSourceNeedsReview()
        val nodes = organizationDao.nodes()
        val placements = organizationDao.publishedPlacements().associate { it.photoId to it.nodeId }
        var snapshots = 0L
        var rows = 0
        val ids = confirmedPhotoIds()
        if (ids.size > policy.maxDocuments) throw InvalidPortableBackup("Document count limit")
        val documents = ids.map { id ->
            currentCoroutineContext().ensureActive()
            val h = head(id) ?: throw InvalidPortableBackup("Missing document")
            val chain = mutableListOf<DocumentRevision>()
            val visited = hashSetOf<String>()
            var revisionId = h.revisionId
            while (revisionId != null) {
                val current = revisionId
                if (!visited.add(current) || ++rows > policy.maxRevisions) throw InvalidPortableBackup("Unusable revision chain")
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
        val operations = readBackupCopyClaims(copyDao, documents.size)
        return BackupCut(UUID.randomUUID().toString(), UUID.randomUUID().toString(), nodes, documents, operations, trashDao.all(),
            organizationTrash = organizationTrash)
    }

    private suspend fun readBackupCopyClaims(copyDao: PhotoCopyDao, count: Int): List<BackupCopyOperation> {
        val stored = copyDao.completed()
        val retiredCount = copyDao.retiredTargetCount()
        if (retiredCount !in 0..MAX_BACKUP_RETIRED_COPY_TARGETS ||
            stored.size > count + retiredCount || stored.size != copyDao.nonCancelledCount()
        ) throw BackupSourceNeedsReview()
        var observedRetiredCount = 0
        return stored.map { row ->
            val intent = OrganizationPhotoCopyIntentCodec.decode(row.intent)
            if (intent.operationId.toString() != row.operationId) throw InvalidPortableBackup("Copy operation ID differs")
            val mapping = copyDao.origins(row.operationId).map {
                PhotoCopyOrigin(it.targetId, it.sourceId, it.sourceRevision)
            }
            val retired = if (retiredCount == 0) emptySet()
                else copyDao.retiredTargetsForOperation(row.operationId).toSet()
            observedRetiredCount += retired.size
            if (observedRetiredCount > retiredCount) throw BackupSourceNeedsReview()
            BackupCopyOperation(intent, PhotoCopyReceipt(intent.operationId, checkNotNull(row.fingerprint),
                intent.destination, mapping), retired)
        }.also {
            if (observedRetiredCount != retiredCount) throw BackupSourceNeedsReview()
        }
    }

    /** Group Trash checks complete current ownership but only reads history
     * for the exact selection. ZIP archive validation and limits stay separate. */
    internal suspend fun previewTrashPurgeFromWorkspace(
        selection: TrashPurgeSelection, protection: TrashPurgeProtection,
    ): TrashPurgePreview {
        if (protection.pendingWork || protection.backupOrRestoreActive) {
            return TrashPurgePreview.Refused(TrashPurgeRefusal.WORKSPACE_BUSY)
        }
        return archiveAccess.tryMaintenance {
            try {
                if (!PortableBackupRestoreJournal.definitelyAbsentForTrashPreview(publicationJournalDirectory)) {
                    TrashPurgePreview.Refused(TrashPurgeRefusal.WORKSPACE_BUSY)
                } else {
                    transactions.read {
                        scopedTrashPurge(selection, protection, BackupCutDaos(organizationDao, photoDao,
                            backupDao, copyDao, trashDao, organizationTrashDao))
                    }
                }
            } catch (_: BackupSourceNeedsReview) {
                TrashPurgePreview.Refused(TrashPurgeRefusal.WORKSPACE_BUSY)
            } catch (_: InvalidPortableBackup) {
                TrashPurgePreview.Refused(TrashPurgeRefusal.INVALID_CATALOG)
            } catch (_: IllegalArgumentException) {
                TrashPurgePreview.Refused(TrashPurgeRefusal.INVALID_CATALOG)
            }
        } ?: TrashPurgePreview.Refused(TrashPurgeRefusal.WORKSPACE_BUSY)
    }

    internal suspend fun prepareTrashPurgeConfirmation(
        selection: TrashPurgeSelection, protection: TrashPurgeProtection,
    ): TrashPurgeConfirmationPreview = TrashPurgeConfirmation.fromPreview(trashConfirmationOwner,
        previewTrashPurgeFromWorkspace(selection, protection))

    internal suspend fun isTrashPurgeConfirmationCurrent(
        confirmation: TrashPurgeConfirmation, currentSelection: TrashPurgeSelection, protection: TrashPurgeProtection,
    ): Boolean {
        if (!confirmation.belongsTo(trashConfirmationOwner)) return false
        return confirmation.stillMatches(trashConfirmationOwner, previewTrashPurgeFromWorkspace(currentSelection, protection))
    }

    /** Callable only by the isolated fixture that injects the QA capability.
     * The app factory never attaches it and there is no product UI entry point. */
    internal suspend fun prepareQaTrashPhotoRetirement(
        entry: PhotoTrashEntry, operation: UUID,
    ): PreparedTrashPhotoRetirement {
        checkNotNull(trashRetirementQa).checkFixtureDirectory(directory)
        val room = checkNotNull(transactions as? RoomDocumentTransactions)
        return archiveAccess.tryMaintenance {
            val prepared = room.writeTrashRetirement(checkNotNull(trashRetirementQa).expectedDatabase(directory)) { (records, cutDaos) ->
                verifyQaRetirementJournalsAreClear()
                if (records.receipt(operation.toString()) != null || records.groupReceipt(operation.toString()) != null) {
                    throw TrashPhotoRetirementConflict()
                }
                val scope = currentQaPhotoScope(entry, cutDaos)
                val workspace = records.workspace() ?: TrashRetirementWorkspace(0, UUID.randomUUID().toString())
                    .also { records.insertWorkspace(it) }
                PreparedTrashPhotoRetirement(workspace.workspaceId, operation, entry, scope.singlePhotoRetirementFingerprint())
            }
            syncDirectory(directory)
            prepared
        } ?: throw TrashPhotoRetirementConflict()
    }

    /** Catalog-only commit: removing one explicitly trashed test photo is
     * atomic with the receipt. The original media file is never unlinked. */
    internal suspend fun commitQaTrashPhotoRetirement(
        prepared: PreparedTrashPhotoRetirement,
    ): TrashPhotoRetirementReceipt {
        val qa = checkNotNull(trashRetirementQa).also { it.checkFixtureDirectory(directory) }
        val room = checkNotNull(transactions as? RoomDocumentTransactions)
        val editorPermit = qa.editors.tryTrash() ?: throw TrashPhotoRetirementConflict()
        return editorPermit.use {
            archiveAccess.tryMaintenance {
                val operation = prepared.operationId.toString()
                val requestSha256 = prepared.requestFingerprint()
                val result = room.writeTrashRetirement(checkNotNull(trashRetirementQa).expectedDatabase(directory)) { (records, cutDaos) ->
                    verifyQaRetirementJournalsAreClear()
                    val workspace = records.workspace() ?: throw TrashPhotoRetirementConflict()
                    if (workspace.workspaceId != prepared.workspaceId) throw TrashPhotoRetirementConflict()
                    if (records.groupReceipt(operation) != null) throw TrashPhotoRetirementConflict()
                    val prior = records.receipt(operation)
                    if (prior != null) {
                        if (prior.batchOperation != null || prior.workspaceId != prepared.workspaceId ||
                            prior.scopeSha256 != prepared.scopeSha256 ||
                            prior.documentId != prepared.selected.photoId || prior.requestSha256 != requestSha256
                        ) throw TrashPhotoRetirementConflict()
                        return@writeTrashRetirement prior
                    }
                    val scope = currentQaPhotoScope(prepared.selected, cutDaos)
                    if (scope.singlePhotoRetirementFingerprint() != prepared.scopeSha256) throw TrashPhotoRetirementConflict()
                    val photo = scope.documents.single()
                    val head = photo.head
                    if (records.hasRetiredIdentity(head.documentId, photo.media.mediaId.toString())) {
                        throw TrashPhotoRetirementConflict()
                    }
                    val name = photo.media.mediaFileName()
                    val file = File(directory, name)
                    val proof = PortableBackupRestoreJournal.mediaForStage(name, photo.media.size, file)
                    requireExactQaTrashMedia(file, proof)
                    if (cutDaos.organization.placement(head.documentId) != null ||
                        cutDaos.photoTrash.clear(head.documentId) != 1 ||
                        records.retireTrashCatalogEntry(head.documentId) != 1 ||
                        records.retireTrashRevisions(head.documentId, head.storageGeneration) != photo.revisionDigests.size ||
                        records.retireTrashHead(head.documentId, head.storageGeneration, checkNotNull(head.revisionId)) != 1
                    ) throw TrashPhotoRetirementConflict()
                    TrashPhotoRetirementReceipt(operation, workspace.workspaceId, prepared.scopeSha256, requestSha256,
                        head.documentId, photo.media.mediaId.toString(), photo.media.sha256, photo.media.size,
                        name, proof.fileKey, TRASH_MEDIA_PENDING)
                        .also { it.mediaProof(); records.record(it) }
                }
                syncDirectory(directory)
                if (room.readTrashRetirement { receipt(operation) } != result) throw TrashPhotoRetirementConflict()
                qa.afterDurableCommit()
                result
            } ?: throw TrashPhotoRetirementConflict()
        }
    }

    internal val canConfirmFixtureTrashPurge: Boolean get() = trashRetirementQa != null

    /** Isolated fixture only. Re-read inside the same writer used by commit;
     * callers cannot turn a read-only UI preview into authority to delete. */
    internal suspend fun prepareQaTrashGroupRetirement(
        selection: TrashPurgeSelection, operation: UUID, confirmation: TrashPurgeConfirmation? = null,
    ): PreparedTrashGroupRetirement {
        checkNotNull(trashRetirementQa).checkFixtureDirectory(directory)
        val room = checkNotNull(transactions as? RoomDocumentTransactions)
        val selected = selection.canonicalGroupSelection()
        return archiveAccess.tryMaintenance {
            val result = room.writeTrashRetirement(checkNotNull(trashRetirementQa).expectedDatabase(directory)) { (records, cut) ->
                val key = operation.toString()
                if (records.groupReceipt(key) != null || records.receipt(key) != null) {
                    throw TrashPhotoRetirementConflict()
                }
                val scope = currentQaGroupScope(selected, cut)
                if (confirmation != null && !confirmation.stillMatches(trashConfirmationOwner, scope)) {
                    throw TrashPhotoRetirementConflict()
                }
                val space = records.workspace() ?: TrashRetirementWorkspace(0, UUID.randomUUID().toString())
                    .also { records.insertWorkspace(it) }
                PreparedTrashGroupRetirement(space.workspaceId, operation, scope.selection, scope.groupRetirementFingerprint())
            }
            syncDirectory(directory)
            result
        } ?: throw TrashPhotoRetirementConflict()
    }

    /** Catalog retirement and all per-member proofs use one Room commit;
     * media remains intact and no operation from the regular app can invoke this. */
    internal suspend fun commitQaTrashGroupRetirement(
        prepared: PreparedTrashGroupRetirement, confirmation: TrashPurgeConfirmation? = null,
    ): TrashGroupRetirementReceipt {
        val frozen = prepared.copy(selected = prepared.selected.canonicalGroupSelection())
        val qa = checkNotNull(trashRetirementQa).also { it.checkFixtureDirectory(directory) }
        val room = checkNotNull(transactions as? RoomDocumentTransactions)
        val editorPermit = qa.editors.tryTrash() ?: throw TrashPhotoRetirementConflict()
        return editorPermit.use {
            archiveAccess.tryMaintenance {
                val key = frozen.operationId.toString()
                val fingerprint = frozen.requestFingerprint()
                val result = room.writeTrashRetirement(checkNotNull(trashRetirementQa).expectedDatabase(directory)) { (records, cut) ->
                    requireQaGroupJournalsAbsent()
                    if (records.workspace()?.workspaceId != frozen.workspaceId || records.receipt(key) != null) {
                        throw TrashPhotoRetirementConflict()
                    }
                    val prior = records.groupReceipt(key)
                    if (prior != null) {
                        if (prior.workspaceId != frozen.workspaceId || prior.scopeSha256 != frozen.scopeSha256 ||
                            prior.requestSha256 != fingerprint
                        ) throw TrashPhotoRetirementConflict()
                        records.requireQaGroupMemberProofs(prior)
                        return@writeTrashRetirement prior
                    }

                    val scope = currentQaGroupScope(frozen.selected, cut)
                    if (scope.groupRetirementFingerprint() != frozen.scopeSha256 ||
                        (confirmation != null && !confirmation.stillMatches(trashConfirmationOwner, scope))
                    ) throw TrashPhotoRetirementConflict()
                    // Do not change a surviving target's historical state while an
                    // older confirmed deletion can still require that exact copy.
                    if (scope.retainedCopyProofSha256 != null && records.pendingGroupOperations().isNotEmpty()) {
                        throw TrashPhotoRetirementConflict()
                    }
                    if (cut.copies.retiredTargetCount() + scope.copiedTargetsToRetire.size > MAX_BACKUP_RETIRED_COPY_TARGETS) {
                        throw TrashPhotoRetirementConflict()
                    }
                    val nodeProofs = scope.nodes.map { TrashNodeRetirement(it.id, key) }
                    val memberProofs = scope.documents.map { item ->
                        currentCoroutineContext().ensureActive()
                        val id = item.head.documentId
                        val mediaId = item.media.mediaId.toString()
                        if (records.hasRetiredIdentity(id, mediaId) || cut.copies.hasRetiredTarget(id) ||
                            cut.copies.originExists(id) != (id in scope.copiedTargetsToRetire) ||
                            (scope.retainedCopyProofSha256 == null && cut.copies.refersToSourcePhoto(id))
                        ) throw TrashPhotoRetirementConflict()
                        val name = item.media.mediaFileName()
                        val file = File(directory, name)
                        val proof = PortableBackupRestoreJournal.mediaForStage(name, item.media.size, file)
                        requireExactQaTrashMedia(file, proof)
                        TrashPhotoRetirementReceipt(UUID.randomUUID().toString(), frozen.workspaceId, frozen.scopeSha256,
                            fingerprint, id, mediaId, item.media.sha256, item.media.size,
                            name, proof.fileKey, TRASH_MEDIA_BATCH_DEFERRED, key).also { it.mediaProof() }
                    }
                    for (id in scope.copiedTargetsToRetire.sorted()) {
                        currentCoroutineContext().ensureActive()
                        cut.copies.insertRetiredTarget(PhotoCopyRetiredTarget(id))
                    }
                    val selectedPhotoIds = scope.selection.photos.mapTo(hashSetOf()) { it.photoId }
                    for (item in scope.documents) {
                        currentCoroutineContext().ensureActive()
                        val head = item.head
                        val id = head.documentId
                        if (id in selectedPhotoIds) {
                            if (cut.photoTrash.clear(id) != 1) throw TrashPhotoRetirementConflict()
                        } else if (item.placement == null || cut.organization.deletePlacement(id) != 1 ||
                            cut.photoTrash.find(id) != null
                        ) throw TrashPhotoRetirementConflict()
                        if (records.retireTrashCatalogEntry(id) != 1 ||
                            records.retireTrashRevisions(id, head.storageGeneration) != item.revisionDigests.size ||
                            records.retireTrashHead(id, head.storageGeneration, checkNotNull(head.revisionId)) != 1
                        ) throw TrashPhotoRetirementConflict()
                    }
                    for (marker in scope.selection.branches) {
                        if (cut.organizationTrash.clear(marker.rootId, marker.token) != 1) {
                            throw TrashPhotoRetirementConflict()
                        }
                    }
                    for (node in scope.nodes.trashLeavesFirst()) {
                        currentCoroutineContext().ensureActive()
                        records.retireNode(TrashNodeRetirement(node.id, key))
                        if (records.deleteRetiredNode(node.id, node.parentId) != 1) throw TrashPhotoRetirementConflict()
                    }
                    for (member in memberProofs) {
                        if (member.operationId == key || records.groupReceipt(member.operationId) != null) {
                            throw TrashPhotoRetirementConflict()
                        }
                        records.record(member)
                    }
                    TrashGroupRetirementReceipt(key, frozen.workspaceId, frozen.scopeSha256, fingerprint,
                        nodeProofs.size, memberProofs.size,
                        trashGroupMembersFingerprint(nodeProofs, memberProofs, scope.retainedCopyProofSha256),
                        scope.retainedCopyProofSha256)
                        .also { records.recordGroup(it) }
                }
                syncDirectory(directory)
                room.readTrashRetirement {
                    if (groupReceipt(key) != result) throw TrashPhotoRetirementConflict()
                    requireQaGroupMemberProofs(result)
                }
                qa.afterDurableCommit()
                result
            } ?: throw TrashPhotoRetirementConflict()
        }
    }

    /** Recover only already-committed groups in this private fixture. No new
     * selection or approval is synthesized and no unrelated files are scanned. */
    internal suspend fun hasQaPendingTrashGroups(): Boolean {
        checkNotNull(trashRetirementQa).checkFixtureDirectory(directory)
        val room = checkNotNull(transactions as? RoomDocumentTransactions)
        return room.readTrashRetirement { pendingGroupOperations().isNotEmpty() }
    }

    /** A read-only view of the committed deletion receipts. In ARMED state a
     * missing file is observable, not durably complete. A read never advances cleanup. */
    internal suspend fun readQaPendingTrashProgress(): List<TrashGroupProgress> {
        val qa = checkNotNull(trashRetirementQa)
        val room = checkNotNull(transactions as? RoomDocumentTransactions)
        return archiveAccess.tryMaintenance {
            requireQaGroupJournalsAbsent()
            room.readCheckedTrashRetirement(qa.expectedDatabase(directory)) {
                val operations = pendingGroupOperations()
                if (operations.isEmpty()) return@readCheckedTrashRetirement emptyList()
                val workspaceId = workspace()?.workspaceId ?: throw TrashPhotoRetirementConflict()
                operations.map { operation ->
                    currentCoroutineContext().ensureActive()
                    val group = groupReceipt(operation) ?: throw TrashPhotoRetirementConflict()
                    if (group.workspaceId != workspaceId) throw TrashPhotoRetirementConflict()
                    val members = requireQaGroupMemberProofs(group)
                    TrashGroupProgress(group.nodeCount, members.map { member ->
                        currentCoroutineContext().ensureActive()
                        val proof = member.mediaProof()
                        val file = File(directory, proof.canonicalName)
                        try {
                            if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) {
                                when (member.cleanupPhase) {
                                    TRASH_MEDIA_ARMED -> TrashFileProgress.REMOVED_UNCONFIRMED
                                    TRASH_MEDIA_COMPLETE -> TrashFileProgress.COMPLETE
                                    else -> TrashFileProgress.UNVERIFIED
                                }
                            } else if (member.cleanupPhase == TRASH_MEDIA_COMPLETE) {
                                TrashFileProgress.UNVERIFIED
                            } else {
                                requireExactQaTrashMedia(file, proof)
                                TrashFileProgress.WAITING
                            }
                        } catch (_: IOException) {
                            TrashFileProgress.UNVERIFIED
                        } catch (_: android.system.ErrnoException) {
                            TrashFileProgress.UNVERIFIED
                        }
                    })
                }
            }
        } ?: throw TrashPhotoRetirementConflict()
    }

    internal suspend fun resumeQaConfirmedTrashGroups(): Int {
        checkNotNull(trashRetirementQa).checkFixtureDirectory(directory)
        val room = checkNotNull(transactions as? RoomDocumentTransactions)
        val pending = room.readTrashRetirement { pendingGroupOperations() }
        for (operation in pending) {
            currentCoroutineContext().ensureActive()
            val receipt = room.readTrashRetirement { groupReceipt(operation) } ?: throw TrashPhotoRetirementConflict()
            cleanupQaRetiredTrashGroupFromReceipt(receipt)
        }
        return pending.size
    }

    /** Commit file ownership before arming, then sync
     * media removals before recording completion. A failed operation may
     * leave armed files missing, but never assumes a missing unarmed file
     * was removed by us. */
    internal suspend fun cleanupQaRetiredTrashGroup(
        prepared: PreparedTrashGroupRetirement,
    ): TrashGroupRetirementReceipt {
        val frozen = prepared.copy(selected = prepared.selected.canonicalGroupSelection())
        checkNotNull(trashRetirementQa).checkFixtureDirectory(directory)
        val room = checkNotNull(transactions as? RoomDocumentTransactions)
        val receipt = room.readTrashRetirement { groupReceipt(frozen.operationId.toString()) }
            ?: throw TrashPhotoRetirementConflict()
        if (receipt.workspaceId != frozen.workspaceId || receipt.scopeSha256 != frozen.scopeSha256 ||
            receipt.requestSha256 != frozen.requestFingerprint()) throw TrashPhotoRetirementConflict()
        return cleanupQaRetiredTrashGroupFromReceipt(receipt)
    }

    private suspend fun cleanupQaRetiredTrashGroupFromReceipt(
        expected: TrashGroupRetirementReceipt,
    ): TrashGroupRetirementReceipt {
        val qa = checkNotNull(trashRetirementQa).also { it.checkFixtureDirectory(directory) }
        val room = checkNotNull(transactions as? RoomDocumentTransactions)
        val editorPermit = qa.editors.tryTrash() ?: throw TrashPhotoRetirementConflict()
        return editorPermit.use {
            archiveAccess.tryMaintenance {
                val key = expected.operationId
                val (group, armed) = room.writeTrashRetirement(checkNotNull(trashRetirementQa).expectedDatabase(directory)) { (records, cut) ->
                    val (group, members) = requireQaGroupCleanupAuthorization(expected, records, cut)
                    val phase = members.firstOrNull()?.cleanupPhase
                    if (members.any { it.cleanupPhase != phase }) throw TrashPhotoRetirementConflict()
                    when (phase) {
                        null -> if (members.isEmpty()) group to members else throw TrashPhotoRetirementConflict()
                        TRASH_MEDIA_ARMED, TRASH_MEDIA_COMPLETE -> group to members
                        TRASH_MEDIA_BATCH_DEFERRED -> {
                            preflightQaGroupMedia(members)
                            group to members.map {
                                if (records.advanceCleanup(it.operationId, TRASH_MEDIA_BATCH_DEFERRED, TRASH_MEDIA_ARMED) != 1) {
                                    throw TrashPhotoRetirementConflict()
                                }
                                it.copy(cleanupPhase = TRASH_MEDIA_ARMED)
                            }
                        }
                        else -> throw TrashPhotoRetirementConflict()
                    }
                }
                syncDirectory(directory)
                room.readTrashRetirement {
                    if (groupReceipt(key) != group || groupPhotos(key) != armed) throw TrashPhotoRetirementConflict()
                }
                val completed = room.writeTrashRetirement(checkNotNull(trashRetirementQa).expectedDatabase(directory)) { (records, cut) ->
                    val (visible, members) = requireQaGroupCleanupAuthorization(expected, records, cut)
                    if (visible != group || members != armed) throw TrashPhotoRetirementConflict()
                    preflightQaGroupMedia(members)
                    for (member in members) {
                        currentCoroutineContext().ensureActive()
                        if (member.cleanupPhase == TRASH_MEDIA_COMPLETE) continue
                        if (member.cleanupPhase != TRASH_MEDIA_ARMED) throw TrashPhotoRetirementConflict()
                        val proof = member.mediaProof()
                        val file = File(directory, proof.canonicalName)
                        if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS)) {
                            requireExactQaTrashMedia(file, proof)
                            Files.delete(file.toPath())
                            qa.afterMediaUnlink()
                        }
                    }
                    syncDirectory(directory)
                    members.map {
                        val file = File(directory, it.mediaProof().canonicalName)
                        if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS)) throw TrashPhotoRetirementConflict()
                        if (it.cleanupPhase == TRASH_MEDIA_COMPLETE) it else {
                            if (records.advanceCleanup(it.operationId, TRASH_MEDIA_ARMED, TRASH_MEDIA_COMPLETE) != 1) {
                                throw TrashPhotoRetirementConflict()
                            }
                            it.copy(cleanupPhase = TRASH_MEDIA_COMPLETE)
                        }
                    }
                }
                syncDirectory(directory)
                room.readTrashRetirement {
                    if (groupReceipt(key) != group || groupPhotos(key) != completed) throw TrashPhotoRetirementConflict()
                }
                group
            } ?: throw TrashPhotoRetirementConflict()
        }
    }

    private suspend fun preflightQaGroupMedia(members: List<TrashPhotoRetirementReceipt>) {
        for (member in members) {
            currentCoroutineContext().ensureActive()
            val proof = member.mediaProof()
            val file = File(directory, proof.canonicalName)
            val missing = Files.notExists(file.toPath(), NOFOLLOW_LINKS)
            when (member.cleanupPhase) {
                TRASH_MEDIA_BATCH_DEFERRED -> {
                    if (missing) throw TrashPhotoRetirementConflict()
                    requireExactQaTrashMedia(file, proof)
                }
                TRASH_MEDIA_ARMED -> if (!missing) requireExactQaTrashMedia(file, proof)
                TRASH_MEDIA_COMPLETE -> if (!missing) throw TrashPhotoRetirementConflict()
                else -> throw TrashPhotoRetirementConflict()
            }
        }
    }

    private suspend fun DocumentDao.requireQaGroupCleanupAuthorization(
        expected: TrashGroupRetirementReceipt, records: TrashPhotoRetirementDao, cut: BackupCutDaos,
    ): Pair<TrashGroupRetirementReceipt, List<TrashPhotoRetirementReceipt>> {
        requireQaGroupJournalsAbsent()
        val group = records.groupReceipt(expected.operationId) ?: throw TrashPhotoRetirementConflict()
        if (group != expected || records.workspace()?.workspaceId != expected.workspaceId) {
            throw TrashPhotoRetirementConflict()
        }
        val photos = records.requireQaGroupMemberProofs(group)
        val nodes = records.groupNodes(group.operationId)
        if (nodes.any { cut.organization.node(it.nodeId) != null || cut.organizationTrash.marker(it.nodeId) != null }) {
            throw TrashPhotoRetirementConflict()
        }
        for (photo in photos) {
            val id = photo.documentId
            if (head(id) != null || hasRevisions(id) || cut.photos.exists(id) || cut.organization.placement(id) != null ||
                cut.photoTrash.find(id) != null ||
                (cut.copies.originExists(id) && (group.retainedCopyProofSha256 == null || !cut.copies.hasRetiredTarget(id))) ||
                (group.retainedCopyProofSha256 == null && cut.copies.refersToSourcePhoto(id))
            ) throw TrashPhotoRetirementConflict()
        }
        val snapshot = readTrashOwnership(cut)
        val mediaIds = photos.mapTo(hashSetOf()) { it.mediaId }
        val mediaNames = photos.mapTo(hashSetOf()) { it.cleanupName }
        val nodeIds = nodes.mapTo(hashSetOf()) { it.nodeId }
        if (snapshot.mediaIds.any { it.toString() in mediaIds } ||
            snapshot.mediaNames.any { it in mediaNames } ||
            (group.retainedCopyProofSha256 == null && snapshot.copies.any { operation ->
                operation.intent.destination in nodeIds || operation.intent.sources.any { it.placement in nodeIds }
            })
        ) throw TrashPhotoRetirementConflict()
        if (group.retainedCopyProofSha256 != null && photos.any { it.cleanupPhase != TRASH_MEDIA_COMPLETE }) {
            val current = retainedCopyProofSha256(snapshot, cut, photos.associate { photo ->
                val proof = photo.mediaProof()
                photo.documentId to TrashSourceMedia(photo.mediaId, photo.mediaSha256, proof.size,
                    proof.canonicalName, proof.fileKey)
            }, nodeIds, sourceRevisionsRetired = true)
            if (current != group.retainedCopyProofSha256) throw TrashPhotoRetirementConflict()
        }
        return group to photos
    }

    private data class TrashSourceMedia(
        val id: String,
        val sha256: String,
        val bytes: Int,
        val name: String,
        val fileKey: String? = null,
    )

    /** Compare every retained target to the independent live catalog and the exact
     * source bytes. Operates under archive maintenance, and under the Room writer
     * both before logical retirement and before removing any file. */
    private suspend fun DocumentDao.retainedCopyProofSha256(
        workspace: TrashOwnership, daos: BackupCutDaos, sources: Map<String, TrashSourceMedia>,
        nodesBeingRetired: Set<String>,
        sourceRevisionsRetired: Boolean = false,
    ): String? {
        val affected = workspace.copies.flatMap { operation ->
            val wholeReceipt = operation.intent.destination in nodesBeingRetired ||
                operation.intent.sources.any { it.placement in nodesBeingRetired } ||
                operation.receipt.origins.any { it.targetId in sources }
            operation.receipt.origins.filter { wholeReceipt || it.sourceId in sources }
                .map { Triple(operation, it, wholeReceipt) }
        }.sortedBy { it.second.targetId }
        if (affected.isEmpty()) return null
        val hiddenNodes = daos.organizationTrash.hiddenNodesInTransaction(daos.organization)
        val trashedPhotos = workspace.photoMarkers.filterNot { it.restoredToRecovery }.mapTo(hashSetOf()) { it.photoId }
        var expandedProof = false
        val proofs = affected.map { (operation, origin, wholeReceipt) ->
            currentCoroutineContext().ensureActive()
            val source = sources[origin.sourceId]
            val pin = operation.intent.sources.single { it.head.documentId == origin.sourceId }.head
            revision(origin.sourceRevision)?.let { row ->
                if ((sourceRevisionsRetired && source != null) || row.documentId != origin.sourceId ||
                    row.storageGeneration != pin.storageGeneration || row.previousRevisionId != pin.previousRevisionId) {
                    throw TrashPhotoRetirementConflict()
                }
            }
            val base = listOf(operation.receipt.operationId.toString(), operation.receipt.fingerprint,
                origin.sourceId, origin.sourceRevision, origin.targetId)
            val alreadyRetired = origin.targetId in operation.retiredTargetIds
            if (wholeReceipt || alreadyRetired) expandedProof = true
            if (origin.targetId in sources) {
                if (alreadyRetired != sourceRevisionsRetired) throw TrashPhotoRetirementConflict()
                // Same immutable origin pair before and after the atomic marker insertion.
                return@map base + "selected-target"
            }
            if (alreadyRetired) return@map base + "historical-target"

            if (origin.targetId !in workspace.heads || (source != null &&
                    (origin.targetId in trashedPhotos || workspace.placements[origin.targetId] in hiddenNodes))) {
                throw TrashPhotoRetirementConflict()
            }
            val catalog = daos.photos.find(origin.targetId) ?: throw TrashPhotoRetirementConflict()
            val target = SnapshotCodec.decode(catalog.metadata).photo
            val name = target.mediaFileName()
            if (target.id.documentId != origin.targetId || (source != null &&
                    (target.mediaId.toString() == source.id || name == source.name ||
                        target.sha256 != source.sha256 || target.size != source.bytes))) {
                throw TrashPhotoRetirementConflict()
            }
            val targetFile = File(directory, name)
            val media = PortableBackupRestoreJournal.mediaForStage(name, target.size, targetFile)
            if (source != null) {
                val sourceKey = source.fileKey ?: PortableBackupRestoreJournal.mediaForStage(
                    source.name, source.bytes, File(directory, source.name)).fileKey
                if (media.fileKey == sourceKey) throw TrashPhotoRetirementConflict()
            }
            requireExactQaTrashMedia(targetFile, media)
            base + listOf(target.mediaId.toString(), name, target.sha256, target.size.toString(), media.fileKey)
        }
        // Keep v12/v13 source-only pending records replayable byte-for-byte.
        val domain = if (expandedProof) "craftplan-trash-copy-topology-proof-1" else "craftplan-trash-retained-copy-proof-1"
        return trashGroupHash(domain) {
            writeInt(proofs.size)
            proofs.forEach { row ->
                if (expandedProof) writeInt(row.size)
                row.forEach { writeUTF(it) }
            }
        }
    }

    private class TrashOwnership(
        val nodes: List<OrganizationNode>,
        val nodeIds: Set<String>,
        val heads: Map<String, DocumentHead>,
        val placements: Map<String, String?>,
        val photoMarkers: List<PhotoTrashEntry>,
        val branchMarkers: List<OrganizationTrashMarker>,
        val mediaIds: Set<UUID>,
        val mediaNames: Set<String>,
        val copies: List<BackupCopyOperation>,
    )

    /** Only the current catalog/head metadata of unrelated photos is inspected.
     * Each row is bounded and verified; it is not accumulated with snapshots. */
    private suspend fun DocumentDao.readTrashOwnership(daos: BackupCutDaos): TrashOwnership {
        if (!noRecoverableDrafts() || daos.copies.hasPending() || daos.copies.hasDanglingOrigins() ||
            daos.photos.hasUnownedTrashCatalog()) throw BackupSourceNeedsReview()
        val nodes = daos.organization.nodes()
        val nodeIds = PortableBackupArchive.verifyOrganizationMetadata(nodes).keys
        val published = daos.organization.publishedPlacements().associate { it.photoId to it.nodeId }
        val heads = linkedMapOf<String, DocumentHead>()
        val placements = linkedMapOf<String, String?>()
        val mediaIds = hashSetOf<UUID>()
        val names = hashSetOf<String>()
        for (id in confirmedPhotoIds()) {
            currentCoroutineContext().ensureActive()
            val h = head(id) ?: throw InvalidPortableBackup("Missing Trash ownership head")
            val current = h.revisionId?.let { revision(it) } ?: throw InvalidPortableBackup("Missing Trash ownership revision")
            val catalog = daos.photos.find(id) ?: throw InvalidPortableBackup("Missing Trash ownership catalog")
            val metadata = SnapshotCodec.decode(catalog.metadata)
            val photo = metadata.photo
            val node = published[id]
            if (h.documentId != id || current.documentId != id || current.storageGeneration != h.storageGeneration ||
                current.previousRevisionId != h.previousRevisionId || current.editGeneration <= 0 ||
                sha256(current.snapshot) != current.snapshotDigest ||
                metadata.dimensions.isNotEmpty() || photo.id.documentId != id ||
                SnapshotCodec.decode(current.snapshot).photo != photo ||
                node != null && node !in nodeIds || !mediaIds.add(photo.mediaId) || !names.add(photo.mediaFileName())
            ) throw InvalidPortableBackup("Conflicting Trash ownership")
            heads[id] = h
            placements[id] = node
        }
        if (published.keys.any { it !in heads }) throw InvalidPortableBackup("Unknown Trash placement owner")
        val photoMarkers = daos.photoTrash.all()
        val branchMarkers = daos.organizationTrash.all()
        val copies = readBackupCopyClaims(daos.copies, heads.size)
        PortableBackupArchive.verifyTrashMetadata(photoMarkers, placements, nodes, branchMarkers)
        PortableBackupArchive.verifyCopyMetadata(copies, heads.keys)
        return TrashOwnership(nodes, nodeIds, heads, placements, photoMarkers, branchMarkers, mediaIds, names, copies)
    }

    private suspend fun DocumentDao.scopedTrashPurge(
        selected: TrashPurgeSelection, protection: TrashPurgeProtection, daos: BackupCutDaos,
    ): TrashPurgePreview {
        if (selected.photos.isEmpty() && selected.branches.isEmpty()) {
            return TrashPurgePreview.Refused(TrashPurgeRefusal.EMPTY_SELECTION)
        }
        val workspace = readTrashOwnership(daos)
        val children = workspace.nodes.groupBy { it.parentId }
        val pending = ArrayDeque(selected.branches.map { it.rootId })
        val affectedNodes = hashSetOf<String>()
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (affectedNodes.add(current)) children[current].orEmpty().forEach { pending.addLast(it.id) }
        }
        val affectedDocuments = selected.photos.mapTo(hashSetOf()) { it.photoId }
        for ((id, node) in workspace.placements) if (node in affectedNodes) affectedDocuments += id
        var rows = 0
        var snapshotBytes = 0L
        val histories = affectedDocuments.sorted().mapNotNull { id ->
            val h = workspace.heads[id] ?: return@mapNotNull null // Exact marker check classifies stale selection.
            val chain = arrayListOf<DocumentRevision>()
            val visited = hashSetOf<String>()
            var revisionId = h.revisionId
            while (revisionId != null) {
                currentCoroutineContext().ensureActive()
                val current = revisionId
                if (!visited.add(current) || ++rows > MAX_BACKUP_REVISIONS) {
                    throw InvalidPortableBackup("Unusable selected Trash revision chain")
                }
                val record = revision(current) ?: throw InvalidPortableBackup("Missing Trash revision")
                snapshotBytes += record.snapshot.size
                if (snapshotBytes > MAX_BACKUP_SNAPSHOT_BYTES) throw InvalidPortableBackup("Selected Trash snapshot size limit")
                chain += record
                revisionId = record.previousRevisionId
            }
            if (chain.size.toLong() != revisionCount(id)) throw InvalidPortableBackup("Unlinked Trash revision")
            BackupDocument(h, workspace.placements[id], chain)
        }
        val media = PortableBackupArchive.verifyDocumentHistory(histories, workspace.nodeIds)
            .associateBy { it.id.documentId }
        val scope = calculateVerifiedTrashPurge(workspace.nodes, histories, workspace.copies, workspace.photoMarkers,
            workspace.branchMarkers, media, selected, protection,
            allowHistoricalCopySource = trashRetirementQa != null, allowCompletedCopyTargets = trashRetirementQa != null)
        if (scope !is TrashPurgePreview.Scope || trashRetirementQa == null) return scope
        return try {
            scope.copy(retainedCopyProofSha256 = retainedCopyProofSha256(workspace, daos,
                scope.documents.associate { item ->
                    val photo = item.media
                    item.head.documentId to TrashSourceMedia(photo.mediaId.toString(), photo.sha256, photo.size,
                        photo.mediaFileName())
                }, scope.nodes.mapTo(hashSetOf()) { it.id }))
        } catch (_: IOException) {
            TrashPurgePreview.Refused(TrashPurgeRefusal.COPY_PROVENANCE)
        } catch (_: android.system.ErrnoException) {
            TrashPurgePreview.Refused(TrashPurgeRefusal.COPY_PROVENANCE)
        }
    }

    private fun requireQaGroupJournalsAbsent() {
        if (!PortableBackupRestoreJournal.definitelyAbsentForTrashPreview(publicationJournalDirectory)) {
            throw TrashPhotoRetirementConflict()
        }
    }

    private suspend fun DocumentDao.currentQaGroupScope(
        selected: TrashPurgeSelection, cut: BackupCutDaos,
    ): TrashPurgePreview.Scope {
        requireQaGroupJournalsAbsent()
        val scope = scopedTrashPurge(selected,
            TrashPurgeProtection(false, false, emptySet(), emptySet(), emptySet()), cut)
            as? TrashPurgePreview.Scope ?: throw TrashPhotoRetirementConflict()
        val affected = scope.nodes.mapTo(hashSetOf()) { it.id }
        if (affected.isNotEmpty() && cut.organization.pendingPlacements().any { it.nodeId in affected }) {
            throw TrashPhotoRetirementConflict()
        }
        return scope
    }

    private suspend fun TrashPhotoRetirementDao.requireQaGroupMemberProofs(
        group: TrashGroupRetirementReceipt,
    ): List<TrashPhotoRetirementReceipt> {
        val photos = groupPhotos(group.operationId)
        val nodes = groupNodes(group.operationId)
        if (nodes.size != group.nodeCount || photos.size != group.photoCount ||
            photos.any { it.cleanupPhase != photos.firstOrNull()?.cleanupPhase } ||
            group.retainedCopyProofSha256?.let { !it.matches(Regex("[0-9a-f]{64}")) } == true ||
            trashGroupMembersFingerprint(nodes, photos, group.retainedCopyProofSha256) != group.membersSha256 || photos.any {
                it.workspaceId != group.workspaceId || it.scopeSha256 != group.scopeSha256 ||
                    it.requestSha256 != group.requestSha256 ||
                    (it.cleanupPhase != TRASH_MEDIA_BATCH_DEFERRED && it.cleanupPhase != TRASH_MEDIA_ARMED &&
                        it.cleanupPhase != TRASH_MEDIA_COMPLETE)
            }
        ) throw TrashPhotoRetirementConflict()
        photos.forEach { it.mediaProof() }
        return photos
    }

    /** QA fixture only. Persist permission to attempt unlink *after* verifying
     * the original still exists. A subsequent absent path is recoverable only
     * from that armed state; a legacy or initially missing file is not. */
    internal suspend fun cleanupQaRetiredTrashPhoto(
        prepared: PreparedTrashPhotoRetirement,
    ): TrashPhotoRetirementReceipt {
        val qa = checkNotNull(trashRetirementQa).also { it.checkFixtureDirectory(directory) }
        val room = checkNotNull(transactions as? RoomDocumentTransactions)
        val operation = prepared.operationId.toString()
        val editorPermit = qa.editors.tryTrash() ?: throw TrashPhotoRetirementConflict()
        return editorPermit.use {
            archiveAccess.tryMaintenance {
                val armed = room.writeTrashRetirement(checkNotNull(trashRetirementQa).expectedDatabase(directory)) { (records, cut) ->
                    val receipt = requireQaTrashCleanupReceipt(prepared, records, cut)
                    val proof = receipt.mediaProof()
                    when (receipt.cleanupPhase) {
                        TRASH_MEDIA_PENDING -> {
                            requireExactQaTrashMedia(File(directory, proof.canonicalName), proof)
                            if (records.advanceCleanup(operation, TRASH_MEDIA_PENDING, TRASH_MEDIA_ARMED) != 1) {
                                throw TrashPhotoRetirementConflict()
                            }
                            receipt.copy(cleanupPhase = TRASH_MEDIA_ARMED)
                        }
                        TRASH_MEDIA_ARMED, TRASH_MEDIA_COMPLETE -> receipt
                        else -> throw TrashPhotoRetirementConflict()
                    }
                }
                syncDirectory(directory)
                if (room.readTrashRetirement { receipt(operation) } != armed) throw TrashPhotoRetirementConflict()
                val completed = room.writeTrashRetirement(checkNotNull(trashRetirementQa).expectedDatabase(directory)) { (records, cut) ->
                    val current = requireQaTrashCleanupReceipt(prepared, records, cut)
                    if (current != armed) throw TrashPhotoRetirementConflict()
                    val proof = current.mediaProof()
                    val file = File(directory, proof.canonicalName)
                    if (current.cleanupPhase == TRASH_MEDIA_COMPLETE) {
                        if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS)) throw TrashPhotoRetirementConflict()
                        return@writeTrashRetirement current
                    }
                    if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS)) {
                        requireExactQaTrashMedia(file, proof)
                        // Private fixture, writer + editor + archive locked. Do not
                        // substitute deleteIfExists or follow a replaced path.
                        Files.delete(file.toPath())
                        qa.afterMediaUnlink()
                    }
                    syncDirectory(directory)
                    if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS) ||
                        records.advanceCleanup(operation, TRASH_MEDIA_ARMED, TRASH_MEDIA_COMPLETE) != 1
                    ) throw TrashPhotoRetirementConflict()
                    current.copy(cleanupPhase = TRASH_MEDIA_COMPLETE)
                }
                syncDirectory(directory)
                if (room.readTrashRetirement { receipt(operation) } != completed) throw TrashPhotoRetirementConflict()
                completed
            } ?: throw TrashPhotoRetirementConflict()
        }
    }

    private fun requireExactQaTrashMedia(file: File, proof: PortableBackupRestoreJournal.Media) {
        val verifier = PortableBackupRestoreJournal(directory, syncDirectory)
        if (!verifier.matches(file, proof, requireFileKey = true) || Os.lstat(file.path).st_nlink != 1L) {
            throw TrashPhotoRetirementConflict()
        }
    }

    private suspend fun DocumentDao.requireQaTrashCleanupReceipt(
        prepared: PreparedTrashPhotoRetirement,
        records: TrashPhotoRetirementDao,
        cut: BackupCutDaos,
    ): TrashPhotoRetirementReceipt {
        verifyQaRetirementJournalsAreClear()
        val receipt = records.receipt(prepared.operationId.toString()) ?: throw TrashPhotoRetirementConflict()
        val id = prepared.selected.photoId
        if (receipt.batchOperation != null || records.workspace()?.workspaceId != prepared.workspaceId ||
            receipt.workspaceId != prepared.workspaceId ||
            receipt.scopeSha256 != prepared.scopeSha256 || receipt.requestSha256 != prepared.requestFingerprint() ||
            receipt.documentId != id || head(id) != null || hasRevisions(id) || cut.photos.exists(id) ||
            cut.organization.placement(id) != null || cut.photoTrash.find(id) != null ||
            cut.copies.originExists(id) || cut.copies.refersToSourcePhoto(id)
        ) throw TrashPhotoRetirementConflict()
        val snapshot = readConfirmedCut(allowOrganizationTrash = true, daos = cut)
        if (PortableBackupArchive.verifyManifest(snapshot).any {
                it.mediaId.toString() == receipt.mediaId || it.mediaFileName() == receipt.cleanupName
            } || snapshot.copyOperations.any { operation -> operation.intent.sources.any { it.head.documentId == id } }
        ) throw TrashPhotoRetirementConflict()
        return receipt
    }

    private fun verifyQaRetirementJournalsAreClear() {
        val restore = PortableBackupRestoreJournal(scratchDirectory(), syncDirectory)
        if (restore.read() != null || copyJournal().read() != null) throw TrashPhotoRetirementConflict()
    }

    private suspend fun DocumentDao.currentQaPhotoScope(
        entry: PhotoTrashEntry, cutDaos: BackupCutDaos,
    ): TrashPurgePreview.Scope {
        val selected = TrashPurgeSelection(listOf(entry), emptyList())
        val scope = previewTrashPurge(readConfirmedCut(allowOrganizationTrash = true, daos = cutDaos), selected,
            TrashPurgeProtection(false, false, emptySet(), emptySet(), emptySet()))
        return scope as? TrashPurgePreview.Scope ?: throw TrashPhotoRetirementConflict()
    }

    /** Caller owns this private temporary file and must later copy or discard it.
     * Creating the archive never sends it or replaces a user's existing file. */
    suspend fun exportToPrivateStage(): File = exportToPrivateStage(wide = false)

    internal suspend fun exportZip64CandidateToPrivateStage(includeTrash: Boolean = true): File =
        exportToPrivateStage(wide = true, includeTrash = includeTrash)

    // Menu path used only in the isolated development app.
    internal suspend fun exportOrganizationTrashCandidateToPrivateStage(includeTrash: Boolean = true): File =
        exportToPrivateStage(wide = true, includeTrash = includeTrash, allowOrganizationTrash = true,
            allowDetachedHistory = allowCopyHistoryForFixture)

    internal suspend fun exportImportedHistoryFixture(includeTrash: Boolean = true): File {
        check(allowCopyHistoryForFixture)
        return exportToPrivateStage(wide = true, includeTrash = includeTrash,
            allowOrganizationTrash = true, allowDetachedHistory = true)
    }

    internal suspend fun exportForSettings(
        wide: Boolean, includeTrash: Boolean, organizationTrash: Boolean,
    ): PreparedSettingsBackup = archiveAccess.archive {
        exportToPrivateStageLocked(
            wide, if (wide) includeTrash else true, organizationTrash,
            allowDetachedHistory = organizationTrash && allowCopyHistoryForFixture,
        )
    }

    private suspend fun exportToPrivateStage(
        wide: Boolean, includeTrash: Boolean = true, allowOrganizationTrash: Boolean = false,
        allowDetachedHistory: Boolean = false,
    ): File = archiveAccess.archive {
        exportToPrivateStageLocked(wide, includeTrash, allowOrganizationTrash, allowDetachedHistory).file
    }

    private suspend fun exportToPrivateStageLocked(
        wide: Boolean, includeTrash: Boolean, allowOrganizationTrash: Boolean, allowDetachedHistory: Boolean,
    ): PreparedSettingsBackup {
        val policy = if (wide) PortableBackupArchivePolicy.ZIP64_CANDIDATE else PortableBackupArchivePolicy.CLASSIC
        val backup = capturedBackup(allowOrganizationTrash, includeTrash, allowDetachedHistory, policy)
        val cut = backup.cut
        val context = currentCoroutineContext()
        val stage = Files.createTempFile(scratchDirectory().toPath(), ".craftplan-backup-", ".zip").toFile()
        var completed = false
        try {
            val readMedia: (StoredPhoto) -> ByteArray = { photo ->
                // A legacy confirmed JPG can still be viewable in the editor even
                // though its bytes fail strict admission. Do not promise that a
                // backup can be restored unless export uses the same media gate.
                store(photo).readConfirmed().also { verifyPhoto(photo, it) }
            }
            if (wide) {
                val reserve = 16L * 1024 * 1024
                val before: (Long) -> Unit = { requireBackupSpace(it + reserve) }
                val checkpoint: () -> Unit = { context.ensureActive() }
                if (allowDetachedHistory) PortableBackupArchive.writeImportedHistoryCandidate(
                    stage, backup, before, checkpoint, before, readMedia)
                else if (allowOrganizationTrash) PortableBackupArchive.writeOrganizationTrashCandidateForExport(
                    stage, cut, before, checkpoint, before, readMedia, allowRetiredCopyTargets = canConfirmFixtureTrashPurge)
                else PortableBackupArchive.writeZip64CandidateForExport(stage, cut,
                    beforeWrite = before, checkpoint = checkpoint, beforeMedia = before, media = readMedia)
            } else PortableBackupArchive.writeForExport(stage, cut, beforeWrite = ::requireBackupSpace,
                checkpoint = { context.ensureActive() }, media = readMedia)
            context.ensureActive()
            completed = true
            return PreparedSettingsBackup(stage, cut.documents.size, cut.includesTrash)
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

    internal suspend fun restoreZip64CandidateFromDocument(
        control: PortableBackupRestoreControl? = null, openSource: () -> InputStream,
    ): BackupCut =
        restoreClean(PortableBackupArchivePolicy.ZIP64_CANDIDATE, control) { receive ->
            openSource().use(receive)
        }

    /** Candidate preflight only. No target transaction or mutable UI action
     * is exposed until an occupied-workspace publisher can recover after a crash.
     * When dispatching, take ownership inside the IO block and close on
     * cancellation before delivery; a discarded coroutine result is not closed automatically. */
    internal suspend fun prepareZip64CopyCandidate(
        control: PortableBackupRestoreControl? = null,
        openSource: () -> InputStream,
    ): PortableBackupPreparedCopy {
        val context = currentCoroutineContext()
        val scratch = scratchDirectory()
        return PortableBackupPreparedCopy.prepare(scratch,
            availableBytes = { availableBytes?.invoke() ?: StatFs(scratch.absolutePath).availableBytes },
            verifyPhoto = verifyPhoto,
            control = control,
            checkpoint = { context.ensureActive() },
            owner = copyPreparationOwner,
            allowOrganizationTrash = allowOrganizationTrashCopy,
            allowHistoryForFixture = allowCopyHistoryForFixture,
            openSource = openSource)
    }

    /** Check after startup recovery; a receipt remembers the original successful
     * import even if the user later edits or removes its records. */
    internal suspend fun findZip64CopyReceipt(operationId: UUID): BackupCopyReceipt? {
        reconcileZip64CandidatePublication()
        return transactions.read { copyReceiptDao.find(operationId.toString()) }
    }

    internal suspend fun findImportedCopyHistoryForFixture(operation: UUID): ImportedCopyHistoryEvidence? {
        check(allowCopyHistoryForFixture)
        reconcileZip64CandidatePublication()
        return transactions.read {
            val receipt = copyReceiptDao.find(operation.toString()) ?: return@read null
            checkNotNull(importedHistory).evidence(receipt.operationId)?.let {
                ImportedCopyHistoryCodec.decode(it, operation, receipt.archiveSha256)
            }
        }
    }

    /** Isolated backend only. The caller must persist the same operationId before
     * publication and use it when recovering a lost acknowledgement. A future UI must use the process startup gate
     * for the full confirmation/publication lifecycle, including error recovery. */
    internal suspend fun publishZip64CopyCandidate(
        operationId: UUID,
        prepared: PortableBackupPreparedCopy,
    ): BackupCopyReceipt = archiveAccess.archive { publishZip64CopyCandidateLocked(operationId, prepared) }

    private suspend fun publishZip64CopyCandidateLocked(
        operationId: UUID,
        prepared: PortableBackupPreparedCopy,
    ): BackupCopyReceipt {
        prepared.requireOwner(copyPreparationOwner)
        return prepared.consume { cut, files ->
            reconcileZip64CandidatePublicationLocked()
            val context = currentCoroutineContext()
            val journal = copyJournal()
            var pending: PortableBackupRestoreJournal.Attempt? = null
            var bodyReachedCommit = false
            try {
                val (receipt, inserted) = transactions.write {
                    context.ensureActive()
                    val operation = operationId.toString()
                    copyReceiptDao.find(operation)?.let { existing ->
                        if (existing.archiveSha256 != prepared.archiveSha256) throw BackupCopyOperationConflict()
                        val history = importedHistory?.evidence(operation)
                        if ((history != null) != prepared.hasHistory) throw BackupCopyOperationConflict()
                        if (history != null) ImportedCopyHistoryCodec.decode(history, operationId, prepared.archiveSha256)
                        if (prepared.hasCarriedHistory) prepared.verifyCarriedHistory(operationId, checkNotNull(importedHistory))
                        return@write existing to false
                    }
                    val history = if (prepared.hasHistory) {
                        check(allowCopyHistoryForFixture && importedHistory != null)
                        checkNotNull(prepared.encodeHistory(operationId))
                    } else null
                    val carried = if (prepared.hasCarriedHistory) {
                        check(allowCopyHistoryForFixture && importedHistory != null)
                        prepared.boundCarriedHistory(operationId)
                    } else emptyList()
                    val newHistoryBytes = (history?.size?.toLong() ?: 0L) + carried.sumOf { it.evidence.size.toLong() }
                    if (newHistoryBytes > 0) {
                        val dao = checkNotNull(importedHistory)
                        val count = dao.importedCount() + dao.archivedCount() + carried.size + (if (history == null) 0 else 1)
                        if (count > PortableBackupArchive.MAX_HISTORY_BUNDLES ||
                            dao.importedBytes() + dao.archivedBytes() + newHistoryBytes > PortableBackupArchive.MAX_HISTORY_BYTES) {
                            throw InvalidPortableBackup("Import would exceed detached history budget")
                        }
                    }
                    if (allowOrganizationTrashCopy) {
                        val room = checkNotNull(transactions as? RoomDocumentTransactions)
                        if (room.hasPendingTrashMediaCleanup()) throw BackupCopyTrashCleanupPending()
                    }
                    if (!allowOrganizationTrashCopy && backupDao.hasOrganizationTrash()) {
                        throw BackupOrganizationTrashNeedsSupport()
                    }
                    if (!noRecoverableDrafts() || copyDao.hasPending()) throw BackupSourceNeedsReview()
                    if (journal.read() != null) throw IOException("Previous copy needs review")
                    val newNodes = cut.nodes.mapTo(hashSetOf()) { it.id }
                    val trash = trashDao.all()
                    val newTrashNodes = cut.trashEntries.mapNotNullTo(hashSetOf()) { it.originalNodeId }
                    val newTrashTokens = cut.trashEntries.mapTo(hashSetOf()) { it.token }
                    cut.organizationTrash.mapTo(newTrashTokens) { it.token }
                    val currentNodes = organizationDao.nodes()
                    if (currentNodes.any { it.id in newNodes || it.id in newTrashNodes } ||
                        trash.any { it.originalNodeId in newNodes || it.originalNodeId in newTrashNodes ||
                            it.token in newTrashTokens }) throw BackupCopyTargetChanged()
                    for (token in newTrashTokens) {
                        context.ensureActive()
                        if (organizationTrashDao.hasToken(token)) throw BackupCopyTargetChanged()
                    }
                    if (allowOrganizationTrashCopy) {
                        OrganizationTrashTree.build(currentNodes + cut.nodes,
                            organizationTrashDao.all() + cut.organizationTrash)
                    }
                    for (doc in cut.documents) {
                        context.ensureActive()
                        if (isCopyDocumentClaimed(doc.head.documentId)) throw BackupCopyTargetChanged()
                        if (doc.revisions.any {
                                revision(it.revisionId) != null || operation(it.saveOperationId) != null ||
                                    copyDao.refersToSourceRevision(it.revisionId)
                            }) {
                            throw BackupCopyTargetChanged()
                        }
                    }
                    val records = files.map { (photo, file) ->
                        context.ensureActive()
                        if (transactions.isRetiredPhotoIdentity(photo.id.documentId, photo.mediaId)) {
                            throw BackupCopyTargetChanged()
                        }
                        val name = photo.mediaFileName()
                        if (!Files.notExists(File(directory, name).toPath(), NOFOLLOW_LINKS)) throw BackupCopyTargetChanged()
                        PortableBackupRestoreJournal.mediaForStage(name, photo.size, file)
                    }
                    val required = cut.documents.sumOf { it.revisions.sumOf { row -> row.snapshot.size.toLong() } } +
                        newHistoryBytes + 16L * 1024 * 1024
                    requireBackupSpace(required)
                    if (records.isNotEmpty()) {
                        val attempt = PortableBackupRestoreJournal.Attempt(UUID.randomUUID(), records)
                        pending = attempt
                        journal.reserve(attempt)
                    }
                    val photosById = files.keys.associateBy { it.id.name }
                    val recordsByDocument = records.associateBy { it.documentId }
                    val children = cut.nodes.groupBy(OrganizationNode::parentId)
                    val queue = ArrayDeque(children[null].orEmpty())
                    while (queue.isNotEmpty()) {
                        context.ensureActive()
                        val node = queue.removeFirst()
                        if (organizationDao.isRetiredNode(node.id)) throw BackupCopyTargetChanged()
                        organizationDao.insertNode(node)
                        queue.addAll(children[node.id].orEmpty())
                    }
                    for (doc in cut.documents) {
                        context.ensureActive()
                        val photo = photosById.getValue(doc.head.documentId)
                        val destination = File(directory, photo.mediaFileName())
                        val stage = files.getValue(photo)
                        if (!Files.notExists(destination.toPath(), NOFOLLOW_LINKS)) throw BackupCopyTargetChanged()
                        rename(stage, destination)
                        candidateCheckpoint(CandidatePublicationPoint.AFTER_MEDIA_RENAME)
                        if (!journal.matches(destination, recordsByDocument.getValue(doc.head.documentId),
                                requireFileKey = true)) throw IOException("Moved copy media cannot be verified")
                        val catalog = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, photo))
                        require(catalog.size <= MAX_IMPORT_CATALOG_BYTES)
                        photoDao.insert(PhotoImportRow(doc.head.documentId, catalog))
                        doc.revisions.asReversed().forEach { insertRevision(it) }
                        insertHead(doc.head)
                        doc.nodeId?.let { organizationDao.insertPlacement(PhotoPlacement(doc.head.documentId, it)) }
                    }
                    for (entry in cut.trashEntries) trashDao.save(entry)
                    for (marker in cut.organizationTrash) {
                        context.ensureActive()
                        organizationTrashDao.insert(marker)
                    }
                    if (records.isNotEmpty()) {
                        syncDirectory(directory)
                        syncDirectory(files.values.first().parentFile!!)
                    }
                    val confirmed = BackupCopyReceipt(operation, prepared.archiveSha256,
                        cut.documents.size, cut.nodes.size)
                    copyReceiptDao.insert(confirmed)
                    if (history != null) checkNotNull(importedHistory).insert(BackupImportHistoryRow(operation, history))
                    for (bundle in carried) {
                        context.ensureActive()
                        checkNotNull(importedHistory).insertArchived(bundle)
                    }
                    context.ensureActive()
                    bodyReachedCommit = true
                    confirmed to true
                }
                if (!inserted) return@consume receipt
                candidateCheckpoint(CandidatePublicationPoint.AFTER_DATABASE_COMMIT)
                pending?.let { attempt ->
                    transactions.write {
                        if (journal.read() != null) journal.finish(attempt)
                        else for (record in attempt.media) verifyPublishedMedia(journal, record)
                    }
                }
                receipt
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException || (pending == null && !bodyReachedCommit)) throw error
                throw BackupPublicationUncertain(error)
            }
        }

    }

    /** Clean candidate only. Do not feed this into a publisher without a
     * Room destination able to represent both graphs in a single transaction. */
    internal suspend fun restoreOrganizationTrashCleanCandidate(source: InputStream): BackupCut =
        restoreClean(PortableBackupArchivePolicy.ZIP64_CANDIDATE, control = null, allowOrganizationTrash = true) {
            receive -> receive(source)
        }

    internal suspend fun restoreOrganizationTrashCandidateFromDocument(
        control: PortableBackupRestoreControl? = null,
        recordOutcome: Boolean = false,
        openSource: () -> InputStream,
    ): BackupCut = restoreClean(PortableBackupArchivePolicy.ZIP64_CANDIDATE, control, allowOrganizationTrash = true,
        allowDetachedHistory = allowCopyHistoryForFixture, recordOutcome = recordOutcome) { receive ->
        openSource().use(receive)
    }

    internal suspend fun restoreImportedHistoryFixture(source: InputStream): BackupCut {
        check(allowCopyHistoryForFixture)
        return restoreClean(PortableBackupArchivePolicy.ZIP64_CANDIDATE, control = null,
            allowOrganizationTrash = true, allowDetachedHistory = true) { receive -> receive(source) }
    }

    private suspend fun restoreClean(
        policy: PortableBackupArchivePolicy,
        control: PortableBackupRestoreControl?,
        allowOrganizationTrash: Boolean = false,
        allowDetachedHistory: Boolean = false,
        recordOutcome: Boolean = false,
        withSource: ((InputStream) -> Unit) -> Unit,
    ): BackupCut = archiveAccess.archive {
        restoreCleanLocked(policy, control, allowOrganizationTrash, allowDetachedHistory, recordOutcome, withSource)
    }

    private suspend fun restoreCleanLocked(
        policy: PortableBackupArchivePolicy,
        control: PortableBackupRestoreControl?,
        allowOrganizationTrash: Boolean,
        allowDetachedHistory: Boolean,
        recordOutcome: Boolean,
        withSource: ((InputStream) -> Unit) -> Unit,
    ): BackupCut {
        check(!recordOutcome || (policy == PortableBackupArchivePolicy.ZIP64_CANDIDATE && control != null))
        control?.checkpoint()
        if (policy == PortableBackupArchivePolicy.ZIP64_CANDIDATE) reconcileZip64CandidatePublicationLocked()
        val receipts = if (recordOutcome) directRestoreReceipts() else null
        if (receipts != null && transactions.read { receipts.validatedSlot() } != null) {
            throw BackupDirectRestoreNeedsReview()
        }
        if (transactions.read { backupDao.hasNonSyntheticWork() || hasDetachedHistory() } || !noRecoverableDrafts()) {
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
            val detached = if (allowDetachedHistory) {
                PortableBackupArchive.readImportedHistoryCandidate(file, beforeStagingMedia, stageMedia)
            } else null
            val historyRows = detached?.history.orEmpty().map {
                context.ensureActive()
                BackupArchivedHistoryRow(it.importOperation.toString(), it.archiveSha256, ImportedCopyHistoryCodec.encode(it))
            }
            val cut = detached?.cut ?: when (policy) {
                PortableBackupArchivePolicy.ZIP64_COPY -> error("Use copy preparation for occupied targets")
                PortableBackupArchivePolicy.CLASSIC ->
                    PortableBackupArchive.readForRestore(file, beforeStagingMedia, stageMedia)
                PortableBackupArchivePolicy.ZIP64_CANDIDATE -> if (allowOrganizationTrash)
                    PortableBackupArchive.readOrganizationTrashCandidateForRestore(file, beforeStagingMedia, stageMedia,
                        allowRetiredCopyTargets = canConfirmFixtureTrashPurge)
                else PortableBackupArchive.readZip64CandidateForRestore(file, beforeStagingMedia, stageMedia)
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
                cut.copyOperations.sumOf { OrganizationPhotoCopyIntentCodec.encode(it.intent).size.toLong() } +
                historyRows.sumOf { it.evidence.size.toLong() }
            requireBackupSpace(remaining)
            context.ensureActive()
            control?.beginPublication()
            val receipt = receipts?.let { dao ->
                val reserved = BackupDirectRestoreReceipt.pending(cut)
                // Reserve durably before the publication transaction.
                transactions.write {
                    if (dao.validatedSlot() != null) throw BackupDirectRestoreNeedsReview()
                    if (backupDao.hasNonSyntheticWork() || hasDetachedHistory() ||
                        !noRecoverableDrafts()) throw BackupTargetNotEmpty()
                    dao.reserve(reserved)
                    dao.insertEvidence(BackupDirectRestoreEvidence.from(reserved))
                }
                reserved
            }

            try {
                transactions.write {
                    if (receipt != null && checkNotNull(receipts).validatedSlot() != receipt) {
                        throw BackupDirectRestoreNeedsReview()
                    }
                    if (backupDao.hasNonSyntheticWork() || hasDetachedHistory() ||
                        !noRecoverableDrafts()) throw BackupTargetNotEmpty()
                    if (journal != null) {
                        val reserved = media.keys.mapNotNull { photo ->
                            val name = photo.mediaFileName()
                            if (Files.notExists(File(directory, name).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                                PortableBackupRestoreJournal.mediaForStage(name, photo.size, media.getValue(photo))
                            else null
                        }
                        if (reserved.isNotEmpty()) {
                            val attempt = PortableBackupRestoreJournal.Attempt(UUID.randomUUID(), reserved)
                            journal.reserve(attempt)
                            journaled = attempt
                        }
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
                    val reservedNames = journaled?.media?.associateBy { it.canonicalName }.orEmpty()
                    val photosById = media.keys.associateBy { it.id.name }
                    for (doc in cut.documents) {
                        context.ensureActive()
                        val photo = photosById.getValue(doc.head.documentId)
                        val destination = File(directory, photo.mediaFileName())
                        val didNotExist = Files.notExists(destination.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        // No overwriting an existing file: an unusable matching path safely blocks.
                        if (journal == null) {
                            if (didNotExist) prepared += destination
                            store(photo) { media.getValue(photo).inputStream().use { it.readNBytes(photo.size + 1) } }
                                .prepareForNewRevision()
                        } else {
                            val record = reservedNames[destination.name]
                            if ((record != null) != didNotExist) throw IOException("Restore target changed")
                            if (record != null) {
                                // Already validated/synced on the same filesystem. Move
                                // that exact file, not a second untracked working copy.
                                rename(media.getValue(photo), destination)
                                candidateCheckpoint(CandidatePublicationPoint.AFTER_MEDIA_RENAME)
                            }
                            if (!Files.isRegularFile(destination.toPath(), NOFOLLOW_LINKS)) {
                                throw IOException("Restore media destination is not a regular file")
                            }
                            store(photo).readAndSync()
                        }
                        val catalog = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, photo))
                        require(catalog.size <= MAX_IMPORT_CATALOG_BYTES)
                        photoDao.insert(PhotoImportRow(doc.head.documentId, catalog))
                        doc.revisions.asReversed().forEach { insertRevision(it) }
                        insertHead(doc.head)
                        doc.nodeId?.let { organizationDao.insertPlacement(PhotoPlacement(doc.head.documentId, it)) }
                    }
                    for ((intent, receipt, retired) in cut.copyOperations) {
                        context.ensureActive()
                        val op = intent.operationId.toString()
                        copyDao.reserve(PhotoCopyOperationRow(op, OrganizationPhotoCopyIntentCodec.encode(intent), null))
                        for (origin in receipt.origins) {
                            copyDao.insertOrigin(PhotoCopyOriginRow(origin.targetId, op, origin.sourceId, origin.sourceRevision))
                        }
                        check(copyDao.complete(op, receipt.fingerprint) == 1)
                        for (id in retired) {
                            context.ensureActive()
                            // Historical target identity only. No local Trash group,
                            // filesystem identity or removal authority comes from ZIP.
                            copyDao.insertRetiredTarget(PhotoCopyRetiredTarget(id))
                        }
                    }
                    for (entry in cut.trashEntries) {
                        context.ensureActive()
                        trashDao.save(entry)
                    }
                    for (marker in cut.organizationTrash) {
                        context.ensureActive()
                        organizationTrashDao.insert(marker)
                    }
                    for (history in historyRows) {
                        context.ensureActive()
                        checkNotNull(importedHistory).insertArchived(history)
                    }
                    if (journal != null) syncDirectory(stage)
                    context.ensureActive()
                    if (receipt != null) {
                        val dao = checkNotNull(receipts)
                        val pending = BackupDirectRestoreEvidence.from(receipt)
                        val published = BackupDirectRestoreEvidence.from(receipt.copy(committed = 1))
                        if (dao.complete(receipt.operationId, receipt.backupId, receipt.snapshotCutId) != 1 ||
                            dao.replaceEvidence(pending.fingerprint, published.fingerprint) != 1) {
                            throw BackupDirectRestoreNeedsReview()
                        }
                        candidateCheckpoint(CandidatePublicationPoint.BEFORE_DIRECT_RESTORE_COMMIT)
                    }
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
                if (journal != null) {
                    candidateCheckpoint(CandidatePublicationPoint.AFTER_DATABASE_COMMIT)
                    journaled?.let { attempt ->
                        // Another recovery may have already verified this committed
                        // attempt. It holds the same writer lock, as does this check.
                        transactions.write {
                            if (journal.read() != null) journal.finish(attempt)
                        }
                    }
                }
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
