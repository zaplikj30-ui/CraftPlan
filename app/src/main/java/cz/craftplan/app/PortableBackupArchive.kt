package cz.craftplan.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Candidate format limits, independent of Room's schema. V1 accepts only archives
 * this writer produces: ordinary single-volume ZIP, stored entries, no comments. */
internal const val MAX_BACKUP_FILE_BYTES = 2L * 1024 * 1024 * 1024
internal const val MAX_BACKUP_DOCUMENTS = 2_000 // Classic ZIP and copy/Trash operation scope.
internal const val MAX_ZIP64_DOCUMENTS = 24_000
private const val MAX_ZIP64_REVISIONS = 48_000
internal const val MAX_BACKUP_RETIRED_COPY_TARGETS = MAX_BACKUP_DOCUMENTS
internal const val MAX_BACKUP_NODES = 10_000
internal const val MAX_BACKUP_SNAPSHOT_BYTES = 32 * 1024 * 1024
internal const val MAX_BACKUP_REVISIONS = 20_000
private const val MAX_MANIFEST_BYTES = MAX_BACKUP_SNAPSHOT_BYTES + 16 * 1024 * 1024
private const val ZIP_ENTRY_OVERHEAD_BUDGET = 1024L
// Bound impossible input before spooling it, without a separate QA byte allotment.
// This follows the maximum size/count of the current photo-only manifest.
private fun zip64FormatBytes(documents: Int): Long =
    documents.toLong() * MAX_PHOTO_BYTES + MAX_MANIFEST_BYTES +
        ZIP_ENTRY_OVERHEAD_BUDGET * (documents + 2)
private const val HEADER = "craftplan-backup.bin"
private const val MANIFEST_DIGEST = "craftplan-backup.sha256"

internal class InvalidPortableBackup(message: String, cause: Exception? = null) : IOException(message, cause)

/** Transport bounds only. Actual capacity is checked by export/restore, while the
 * ZIP64 bound follows the payload the current format can represent. */
internal enum class PortableBackupArchivePolicy(
    val maxBytes: Long, val allowsZip64: Boolean, val maxDocuments: Int,
    val maxRevisions: Int, val maxCentralDirectoryBytes: Long,
) {
    CLASSIC(MAX_BACKUP_FILE_BYTES, false, MAX_BACKUP_DOCUMENTS, MAX_BACKUP_REVISIONS, 1024L * 1024),
    ZIP64_CANDIDATE(zip64FormatBytes(MAX_ZIP64_DOCUMENTS), true, MAX_ZIP64_DOCUMENTS,
        MAX_ZIP64_REVISIONS, 6L * 1024 * 1024),
    ZIP64_COPY(zip64FormatBytes(MAX_BACKUP_DOCUMENTS), true, MAX_BACKUP_DOCUMENTS,
        MAX_BACKUP_REVISIONS, 1024L * 1024);

    /** Conservative upper bound for the fixed, STORED entry layout. */
    fun checkedWriteUpperBound(mediaBytes: Long, manifestBytes: Int, mediaEntries: Int): Long {
        if (mediaBytes < 0 || manifestBytes !in 1..MAX_MANIFEST_BYTES ||
            mediaEntries !in 0..maxDocuments) throw InvalidPortableBackup("Archive size limit")
        val overhead = manifestBytes.toLong() + ZIP_ENTRY_OVERHEAD_BUDGET * (mediaEntries + 2)
        // Subtract before adding; even out-of-range callers cannot wrap the total.
        if (overhead > maxBytes || mediaBytes > maxBytes - overhead)
            throw InvalidPortableBackup("Archive size limit")
        return mediaBytes + overhead
    }
}

internal data class BackupDocument(
    val head: DocumentHead,
    val nodeId: String?,
    // Newest first; first and previous remain accessible through the original IDs.
    val revisions: List<DocumentRevision>,
)

internal data class BackupCut(
    val backupId: String,
    val snapshotCutId: String,
    val nodes: List<OrganizationNode>,
    val documents: List<BackupDocument>,
    val copyOperations: List<BackupCopyOperation> = emptyList(),
    val trashEntries: List<PhotoTrashEntry> = emptyList(),
    val includesTrash: Boolean = true,
    val organizationTrash: List<OrganizationTrashMarker> = emptyList(),
)

/** Only completed operations travel with a whole-workspace backup. */
internal data class BackupCopyOperation(
    val intent: OrganizationPhotoCopyIntent,
    val receipt: PhotoCopyReceipt,
    // These are historical identities, never local file-removal authorizations.
    val retiredTargetIds: Set<String> = emptySet(),
)

/** Detached evidence is not part of a BackupCut that a workspace writer can replay. */
internal data class BackupWithImportedHistory(
    val cut: BackupCut,
    val history: List<ImportedCopyHistoryEvidence>,
)

internal object PortableBackupArchive {
    private const val MAGIC = 0x4350424B // CPBK
    private const val LEGACY_FORMAT = 1
    private const val COPY_PROVENANCE_FORMAT = 2
    private const val PHOTO_TRASH_FORMAT = 3
    private const val ORGANIZATION_TRASH_FORMAT = 4
    private const val RETIRED_COPY_TARGET_FORMAT = 5
    private const val IMPORTED_HISTORY_FORMAT = 6
    internal const val MAX_HISTORY_BUNDLES = 256
    internal const val MAX_HISTORY_BYTES = 4 * 1024 * 1024
    private const val SCOPE_FULL = 0
    private const val SCOPE_WITHOUT_TRASH = 1
    private const val MAX_COPY_INTENT_BYTES = 512 * 1024
    private const val MEASUREMENT_ENCODING = 1

    /** [output] must be a new app-private stage, never an existing user's ZIP. */
    fun write(output: File, cut: BackupCut, media: (StoredPhoto) -> ByteArray) =
        writeWithPolicy(output, cut, PortableBackupArchivePolicy.CLASSIC, media = media)

    /** Isolated future large-archive QA; never called by the regular backup flow.
     * The platform writer adds the ZIP64 records only when required. */
    internal fun writeZip64Candidate(output: File, cut: BackupCut, media: (StoredPhoto) -> ByteArray) =
        writeWithPolicy(output, cut, PortableBackupArchivePolicy.ZIP64_CANDIDATE, media = media)

    /** Codec-only: no workspace publisher can use this format until it can
     * preserve all organization Trash markers atomically. */
    internal fun writeOrganizationTrashCandidate(output: File, cut: BackupCut, media: (StoredPhoto) -> ByteArray) =
        writeWithPolicy(output, cut, PortableBackupArchivePolicy.ZIP64_CANDIDATE,
            media = media, allowOrganizationTrash = true)

    internal fun readOrganizationTrashCandidate(
        file: File, stageMedia: (StoredPhoto, ByteArray) -> Unit = { _, _ -> },
    ): BackupCut = readWithDirectoryPolicy(file, PortableBackupArchivePolicy.ZIP64_CANDIDATE,
        stageMedia, allowOrganizationTrash = true)

    /** Codec-only retirement records. Deliberately not reachable from a
     * Room restore/export until that writer can preserve their meaning. */
    internal fun writeRetiredCopyTargetCandidate(output: File, cut: BackupCut, media: (StoredPhoto) -> ByteArray) =
        writeWithPolicy(output, cut, PortableBackupArchivePolicy.ZIP64_CANDIDATE,
            media = media, allowOrganizationTrash = true, allowRetiredCopyTargets = true)

    internal fun readRetiredCopyTargetCandidate(
        file: File, stageMedia: (StoredPhoto, ByteArray) -> Unit = { _, _ -> },
    ): BackupCut = readWithDirectoryPolicy(file, PortableBackupArchivePolicy.ZIP64_CANDIDATE,
        stageMedia, allowOrganizationTrash = true, allowRetiredCopyTargets = true)

    /** Codec-only full backup. Existing workspace publishers are not enabled for V6. */
    internal fun writeImportedHistoryCandidate(
        output: File, backup: BackupWithImportedHistory,
        beforeWrite: (Long) -> Unit = {}, checkpoint: () -> Unit = {}, beforeMedia: (Long) -> Unit = {},
        media: (StoredPhoto) -> ByteArray,
    ) = writeWithPolicy(output, backup.cut, PortableBackupArchivePolicy.ZIP64_CANDIDATE,
        media = media, allowOrganizationTrash = true, allowRetiredCopyTargets = true,
        importedHistory = backup.history, beforeWrite = beforeWrite, checkpoint = checkpoint, beforeMedia = beforeMedia)

    internal fun readImportedHistoryCandidate(
        file: File,
        beforeStagingMedia: (Long) -> Unit = {},
        stageMedia: (StoredPhoto, ByteArray) -> Unit = { _, _ -> },
    ): BackupWithImportedHistory {
        var history = emptyList<ImportedCopyHistoryEvidence>()
        val cut = readWithDirectoryPolicy(file, PortableBackupArchivePolicy.ZIP64_CANDIDATE,
            stageMedia, beforeStagingMedia, allowOrganizationTrash = true, allowRetiredCopyTargets = true,
            onImportedHistory = { history = it })
        return BackupWithImportedHistory(cut, history)
    }

    internal fun writeOrganizationTrashCandidateForExport(
        output: File, cut: BackupCut, beforeWrite: (Long) -> Unit, checkpoint: () -> Unit,
        beforeMedia: (Long) -> Unit, media: (StoredPhoto) -> ByteArray,
        allowRetiredCopyTargets: Boolean = false,
    ) = writeWithPolicy(output, cut, PortableBackupArchivePolicy.ZIP64_CANDIDATE,
        media = media, beforeWrite = beforeWrite, checkpoint = checkpoint, beforeMedia = beforeMedia,
        allowOrganizationTrash = true, allowRetiredCopyTargets = allowRetiredCopyTargets)

    internal fun readOrganizationTrashCandidateForRestore(
        file: File,
        beforeStagingMedia: (Long) -> Unit,
        stageMedia: (StoredPhoto, ByteArray) -> Unit,
        allowRetiredCopyTargets: Boolean = false,
    ): BackupCut = readWithDirectoryPolicy(file, PortableBackupArchivePolicy.ZIP64_CANDIDATE, stageMedia,
        beforeStagingMedia, allowOrganizationTrash = true, allowRetiredCopyTargets = allowRetiredCopyTargets)

    /** Check the conservative write budget before writing even the header. */
    internal fun writeForExport(
        output: File, cut: BackupCut, beforeWrite: (Long) -> Unit, checkpoint: () -> Unit,
        media: (StoredPhoto) -> ByteArray,
    ) = writeWithPolicy(output, cut, PortableBackupArchivePolicy.CLASSIC, media = media, beforeWrite = beforeWrite, checkpoint = checkpoint)

    /** Same checked writer for the isolated large export from a real Room cut. */
    internal fun writeZip64CandidateForExport(
        output: File, cut: BackupCut, beforeWrite: (Long) -> Unit, checkpoint: () -> Unit,
        beforeMedia: (Long) -> Unit, media: (StoredPhoto) -> ByteArray,
    ) = writeWithPolicy(output, cut, PortableBackupArchivePolicy.ZIP64_CANDIDATE,
        media = media, beforeWrite = beforeWrite, checkpoint = checkpoint, beforeMedia = beforeMedia)

    private fun writeWithPolicy(
        output: File, cut: BackupCut, policy: PortableBackupArchivePolicy, media: (StoredPhoto) -> ByteArray,
        beforeWrite: (Long) -> Unit = {}, checkpoint: () -> Unit = {},
        beforeMedia: (Long) -> Unit = {},
        allowOrganizationTrash: Boolean = false,
        allowRetiredCopyTargets: Boolean = false,
        importedHistory: List<ImportedCopyHistoryEvidence> = emptyList(),
    ) {
        checkpoint()
        rejectUnless(allowRetiredCopyTargets || cut.copyOperations.none { it.retiredTargetIds.isNotEmpty() },
            "Copy retirement metadata requires candidate support")
        rejectUnless(allowOrganizationTrash || cut.organizationTrash.isEmpty(), "Unsupported organization Trash")
        val photos = verifyManifest(cut, policy)
        verifyImportedHistory(cut, importedHistory)
        val manifest = encode(cut, importedHistory)
        rejectUnless(output.isFile && output.length() == 0L, "Expected empty private stage")
        beforeWrite(policy.checkedWriteUpperBound(photos.sumOf { it.size.toLong() }, manifest.size, photos.size))
        checkpoint()
        FileOutputStream(output).use { file ->
            ZipOutputStream(file.buffered()).use { zip ->
                zip.entry(HEADER, manifest)
                zip.entry(MANIFEST_DIGEST, sha256(manifest).toByteArray(Charsets.US_ASCII))
                for (photo in photos) {
                    checkpoint()
                    beforeMedia(photo.size.toLong())
                    val bytes = media(photo)
                    checkMedia(photo, bytes)
                    zip.entry(path(photo), bytes)
                }
                checkpoint()
                zip.finish()
                zip.flush()
                file.fd.sync()
            }
        }
        // Verify the exact finalized file, not just the input records.
        readWithDirectoryPolicy(output, policy, { _, _ -> }, checkpoint = checkpoint,
            allowOrganizationTrash = allowOrganizationTrash, allowRetiredCopyTargets = allowRetiredCopyTargets,
            onImportedHistory = if (importedHistory.isEmpty()) null else { _ -> })
    }

    /** Reads and verifies the entire archive. The callback may only stage into a
     * disposable private area; it must not modify authoritative data. */
    fun read(file: File, stageMedia: (StoredPhoto, ByteArray) -> Unit = { _, _ -> }): BackupCut =
        readWithDirectoryPolicy(file, PortableBackupArchivePolicy.CLASSIC, stageMedia)

    /** Candidate path for isolated compatibility QA. Not called by backup/restore UI. */
    internal fun readZip64Candidate(file: File, stageMedia: (StoredPhoto, ByteArray) -> Unit = { _, _ -> }): BackupCut =
        readWithDirectoryPolicy(file, PortableBackupArchivePolicy.ZIP64_CANDIDATE, stageMedia)

    /** Bound workspace admission before loading the first photo. This lower
     * bound comes from the checked catalog and matching ZIP entry sizes, not a
     * provider's reported file length. Media still need full validation. */
    internal fun readForRestore(
        file: File,
        beforeStagingMedia: (Long) -> Unit,
        stageMedia: (StoredPhoto, ByteArray) -> Unit,
    ): BackupCut = readWithDirectoryPolicy(file, PortableBackupArchivePolicy.CLASSIC, stageMedia, beforeStagingMedia)

    internal fun readZip64CandidateForRestore(
        file: File,
        beforeStagingMedia: (Long) -> Unit,
        stageMedia: (StoredPhoto, ByteArray) -> Unit,
    ): BackupCut = readWithDirectoryPolicy(file, PortableBackupArchivePolicy.ZIP64_CANDIDATE, stageMedia, beforeStagingMedia)

    /** Copy preflight recognizes known history formats only to reject their
     * unsupported semantics before allocating or decoding photo media. */
    internal fun readZip64ForCopyPreparation(
        file: File,
        beforeStagingMedia: (Long) -> Unit,
        stageMedia: (StoredPhoto, ByteArray) -> Unit,
        checkpoint: () -> Unit,
        allowOrganizationTrash: Boolean = false,
        allowHistoryForFixture: Boolean = false,
        onImportedHistory: ((List<ImportedCopyHistoryEvidence>) -> Unit)? = null,
    ): BackupCut = readWithDirectoryPolicy(file, PortableBackupArchivePolicy.ZIP64_COPY,
        stageMedia, beforeStagingMedia, checkpoint, allowOrganizationTrash = true,
        allowRetiredCopyTargets = true, onImportedHistory = onImportedHistory.takeIf { allowHistoryForFixture },
        beforeMedia = {
            if (!allowHistoryForFixture || it.copyOperations.isEmpty()) requireSupportedBackupCopyHistory(it, allowOrganizationTrash)
            else if (!allowOrganizationTrash && it.organizationTrash.isNotEmpty())
                throw UnsupportedBackupCopy(UnsupportedBackupCopyReason.ORGANIZATION_TRASH)
        })

    private fun readWithDirectoryPolicy(
        file: File, policy: PortableBackupArchivePolicy, stageMedia: (StoredPhoto, ByteArray) -> Unit,
        beforeStagingMedia: (Long) -> Unit = {},
        checkpoint: () -> Unit = {},
        allowOrganizationTrash: Boolean = false,
        allowRetiredCopyTargets: Boolean = false,
        beforeMedia: (BackupCut) -> Unit = {},
        onImportedHistory: ((List<ImportedCopyHistoryEvidence>) -> Unit)? = null,
    ): BackupCut {
        try {
            checkpoint()
            val entryCount = checkZipDirectoryBounds(file, policy)
            ZipFile(file).use { zip ->
                rejectUnless(zip.size() == entryCount, "ZIP directory count differs")
                val entries = zip.entries().asSequence().toList()
                val byName = entries.associateBy { it.name }
                rejectUnless(byName.size == entryCount, "Repeated ZIP name")
                rejectUnless(entries.all {
                    !it.isDirectory && it.method == ZipEntry.STORED && it.size >= 0 &&
                        it.size == it.compressedSize && it.crc >= 0 && it.comment == null
                }, "Unsupported ZIP entries")
                val manifest = byName[HEADER] ?: throw InvalidPortableBackup("Missing manifest")
                val digest = byName[MANIFEST_DIGEST] ?: throw InvalidPortableBackup("Missing manifest digest")
                val manifestBytes = zip.readExact(manifest, MAX_MANIFEST_BYTES)
                val claimedDigest = zip.readExact(digest, 64).toString(Charsets.US_ASCII)
                rejectUnless(sha256(manifestBytes) == claimedDigest, "Manifest digest differs")
                val (cut, history) = decode(manifestBytes, policy, allowOrganizationTrash, allowRetiredCopyTargets,
                    allowImportedHistory = onImportedHistory != null)
                val photos = verifyManifest(cut, policy)
                verifyImportedHistory(cut, history)
                rejectUnless(byName.keys == (photos.map(::path) + HEADER + MANIFEST_DIGEST).toSet(), "ZIP entries do not match manifest")
                val mediaBytes = photos.sumOf { it.size.toLong() }
                rejectUnless(mediaBytes <= policy.maxBytes, "Archive size limit")
                rejectUnless(photos.all { byName.getValue(path(it)).size == it.size.toLong() },
                    "Declared photo length differs")
                beforeMedia(cut)
                beforeStagingMedia(mediaBytes)
                for (photo in photos) {
                    checkpoint()
                    val bytes = zip.readExact(byName.getValue(path(photo)), photo.size)
                    checkMedia(photo, bytes)
                    stageMedia(photo, bytes)
                }
                checkpoint()
                onImportedHistory?.invoke(history)
                return cut
            }
        } catch (error: InvalidPortableBackup) {
            throw error
        } catch (error: IllegalArgumentException) {
            throw InvalidPortableBackup("Invalid archive data", error)
        }
    }

    internal fun verifyManifest(
        cut: BackupCut, policy: PortableBackupArchivePolicy = PortableBackupArchivePolicy.CLASSIC,
    ): List<StoredPhoto> {
        requireUuid(cut.backupId)
        requireUuid(cut.snapshotCutId)
        rejectUnless(cut.nodes.size <= MAX_BACKUP_NODES && cut.documents.size <= policy.maxDocuments, "Object limit")
        val nodes = verifyOrganizationMetadata(cut.nodes)
        val documents = cut.documents.associate { it.head.documentId to it.nodeId }
        verifyCopyMetadata(cut.copyOperations, documents.keys)
        if (cut.copyOperations.any { it.retiredTargetIds.isNotEmpty() }) {
            val revisions = cut.documents.flatMap { it.revisions }.associateBy { it.revisionId }
            for (operation in cut.copyOperations) for (pin in operation.intent.sources) {
                val revision = revisions[pin.head.revisionId] ?: continue // Historical source may no longer be present.
                rejectUnless(revision.documentId == pin.head.documentId &&
                    revision.storageGeneration == pin.head.storageGeneration &&
                    revision.previousRevisionId == pin.head.previousRevisionId, "Copy source revision ownership differs")
            }
        }
        verifyTrashMetadata(cut.trashEntries, documents, cut.nodes, cut.organizationTrash, cut.includesTrash)
        return verifyDocumentHistory(cut.documents, nodes.keys, policy)
    }

    internal fun verifyOrganizationMetadata(organization: List<OrganizationNode>): Map<String, OrganizationNode> {
        val nodes = organization.associateBy { it.id }
        rejectUnless(nodes.size == organization.size, "Repeated organization ID")
        for (node in organization) {
            requireUuid(node.id)
            val kind = OrganizationKind.entries.firstOrNull { it.code == node.kindCode }
                ?: throw InvalidPortableBackup("Unknown organization kind")
            val parent = node.parentId?.let { nodes[it] ?: throw InvalidPortableBackup("Missing parent") }
            val parentKind = parent?.let { p -> OrganizationKind.entries.firstOrNull { it.code == p.kindCode }
                ?: throw InvalidPortableBackup("Unknown parent kind") }
            rejectUnless(kind.allowsParent(parentKind), "Wrong parent kind")
            rejectUnless(node.createdAt >= 0 && node.name.orEmpty().length <= 200 &&
                node.address.orEmpty().length <= 500 && node.note.orEmpty().length <= 4_000,
                "Invalid organization fields")
        }
        val checked = hashSetOf<String>()
        for (node in organization) {
            val path = hashSetOf<String>()
            var id: String? = node.id
            while (id != null && id !in checked) {
                rejectUnless(path.add(id), "Organization cycle")
                id = nodes.getValue(id).parentId
            }
            checked.addAll(path)
        }

        return nodes
    }

    internal fun verifyTrashMetadata(
        entries: List<PhotoTrashEntry>, documents: Map<String, String?>, nodes: List<OrganizationNode>,
        markers: List<OrganizationTrashMarker>, includesTrash: Boolean = true,
    ) {
        rejectUnless(entries.size <= documents.size, "Trash entry count limit")
        val seen = hashSetOf<String>()
        for (entry in entries) {
            rejectUnless(includesTrash || entry.restoredToRecovery, "Excluded trash is present in backup")
            requireUuid(entry.photoId)
            requireUuid(entry.token)
            entry.originalNodeId?.let(::requireUuid)
            rejectUnless(documents.containsKey(entry.photoId) && seen.add(entry.photoId) &&
                documents[entry.photoId] == null && entry.trashedAt >= 0 &&
                (!entry.restoredToRecovery || entry.originalNodeId != null), "Conflicting trash entry")
        }
        if (markers.isNotEmpty()) {
            rejectUnless(includesTrash && markers.size <= nodes.size,
                "Invalid organization Trash scope or count")
            val photoTrashTokens = entries.mapTo(hashSetOf()) { it.token }
            for (marker in markers) {
                rejectUnless(marker.token !in photoTrashTokens, "Shared Trash token")
            }
            try {
                OrganizationTrashTree.build(nodes, markers)
            } catch (error: InvalidOrganizationTrash) {
                throw InvalidPortableBackup("Invalid organization Trash", error)
            }
        }

    }

    internal fun verifyDocumentHistory(
        documents: List<BackupDocument>, nodes: Set<String>,
        policy: PortableBackupArchivePolicy = PortableBackupArchivePolicy.CLASSIC,
    ): List<StoredPhoto> {
        rejectUnless(documents.size <= policy.maxDocuments, "Selected document limit")
        val photoIds = hashSetOf<String>()
        val mediaIds = hashSetOf<UUID>()
        val operations = hashSetOf<String>()
        val dimensionOwners = hashMapOf<UUID, String>()
        val revisions = hashSetOf<String>()
        var snapshotBytes = 0L
        return documents.map { document ->
            val h = document.head
            requireUuid(h.documentId)
            requireUuid(h.storageGeneration)
            requireUuid(h.revisionId ?: throw InvalidPortableBackup("Unconfirmed photo"))
            rejectUnless(photoIds.add(h.documentId) && (document.nodeId == null || document.nodeId in nodes),
                "Repeated photo ID or unknown placement")
            val chain = document.revisions
            rejectUnless(chain.isNotEmpty() && chain.first().revisionId == h.revisionId &&
                h.previousRevisionId == chain.getOrNull(1)?.revisionId, "Invalid revision head")
            var stored: StoredPhoto? = null
            for ((i, rev) in chain.withIndex()) {
                requireUuid(rev.revisionId)
                requireUuid(rev.saveOperationId)
                rejectUnless(rev.documentId == h.documentId && rev.storageGeneration == h.storageGeneration &&
                    rev.previousRevisionId == chain.getOrNull(i + 1)?.revisionId && rev.editGeneration > 0 &&
                    operations.add(rev.saveOperationId) && revisions.add(rev.revisionId) &&
                    revisions.size <= policy.maxRevisions, "Invalid revision chain")
                snapshotBytes += rev.snapshot.size
                rejectUnless(rev.snapshot.size in 1..MAX_SNAPSHOT_BYTES && snapshotBytes <= MAX_BACKUP_SNAPSHOT_BYTES &&
                    sha256(rev.snapshot) == rev.snapshotDigest, "Snapshot size or digest differs")
                val snapshot = SnapshotCodec.decode(rev.snapshot)
                rejectUnless(snapshot.photo.id.documentId == h.documentId &&
                    (stored == null || stored == snapshot.photo), "Snapshot media identity differs")
                for (dimension in snapshot.dimensions) {
                    val previousOwner = dimensionOwners.putIfAbsent(dimension.id, h.documentId)
                    rejectUnless(previousOwner == null || previousOwner == h.documentId, "Shared dimension ID")
                }
                stored = snapshot.photo
            }
            checkNotNull(stored).also { rejectUnless(mediaIds.add(it.mediaId), "Repeated media ID") }
        }
    }

    internal fun verifyCopyMetadata(copies: List<BackupCopyOperation>, documents: Set<String>) {
        val retiredCount = copies.sumOf { it.retiredTargetIds.size.toLong() }
        rejectUnless(retiredCount <= MAX_BACKUP_RETIRED_COPY_TARGETS && copies.size <= documents.size + retiredCount,
            "Copy operation or retired target count limit")
        val operationIds = hashSetOf<UUID>()
        val targetIds = hashSetOf<String>()
        for ((intent, receipt, retired) in copies) {
            OrganizationPhotoCopyIntentCodec.encode(intent)
            rejectUnless(receipt.operationId == intent.operationId && operationIds.add(receipt.operationId) &&
                receipt.destination == intent.destination && receipt.fingerprint.length == 64 &&
                receipt.fingerprint.all { it in '0'..'9' || it in 'a'..'f' }, "Invalid copy receipt")
            val sourceIds = intent.sources.mapTo(hashSetOf()) { it.head.documentId }
            val versions = intent.sources.map { it.head.documentId to it.head.revisionId }
            rejectUnless(receipt.origins.map { it.sourceId to it.sourceRevision } == versions, "Copy source list differs")
            rejectUnless(receipt.origins.mapTo(hashSetOf()) { it.targetId }.containsAll(retired),
                "Unclaimed retired copy target")
            for (origin in receipt.origins) {
                requireUuid(origin.targetId)
                val present = origin.targetId in documents
                val wasRetired = origin.targetId in retired
                rejectUnless(present != wasRetired && origin.targetId !in sourceIds &&
                    targetIds.add(origin.targetId), "Missing, reused or self-referencing copy target")
            }
        }
    }

    private class BoundedManifest : ByteArrayOutputStream() {
        override fun write(value: Int) {
            rejectUnless(size() < MAX_MANIFEST_BYTES, "Manifest size limit")
            super.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            rejectUnless(length <= MAX_MANIFEST_BYTES - size(), "Manifest size limit")
            super.write(bytes, offset, length)
        }
    }

    internal fun verifyImportedHistory(cut: BackupCut, history: List<ImportedCopyHistoryEvidence>) {
        if (history.isEmpty()) return
        rejectUnless(history.size <= MAX_HISTORY_BUNDLES, "Too many imported history bundles")
        val documents = cut.documents.associateBy { it.head.documentId }
        val nodes = cut.nodes.mapTo(hashSetOf()) { it.id }
        val revisions = cut.documents.flatMap { it.revisions }.associateBy { it.revisionId }
        val nativeTargets = cut.copyOperations.flatMap { it.receipt.origins }.mapTo(hashSetOf()) { it.targetId }
        val imports = hashSetOf<UUID>()
        val historyTargets = hashSetOf<String>()
        for (bundle in history) {
            rejectUnless(imports.add(bundle.importOperation), "Repeated history bundle")
            for (record in bundle.audit) {
                record.localDestinationId?.let {
                    rejectUnless(it in nodes, "Detached history destination is missing")
                }
                for (link in record.links) {
                    link.localTargetId?.let {
                        rejectUnless(historyTargets.add(it) && it !in nativeTargets,
                            "Conflicting history target")
                        val retired = it in bundle.locallyRetiredTargets
                        rejectUnless(if (retired) it !in documents && it !in nodes && it !in revisions
                            else it in documents, "Detached history target state differs")
                    }
                    link.localSourceId?.let {
                        rejectUnless(it in documents ||
                            (it in bundle.locallyRetiredTargets && link.localSourceRevisionId == null),
                            "Detached history source is missing")
                    }
                    link.localSourceRevisionId?.let {
                        rejectUnless(revisions[it]?.documentId == link.localSourceId && link.localSourceId != null,
                            "Detached history source revision belongs to another photo")
                    }
                }
            }
        }
    }

    private fun encode(
        cut: BackupCut, importedHistory: List<ImportedCopyHistoryEvidence>,
    ): ByteArray = BoundedManifest().apply {
        DataOutputStream(this).use { d ->
            d.writeInt(MAGIC)
            val format = when {
                importedHistory.isNotEmpty() -> IMPORTED_HISTORY_FORMAT
                cut.copyOperations.any { it.retiredTargetIds.isNotEmpty() } -> RETIRED_COPY_TARGET_FORMAT
                cut.organizationTrash.isNotEmpty() -> ORGANIZATION_TRASH_FORMAT
                cut.trashEntries.isNotEmpty() -> PHOTO_TRASH_FORMAT
                cut.copyOperations.isNotEmpty() -> COPY_PROVENANCE_FORMAT
                else -> LEGACY_FORMAT
            }
            d.writeInt(format)
            d.writeInt(MEASUREMENT_ENCODING)
            d.writeUTF(cut.backupId)
            d.writeUTF(cut.snapshotCutId)
            d.writeByte(if (cut.includesTrash) SCOPE_FULL else SCOPE_WITHOUT_TRASH)
            d.writeInt(cut.nodes.size)
            for (node in cut.nodes) {
                d.writeUTF(node.id); d.optional(node.parentId); d.writeInt(node.kindCode)
                d.optional(node.name); d.optional(node.address); d.optional(node.note); d.writeLong(node.createdAt)
            }
            d.writeInt(cut.documents.size)
            for ((h, node, revisions) in cut.documents) {
                d.writeUTF(h.documentId); d.writeUTF(h.storageGeneration)
                d.writeUTF(checkNotNull(h.revisionId)); d.optional(h.previousRevisionId); d.optional(node)
                d.writeInt(revisions.size)
                for (revision in revisions) {
                    d.writeUTF(revision.revisionId); d.optional(revision.previousRevisionId)
                    d.writeUTF(revision.saveOperationId); d.writeLong(revision.editGeneration)
                    d.writeUTF(revision.snapshotDigest)
                    d.writeInt(revision.snapshot.size); d.write(revision.snapshot)
                }
            }
            if (format >= COPY_PROVENANCE_FORMAT) {
                d.writeInt(cut.copyOperations.size)
                for ((intent, receipt, retired) in cut.copyOperations) {
                    val encoded = OrganizationPhotoCopyIntentCodec.encode(intent)
                    d.writeInt(encoded.size)
                    d.write(encoded)
                    d.writeUTF(receipt.fingerprint)
                    for (origin in receipt.origins) {
                        d.writeUTF(origin.targetId)
                        if (format >= RETIRED_COPY_TARGET_FORMAT) d.writeByte(if (origin.targetId in retired) 1 else 0)
                    }
                }
            }
            if (format >= PHOTO_TRASH_FORMAT) {
                d.writeInt(cut.trashEntries.size)
                for (entry in cut.trashEntries) {
                    d.writeUTF(entry.photoId)
                    d.optional(entry.originalNodeId)
                    d.writeUTF(entry.token)
                    d.writeLong(entry.trashedAt)
                    d.writeByte(if (entry.restoredToRecovery) 1 else 0)
                }
            }
            if (format >= ORGANIZATION_TRASH_FORMAT) {
                d.writeInt(cut.organizationTrash.size)
                for (marker in cut.organizationTrash) {
                    d.writeUTF(marker.rootId)
                    d.writeUTF(marker.originalParentId)
                    d.writeUTF(marker.token)
                    d.writeLong(marker.trashedAt)
                }
            }
            if (format >= IMPORTED_HISTORY_FORMAT) {
                d.writeInt(importedHistory.size)
                var remaining = MAX_HISTORY_BYTES
                for (bundle in importedHistory) {
                    val encoded = ImportedCopyHistoryCodec.encode(bundle)
                    rejectUnless(encoded.size <= remaining, "Imported history budget exceeded")
                    remaining -= encoded.size
                    d.writeLong(bundle.importOperation.mostSignificantBits)
                    d.writeLong(bundle.importOperation.leastSignificantBits)
                    d.writeUTF(bundle.archiveSha256)
                    d.writeInt(encoded.size)
                    d.write(encoded)
                }
            }
        }
    }.toByteArray().also { rejectUnless(it.size <= MAX_MANIFEST_BYTES, "Manifest size limit") }

    private fun decode(
        bytes: ByteArray, policy: PortableBackupArchivePolicy, allowOrganizationTrash: Boolean, allowRetiredCopyTargets: Boolean,
        allowImportedHistory: Boolean,
    ): BackupWithImportedHistory =
        DataInputStream(ByteArrayInputStream(bytes)).use { d ->
        rejectUnless(d.readInt() == MAGIC, "Unsupported backup format")
        val format = d.readInt()
        val maximum = when {
            allowImportedHistory -> IMPORTED_HISTORY_FORMAT
            allowRetiredCopyTargets -> RETIRED_COPY_TARGET_FORMAT
            allowOrganizationTrash -> ORGANIZATION_TRASH_FORMAT
            else -> PHOTO_TRASH_FORMAT
        }
        rejectUnless(format in LEGACY_FORMAT..maximum && d.readInt() == MEASUREMENT_ENCODING,
            "Unsupported backup format")
        val backupId = d.readUTF()
        val snapshotCutId = d.readUTF()
        val includesTrash = when (d.readUnsignedByte()) {
            SCOPE_FULL -> true
            SCOPE_WITHOUT_TRASH -> false
            else -> throw InvalidPortableBackup("Unsupported backup scope")
        }
        val nodes = List(d.count(MAX_BACKUP_NODES)) {
            OrganizationNode(d.readUTF(), d.optional(), d.readInt(), d.optional(), d.optional(),
                d.optional(), d.readLong())
        }
        var count = 0
        var total = 0L
        val documents = List(d.count(policy.maxDocuments)) {
            val head = DocumentHead(d.readUTF(), d.readUTF(), d.readUTF(), d.optional())
            val placement = d.optional()
            val n = d.count(policy.maxRevisions - count)
            count += n
            rejectUnless(count <= policy.maxRevisions, "Revision count limit")
            val rows = List(n) {
                val id = d.readUTF()
                val previous = d.optional()
                val operation = d.readUTF()
                val generation = d.readLong()
                val digest = d.readUTF()
                val size = d.count(MAX_SNAPSHOT_BYTES)
                total += size
                rejectUnless(size > 0 && total <= MAX_BACKUP_SNAPSHOT_BYTES, "Snapshot size limit")
                val snapshot = d.readNBytes(size)
                rejectUnless(snapshot.size == size, "Truncated snapshot")
                DocumentRevision(id, head.documentId, head.storageGeneration, previous, operation, generation, digest, snapshot)
            }
            BackupDocument(head, placement, rows)
        }
        val operations = if (format == LEGACY_FORMAT) emptyList() else {
            val maxTargets = documents.size + if (format >= RETIRED_COPY_TARGET_FORMAT) MAX_BACKUP_RETIRED_COPY_TARGETS else 0
            val n = d.count(maxTargets).also {
                rejectUnless(format >= PHOTO_TRASH_FORMAT || it > 0, "Empty copy operation metadata")
            }
            var origins = 0
            var retiredTargets = 0
            List(n) {
                val size = d.count(MAX_COPY_INTENT_BYTES)
                val encoded = d.readNBytes(size)
                rejectUnless(encoded.size == size, "Truncated copy operation")
                val intent = OrganizationPhotoCopyIntentCodec.decode(encoded)
                origins += intent.sources.size
                rejectUnless(origins <= maxTargets, "Copy target count limit")
                val fingerprint = d.readUTF()
                val retired = hashSetOf<String>()
                val mapping = intent.sources.map { pin ->
                    val target = d.readUTF()
                    if (format >= RETIRED_COPY_TARGET_FORMAT) {
                        val state = d.readUnsignedByte()
                        rejectUnless(state in 0..1, "Invalid copy target state")
                        if (state == 1) rejectUnless(++retiredTargets <= MAX_BACKUP_RETIRED_COPY_TARGETS && retired.add(target),
                            "Repeated or excessive retired copy target")
                    }
                    PhotoCopyOrigin(target, pin.head.documentId, checkNotNull(pin.head.revisionId))
                }
                BackupCopyOperation(intent, PhotoCopyReceipt(intent.operationId, fingerprint, intent.destination, mapping), retired)
            }.also {
                rejectUnless(format != RETIRED_COPY_TARGET_FORMAT || retiredTargets > 0, "Empty copy retirement metadata")
            }
        }
        val trash = if (format < PHOTO_TRASH_FORMAT) emptyList() else {
            val n = d.count(documents.size).also {
                rejectUnless(format >= ORGANIZATION_TRASH_FORMAT || it > 0, "Empty trash metadata")
            }
            List(n) {
                val id = d.readUTF()
                val original = d.optional()
                val token = d.readUTF()
                val time = d.readLong()
                val state = d.readUnsignedByte()
                rejectUnless(state in 0..1, "Invalid trash state")
                PhotoTrashEntry(id, original, token, time, restoredToRecovery = state == 1)
            }
        }
        val organizationTrash = if (format < ORGANIZATION_TRASH_FORMAT) emptyList() else {
            val n = d.count(nodes.size).also {
                rejectUnless(format != ORGANIZATION_TRASH_FORMAT || it > 0, "Empty organization trash metadata")
            }
            List(n) { OrganizationTrashMarker(d.readUTF(), d.readUTF(), d.readUTF(), d.readLong()) }
        }
        val history = if (format < IMPORTED_HISTORY_FORMAT) emptyList() else {
            var remaining = MAX_HISTORY_BYTES
            val n = d.count(MAX_HISTORY_BUNDLES)
            rejectUnless(n > 0, "Empty imported history")
            List(n) {
                val operation = UUID(d.readLong(), d.readLong())
                val archiveSha = d.readUTF()
                val size = d.count(remaining)
                rejectUnless(size > 0 && size <= d.available(), "Invalid imported history size")
                remaining -= size
                ImportedCopyHistoryCodec.decode(d.readNBytes(size), operation, archiveSha)
            }
        }
        rejectUnless(d.read() == -1, "Unexpected manifest bytes")
        BackupWithImportedHistory(
            BackupCut(backupId, snapshotCutId, nodes, documents, operations, trash, includesTrash, organizationTrash),
            history,
        )
    }

    private const val CLASSIC_ZIP_END_BYTES = 22L
    private const val ZIP64_LOCATOR_BYTES = 20L
    private const val ZIP64_END_BYTES = 56L
    private const val CLASSIC_UINT16_MAX = 0xffff
    private const val CLASSIC_UINT32_MAX = 0xffffffffL

    private fun checkZipDirectoryBounds(file: File, policy: PortableBackupArchivePolicy): Int = RandomAccessFile(file, "r").use { input ->
        // Bound the directory before ZipFile opens it. This is intentionally
        // bounded even for the separate QA profile; regular limits stay unchanged.
        val size = input.length()
        rejectUnless(size in CLASSIC_ZIP_END_BYTES..policy.maxBytes, "Archive size limit")
        val end = size - CLASSIC_ZIP_END_BYTES
        input.seek(end)
        rejectUnless(input.readInt() == 0x504b0506 && input.readInt() == 0, "Unsupported ZIP directory")
        val diskEntries = input.readLeZipShort()
        val entries = input.readLeZipShort()
        val length = input.readLeZipInt()
        val start = input.readLeZipInt()
        rejectUnless(input.readUnsignedShort() == 0, "ZIP comments are unsupported")

        val hasPlaceholder = diskEntries == CLASSIC_UINT16_MAX || entries == CLASSIC_UINT16_MAX ||
            length == CLASSIC_UINT32_MAX || start == CLASSIC_UINT32_MAX
        if (!hasPlaceholder && start <= end && length == end - start) {
            rejectUnless(diskEntries == entries, "Invalid ZIP directory count")
            return@use boundedZipDirectory(entries.toLong(), length, start, end, policy)
        }

        rejectUnless(policy.allowsZip64, "Unsupported ZIP directory")
        // Permit the standard single-disk form without an extensible data
        // sector. Offsets must refer to the exact adjoining records; do not
        // follow an arbitrary file-controlled seek or trust unbounded counts.
        val locator = end - ZIP64_LOCATOR_BYTES
        val wideEnd = locator - ZIP64_END_BYTES
        rejectUnless(wideEnd >= 0L, "Invalid ZIP64 directory position")
        input.seek(locator)
        rejectUnless(input.readInt() == 0x504b0607 && input.readLeZipInt() == 0L &&
            input.readLeZipLong() == wideEnd && input.readLeZipInt() == 1L, "Invalid ZIP64 locator")
        input.seek(wideEnd)
        rejectUnless(input.readInt() == 0x504b0606 && input.readLeZipLong() == ZIP64_END_BYTES - 12L,
            "Unsupported ZIP64 directory")
        val madeByVersion = input.readLeZipShort() and 0xff
        val neededVersion = input.readLeZipShort()
        rejectUnless(madeByVersion >= 45 && neededVersion >= 45 &&
            input.readLeZipInt() == 0L && input.readLeZipInt() == 0L, "Unsupported ZIP64 version or disk")
        val wideDiskEntries = input.readLeZipLong()
        val wideEntries = input.readLeZipLong()
        val wideLength = input.readLeZipLong()
        val wideStart = input.readLeZipLong()
        rejectUnless(wideDiskEntries == wideEntries &&
            (diskEntries == CLASSIC_UINT16_MAX || diskEntries.toLong() == wideDiskEntries) &&
            (entries == CLASSIC_UINT16_MAX || entries.toLong() == wideEntries) &&
            (length == CLASSIC_UINT32_MAX || length == wideLength) &&
            (start == CLASSIC_UINT32_MAX || start == wideStart), "Conflicting ZIP64 directory fields")
        boundedZipDirectory(wideEntries, wideLength, wideStart, wideEnd, policy)
    }

    private fun boundedZipDirectory(
        count: Long, length: Long, start: Long, end: Long, policy: PortableBackupArchivePolicy,
    ): Int {
        rejectUnless(count in 2L..(policy.maxDocuments + 2L) &&
            length in (46L * count)..policy.maxCentralDirectoryBytes &&
            start in 1L..end && length == end - start, "Invalid ZIP directory size")
        return count.toInt()
    }

    private fun RandomAccessFile.readLeZipShort(): Int =
        java.lang.Short.reverseBytes(readShort()).toInt() and CLASSIC_UINT16_MAX

    private fun RandomAccessFile.readLeZipInt(): Long =
        Integer.reverseBytes(readInt()).toLong() and CLASSIC_UINT32_MAX

    private fun RandomAccessFile.readLeZipLong(): Long =
        java.lang.Long.reverseBytes(readLong()).also { rejectUnless(it >= 0L, "ZIP64 field outside supported range") }

    private fun ZipOutputStream.entry(name: String, bytes: ByteArray) {
        val item = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = size
            crc = crc(bytes)
        }
        putNextEntry(item)
        write(bytes)
        closeEntry()
    }

    private fun ZipFile.readExact(entry: ZipEntry, maximum: Int): ByteArray {
        rejectUnless(entry.size in 1L..maximum.toLong(), "Entry size limit")
        val bytes = getInputStream(entry).use { it.readNBytes(entry.size.toInt() + 1) }
        rejectUnless(bytes.size.toLong() == entry.size && crc(bytes) == entry.crc, "Entry bytes differ")
        return bytes
    }

    private fun checkMedia(photo: StoredPhoto, bytes: ByteArray) =
        rejectUnless(bytes.size == photo.size && sha256(bytes) == photo.sha256, "Photo content differs")

    private fun path(photo: StoredPhoto): String =
        "media/${photo.mediaId}.${checkNotNull(PhotoMediaFormat.fromMime(photo.mimeType)).suffix}"

    private fun crc(bytes: ByteArray): Long = CRC32().apply { update(bytes) }.value
    private fun DataOutputStream.optional(value: String?) {
        writeBoolean(value != null)
        if (value != null) writeUTF(value)
    }
    private fun DataInputStream.optional(): String? = when (readUnsignedByte()) {
        0 -> null
        1 -> readUTF()
        else -> throw InvalidPortableBackup("Invalid optional field")
    }
    private fun DataInputStream.count(maximum: Int): Int = readInt().also {
        rejectUnless(it in 0..maximum, "Invalid count or length")
    }
    private fun requireUuid(value: String) {
        rejectUnless(value.length == 36 && UUID.fromString(value).toString() == value, "Invalid identity")
    }
    private inline fun rejectUnless(condition: Boolean, reason: String) {
        if (!condition) throw InvalidPortableBackup(reason)
    }
}
