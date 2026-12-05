package cz.craftplan.app

import android.graphics.Bitmap
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class PhotoConfirmation {
    AUTOMATIC, EXPLICIT;

    fun permits(sourceDamaged: Boolean): Boolean = !sourceDamaged
}

internal enum class CameraResultMode {
    CRAFTPLAN_PREVIEW, DIRECT_AFTER_SUCCESS;

    fun confirmsAutomatically(resultSucceeded: Boolean, sourceDamaged: Boolean): Boolean =
        this == DIRECT_AFTER_SUCCESS && resultSucceeded && PhotoConfirmation.AUTOMATIC.permits(sourceDamaged)
}

internal data class ImportPreview(
    val candidate: ImportCandidate, val photo: StoredPhoto, val bitmap: Bitmap, val sourceDamaged: Boolean,
    val quality: PhotoQuality = PhotoQuality.FULL,
)
internal data class PhotoList(
    val confirmed: List<PhotoId>, val pending: List<ImportCandidate>, val captures: List<PhotoId> = emptyList(),
    val confirmedWithRecoverySources: List<PhotoId> = emptyList(),
    // Presentation hint only: never permission to delete or hide a protected source.
    val emptyCaptureOnly: Set<PhotoId> = emptySet(),
    val unconfirmedPublications: List<PhotoId> = emptyList(),
    val placements: Map<String, String> = emptyMap(),
    val trashEntries: List<PhotoTrashEntry> = emptyList(),
)

internal sealed interface CaptureSource {
    val photoId: PhotoId

    data class Camera(override val photoId: PhotoId) : CaptureSource
    data class Result(override val photoId: PhotoId) : CaptureSource
    data class Stage(val candidate: ImportCandidate) : CaptureSource {
        override val photoId get() = candidate.photoId
    }
}

internal data class CaptureCopy(val candidate: ImportCandidate, val bytes: ByteArray)

internal sealed interface PhotoRecoveryCase {
    val id: PhotoId
    data class Camera(override val id: PhotoId) : PhotoRecoveryCase
    data class Import(val candidate: ImportCandidate) : PhotoRecoveryCase {
        override val id get() = candidate.photoId
    }
    data class Saved(override val id: PhotoId) : PhotoRecoveryCase
}

internal fun PhotoList.recoveryCases(active: PhotoId?, failed: PhotoId?): List<PhotoRecoveryCase> = buildList {
    captures.filterNot { it == active || it in emptyCaptureOnly }.forEach { add(PhotoRecoveryCase.Camera(it)) }
    pending.forEach { add(PhotoRecoveryCase.Import(it)) }
    (listOfNotNull(failed) + confirmedWithRecoverySources).distinct().filterNot { it == active }
        .forEach { add(PhotoRecoveryCase.Saved(it)) }
}

// Technical inspection is separate from the user's photo recovery list.
internal fun PhotoList.emptyTechnicalCaptures(active: PhotoId?, failed: PhotoId?): List<PhotoId> =
    captures.filter { it in emptyCaptureOnly && it != active && it != failed }

internal fun PhotoList.automaticRecoveryIndex(cases: List<PhotoRecoveryCase>, failed: PhotoId?): Int {
    val failedIndex = cases.indexOfFirst { it is PhotoRecoveryCase.Saved && it.id == failed }
    if (failedIndex >= 0) return failedIndex
    return cases.indexOfFirst { it.id !in emptyCaptureOnly }
}

/** Retain the selected identity when possible; after discard use the nearest page. */
internal fun recoveryPageIndex(cases: List<PhotoRecoveryCase>, selected: PhotoId?, fallback: Int): Int {
    if (cases.isEmpty()) return -1
    val index = cases.indexOfFirst { it.id == selected }
    return if (index >= 0) index else fallback.coerceIn(cases.indices)
}

/** One optional display-only neighbour; no probing of external camera writers. */
internal fun recoveryPrefetchCase(cases: List<PhotoRecoveryCase>, selected: PhotoId): PhotoRecoveryCase.Import? {
    val index = cases.indexOfFirst { it.id == selected }
    if (index < 0) return null
    return (cases.getOrNull(index + 1) ?: cases.getOrNull(index - 1)) as? PhotoRecoveryCase.Import
}

/** One automatic offer per editor session, independent of the menu's composition.
 * Explicitly deferred work remains in the normal recovery list. */
internal class AutomaticRecoveryOffer {
    private var handled = false

    fun suppress() {
        handled = true
    }

    fun takeIndex(photos: PhotoList, cases: List<PhotoRecoveryCase>, failed: PhotoId?): Int {
        if (handled || cases.isEmpty()) return -1
        suppress()
        return photos.automaticRecoveryIndex(cases, failed)
    }
}

internal data class RecoveryImage<T>(val image: T, val sourceDamaged: Boolean)

internal data class PhotoRecoveryPreview<T>(
    val image: T, val discardCandidate: ImportCandidate?, val sourceDamaged: Boolean,
)

internal class PhotoImports(
    private val directory: File,
    private val syncDirectory: (File) -> Unit,
    private val staging: ImportStaging,
    private val transactions: DocumentTransactions,
    private val catalog: PhotoImportDao,
    private val organization: OrganizationStore?,
    private val photoTrash: PhotoTrashDao?,
    private val repository: (StoredPhoto, () -> ByteArray) -> DocumentRepository,
) {
    constructor(
        directory: File, syncDirectory: (File) -> Unit, staging: ImportStaging,
        transactions: DocumentTransactions, catalog: PhotoImportDao,
        repository: (StoredPhoto, () -> ByteArray) -> DocumentRepository,
    ) : this(directory, syncDirectory, staging, transactions, catalog, null, null, repository)

    private val captureLock = Mutex()
    private val recoveryPreviewLock = Mutex()
    private val captures = CameraCaptureStore(File(directory, CameraCaptureStore.DIRECTORY), syncDirectory)

    /** Restore is gated on an otherwise empty workspace, including unresolved files.
     * Caller serializes entry from the UI; do not take captureLock under a DB writer. */
    fun hasBackupDrafts(): Boolean = captures.attempts().isNotEmpty() ||
        checkNotNull(directory.list()).any {
            it.startsWith("import-") || it.startsWith(".import-") || it.startsWith(".camera-rejected-")
        }

    private data class PublishedPhotoCut(
        val ids: List<String>, val placements: Map<String, String>,
        val trash: List<PhotoTrashEntry>, val hiddenNodes: Set<String>,
    )

    suspend fun list(): PhotoList {
        // Repair only proven completed receives; partial streams never become candidates.
        staging.recoverCompletedExternalReceives()
        val (confirmedIds, placements, trash, hiddenNodes) = transactions.read {
            PublishedPhotoCut(confirmedPhotoIds(), organization?.publishedPlacements().orEmpty(),
                photoTrash?.all().orEmpty(), organization?.hiddenNodesInTransaction().orEmpty())
        }
        val hidden = trash.filterNot { it.restoredToRecovery }.mapTo(hashSetOf()) { it.photoId }
        val allPublished = confirmedIds.mapNotNull { id ->
            try {
                PhotoId(id).takeIf { it.documentId == id }
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        val published = allPublished.filterNot { it.documentId in hidden || placements[it.name] in hiddenNodes }
        val cameraAttempts = captures.attempts()
        val committed = allPublished.toHashSet()
        val staged = staging.candidates()
        val conflictingStages = staged.groupBy { it.photoId }.filterValues { it.size > 1 }.keys
        val publicationIds = staging.publicationIds()
        val stagedIds = staged.mapTo(hashSetOf()) { it.photoId }
        val pendingCaptures = (cameraAttempts + conflictingStages + publicationIds.filterNot { it in stagedIds })
            .distinct().filterNot { it in committed }
        val represented = (allPublished + pendingCaptures).toHashSet()
        val recoveryIds = (cameraAttempts + stagedIds + publicationIds).toHashSet()
        val emptyCandidates = pendingCaptures.filter { it !in stagedIds && captures.isEmptyOutput(it) }
        val emptyCaptureOnly = if (emptyCandidates.isEmpty()) emptySet() else transactions.read {
            emptyCandidates.filterTo(hashSetOf()) {
                !staging.hasPublication(it) && head(it.documentId) == null && !hasRevisions(it.documentId) && !catalog.exists(it.name)
            }
        }
        // A visible head can precede the directory ACK. Its private input is retained until
        // confirmation succeeds. Re-prove only these exceptional rows, not every saved photo.
        val withRecoverySources = published.filter { it in recoveryIds }
        val uncertain = withRecoverySources.filterNot { hasDurableFirstPublication(it) }
        return PhotoList(published - uncertain.toSet(), staged.filterNot { it.photoId in represented },
            pendingCaptures, withRecoverySources, emptyCaptureOnly, uncertain, placements, trash)
    }

    private suspend fun hasDurableFirstPublication(id: PhotoId): Boolean = try {
        val verified = DocumentRepository.openConfirmed(transactions, id, ::existingRepository)
        val photo = verified.snapshot.photo
        val initial = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, photo))
        val initialDigest = sha256(initial)
        val exact = !verified.recovered && photo.id == id && transactions.read {
            val current = head(id.documentId)
            val operation = operation(id.name)
            current != null && current.storageGeneration == verified.version.storageGeneration &&
                current.revisionId == verified.version.revisionId &&
                operation != null && operation.documentId == id.documentId &&
                operation.storageGeneration == verified.version.storageGeneration &&
                operation.revisionId == photo.mediaId.toString() &&
                operation.previousRevisionId == null && operation.editGeneration == 1L &&
                operation.snapshotDigest == initialDigest && operation.snapshot.contentEquals(initial)
        }
        // openConfirmed already validates the media and re-establishes the media barriers.
        if (exact) storagePhase(StoragePhase.DB_DIRECTORY_SYNC) { syncDirectory(directory) }
        exact
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    fun receive(
        input: InputStream, timing: PhotoImportTiming? = null, quality: PhotoQuality = PhotoQuality.FULL,
    ): ImportCandidate = receiveWithId(input, timing, quality, PhotoId(UUID.randomUUID().toString()))

    suspend fun receiveInto(
        input: InputStream, timing: PhotoImportTiming?, quality: PhotoQuality, nodeId: String?,
    ): ImportCandidate {
        val id = reserveDestination(nodeId)
        return receiveWithId(input, timing, quality, id)
    }

    private fun receiveWithId(
        input: InputStream, timing: PhotoImportTiming?, quality: PhotoQuality, id: PhotoId,
    ): ImportCandidate = storagePhase(StoragePhase.IMPORT_STAGE) {
        if (quality != PhotoQuality.FULL) staging.recordQuality(id, quality)
        try {
            staging.receive(input, id, timing = timing, recoverCompletedExternalReceive = true)
        } catch (error: Exception) {
            // Preserve the draft quality with either a ready file or a complete-receive record.
            if (!staging.hasCompletedExternalReceive(id) && staging.candidates().none { it.photoId == id }) {
                staging.clearDraftFiles(id)
            }
            throw error
        }
    }

    fun beginCapture(quality: PhotoQuality = PhotoQuality.FULL): PhotoId = storagePhase(StoragePhase.CAMERA_CAPTURE) {
        captures.begin().also { if (quality != PhotoQuality.FULL) staging.recordQuality(it, quality) }
    }

    suspend fun beginCaptureIn(quality: PhotoQuality, nodeId: String?): PhotoId = storagePhase(StoragePhase.CAMERA_CAPTURE) {
        val id = reserveDestination(nodeId)
        captures.begin(id).also { if (quality != PhotoQuality.FULL) staging.recordQuality(it, quality) }
    }

    suspend fun destination(id: PhotoId): String? = organization?.placement(id)

    private suspend fun reserveDestination(nodeId: String?): PhotoId = PhotoId(UUID.randomUUID().toString()).also {
        if (nodeId != null) {
            checkNotNull(organization).reserve(it, nodeId)
            storagePhase(StoragePhase.DB_DIRECTORY_SYNC) { syncDirectory(directory) }
        }
    }

    fun captureQuality(id: PhotoId): PhotoQuality = staging.quality(id)

    suspend fun updateCaptureQuality(id: PhotoId, quality: PhotoQuality) = captureLock.withLock {
        requireCaptureIdle(id)
        check(captures.isEmptyOutput(id) && captureCandidate(id) == null)
        require(!hasConfirmationEvidence(id) && staging.rejectedCapture(id) == null)
        staging.recordQuality(id, quality)
    }

    suspend fun updateQuality(candidate: ImportCandidate, quality: PhotoQuality) = captureLock.withLock {
        require(!hasConfirmationEvidence(candidate.photoId))
        check(captureCandidate(candidate.photoId) == candidate)
        staging.recordQuality(candidate.photoId, quality)
    }

    suspend fun finishCanceledCapture(id: PhotoId, writerNeverStarted: Boolean = false) = captureLock.withLock {
        // CANCELED and revoking a FileProvider grant do not close already-open descriptors.
        // Leave zero-byte reservations in technical inspection; late bytes remain recoverable.
        if (!writerNeverStarted) return@withLock
        storagePhase(StoragePhase.CAMERA_CAPTURE) {
            transactions.write {
                if (!staging.hasPublication(id) && head(id.documentId) == null && !hasRevisions(id.documentId) && !catalog.exists(id.name) &&
                    staging.candidates().none { it.photoId == id } && staging.rejectedCapture(id) == null
                ) {
                    captures.discardEmpty(id)
                    if (captures.outputDefinitelyAbsent(id)) staging.clearDraftFiles(id)
                }
            }
        }
    }

    suspend fun stageCapture(id: PhotoId): ImportCandidate = captureLock.withLock {
        storagePhase(StoragePhase.CAMERA_CAPTURE) {
            requireCaptureIdle(id)
            transactions.read { check(head(id.documentId)?.revisionId == null && !hasRevisions(id.documentId)) }
            check(staging.rejectedCapture(id) == null)
            val publication = staging.publication(id)
            if (publication != null) {
                staging.verifyResult(publication.result)
                return@storagePhase publication.source
            }
            val existing = captureCandidate(id)
            if (existing != null) {
                if (captures.hasOutput(id)) checkCaptureBytes(existing)
                existing
            } else captures.readOutput(id) { input ->
                if (input.channel.size() == 0L) throw ImportValidationFailure(ImportRejection.CAMERA_OUTPUT_EMPTY)
                staging.receive(input, id, beforePublish = ::checkCaptureBytes)
            }
        }
    }

    suspend fun captureSources(id: PhotoId): List<CaptureSource> = captureLock.withLock {
        buildList {
            if (captures.hasOutput(id)) add(CaptureSource.Camera(id))
            staging.candidates().filter { it.photoId == id }.forEach { add(CaptureSource.Stage(it)) }
            if (staging.hasPublication(id)) add(CaptureSource.Result(id))
        }
    }

    suspend fun resumeCaptureRejections(active: PhotoId?, releaseOutput: (PhotoId) -> Unit) {
        for (id in staging.rejectedCaptureIds()) {
            if (id == active) continue
            inspectCameraRecovery {
                currentCoroutineContext().ensureActive()
                releaseOutput(id)
                captureLock.withLock {
                    staging.rejectedCapture(id)?.let { finishCaptureRejection(it) }
                }
            }
        }
    }

    /** No bitmap or source bytes are prepared until a single case is selected. */
    suspend fun <T : Any> inspectRecovery(
        case: PhotoRecoveryCase, releaseOutput: (PhotoId) -> Unit, decode: (CaptureCopy) -> RecoveryImage<T>,
    ): PhotoRecoveryPreview<T>? = recoveryPreviewLock.withLock {
        val sources = when (case) {
            is PhotoRecoveryCase.Import -> listOf(CaptureSource.Stage(case.candidate))
            else -> {
                currentCoroutineContext().ensureActive()
                releaseOutput(case.id)
                captureSources(case.id)
            }
        }
        for (source in sources) {
            val result = inspectCameraRecovery {
                val copy = readCaptureCopy(source)
                val candidate = ImportCandidate(case.id, copy.candidate.digest)
                val canDiscard = case is PhotoRecoveryCase.Camera && inspectCameraRecovery {
                    canRejectRecoveryCapture(candidate)
                } == true
                currentCoroutineContext().ensureActive()
                val decoded = decode(copy)
                PhotoRecoveryPreview(decoded.image, candidate.takeIf { canDiscard }, decoded.sourceDamaged)
            }
            if (result != null) return@withLock result
        }
        null
    }

    private suspend fun canRejectRecoveryCapture(candidate: ImportCandidate): Boolean = captureLock.withLock {
        val id = candidate.photoId
        if (staging.hasPublication(id) || staging.rejectedCapture(id) != null ||
            transactions.read { head(id.documentId) != null || hasRevisions(id.documentId) || catalog.exists(id.name) }
        ) return@withLock false
        val staged = captureCandidate(id)
        // A raw-only attempt may still have an external writer. Open and stage it before offering discard.
        if (staged != candidate) return@withLock false
        staging.read(staged)
        if (captures.hasOutput(id)) checkCaptureBytes(candidate)
        true
    }

    private suspend fun <T> inspectCameraRecovery(action: suspend () -> T): T? = try {
        action()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        // Leave unverified or conflicted sources on disk and do not describe them as a verified image.
        null
    }

    suspend fun discardInterruptedCapture(candidate: ImportCandidate) {
        val actual = stageCapture(candidate.photoId)
        check(actual == candidate)
        rejectCapture(actual)
    }

    suspend fun readCaptureCopy(source: CaptureSource): CaptureCopy = captureLock.withLock {
        val bytes = readCaptureSource(source)
        CaptureCopy(copyCandidate(source.photoId, sha256(bytes)), bytes)
    }

    suspend fun previewCaptureCopy(copy: CaptureCopy): ImportPreview = storagePhase(StoragePhase.IMPORT_PREVIEW) {
        val existing = transactions.read { catalogPhoto(copy.candidate.photoId) }
        if (existing?.mimeType == PhotoMediaFormat.JPEG.mime || existing == null && isJpegSource(copy.bytes)) {
            previewJpeg(copy.candidate, copy.bytes, existing)
        } else {
            previewStaticImport(copy.candidate, copy.bytes, existing)
        }
    }

    suspend fun stageCaptureCopy(source: CaptureSource, expected: ImportCandidate): Unit = captureLock.withLock {
        require(expected == copyCandidate(source.photoId, expected.digest))
        // The approved bytes may already have survived a failed write or lost acknowledgement.
        if (transactions.read { head(expected.photoId.documentId)?.revisionId != null }) return@withLock
        if (expected in staging.candidates()) {
            staging.read(expected)
        } else {
            val bytes = readCaptureSource(source)
            require(sha256(bytes) == expected.digest)
            check(staging.receive(bytes.inputStream(), expected.photoId) == expected)
        }
    }

    private fun copyCandidate(sourceId: PhotoId, digest: String): ImportCandidate {
        val id = UUID.nameUUIDFromBytes("craftplan-camera-rescue:${sourceId.name}:$digest".toByteArray(Charsets.US_ASCII))
        return ImportCandidate(PhotoId(id.toString()), digest)
    }

    private fun readCaptureSource(source: CaptureSource): ByteArray = when (source) {
        is CaptureSource.Stage -> staging.read(source.candidate)
        is CaptureSource.Result -> staging.readResult(checkNotNull(staging.publication(source.photoId)).result)
        is CaptureSource.Camera -> {
            val bytes = captures.readOutput(source.photoId) { it.readNBytes(MAX_PHOTO_BYTES + 1) }
            if (bytes.size > MAX_PHOTO_BYTES) throw ImportValidationFailure(ImportRejection.PHOTO_SIZE_LIMIT)
            checkCaptureBytes(ImportCandidate(source.photoId, sha256(bytes)))
            bytes
        }
    }

    suspend fun discardCaptureSource(source: CaptureSource, digest: String) = captureLock.withLock {
        val id = source.photoId
        requireCaptureIdle(id)
        val candidate = ImportCandidate(id, digest)
        transactions.write {
            val hasPendingPublication = head(id.documentId)?.revisionId == null &&
                (staging.hasPublication(id) || catalog.exists(id.name))
            if (source is CaptureSource.Result || hasPendingPublication || isProtectedRecoveryMedia(id, digest) { existingRepository(it).verifyPublishedMedia() }) {
                throw ImportValidationFailure(ImportRejection.CAMERA_SOURCE_PROTECTED)
            }
            when (source) {
                is CaptureSource.Result -> error("A result belongs to an active publication")
                is CaptureSource.Camera -> captures.removeApprovedOutput(id, digest)
                is CaptureSource.Stage -> {
                    require(candidate == source.candidate)
                    if (candidate in staging.candidates()) staging.read(candidate)
                    staging.remove(candidate)
                }
            }
        }
    }

    suspend fun rejectCapture(candidate: ImportCandidate) = captureLock.withLock {
        finishCaptureRejection(candidate)
    }

    private suspend fun finishCaptureRejection(candidate: ImportCandidate) {
        val id = candidate.photoId
        requireCaptureIdle(id)
        transactions.write {
            if (staging.hasPublication(id) || head(id.documentId) != null || hasRevisions(id.documentId) || catalog.exists(id.name)) {
                throw ImportValidationFailure(ImportRejection.CAMERA_SOURCE_PROTECTED)
            }
            val recorded = staging.rejectedCapture(id)
            val current = captureCandidate(id)
            check(if (recorded == null) current == candidate else recorded == candidate && (current == null || current == candidate))
            if (current != null) staging.read(current)
            if (captures.hasOutput(id)) checkCaptureBytes(candidate)

            // Record the user's decision durably before removing either source. The writer
            // also excludes a concurrent first publication until the decision is visible.
            staging.recordCaptureRejection(candidate)
            captures.removeApprovedOutput(id, candidate.digest)
            staging.remove(candidate)
            staging.clearDraftFiles(id)
            staging.clearCaptureRejection(id)
        }
    }

    private fun requireCaptureIdle(id: PhotoId) {
        if (BuiltInCaptureWrites.contains(id)) throw ImportValidationFailure(ImportRejection.CAMERA_OUTPUT_WRITING)
    }

    private fun checkCaptureBytes(candidate: ImportCandidate) {
        if (!captures.matches(candidate.photoId, candidate.digest)) {
            throw ImportValidationFailure(ImportRejection.CAMERA_OUTPUT_CHANGED)
        }
    }

    private fun captureCandidate(id: PhotoId): ImportCandidate? {
        val candidates = staging.candidates().filter { it.photoId == id }
        check(candidates.size <= 1)
        return candidates.firstOrNull()
    }

    suspend fun hasConfirmationEvidence(id: PhotoId): Boolean = transactions.read {
        staging.hasPublication(id) || head(id.documentId) != null || hasRevisions(id.documentId) || catalog.exists(id.name)
    }

    suspend fun preview(
        candidate: ImportCandidate, newExternalImport: Boolean = false, timing: PhotoImportTiming? = null,
    ): ImportPreview = storagePhase(StoragePhase.IMPORT_PREVIEW) {
        val intent = staging.publication(candidate.photoId)
        val bytes = timing.measure(PhotoImportDiagnosticStage.PREVIEW_READ_VERIFY) {
            if (intent == null) staging.read(candidate) else staging.readResult(intent.result)
        }
        // Earlier versions could write the catalog before finishing the first revision.
        val existing = timing.measure(PhotoImportDiagnosticStage.CATALOG_LOOKUP) {
            transactions.read { catalogPhoto(candidate.photoId) }
        }
        if (intent != null) check(intent.source == candidate && (existing == null || existing == intent.result))
        timing.measure(PhotoImportDiagnosticStage.DECODE) {
            if (intent != null) {
                val result = intent.result
                previewJpeg(ImportCandidate(result.id, result.sha256), bytes, result).copy(
                    candidate = candidate, quality = requireNotNull(PhotoQuality.fromStoredName(result.quality)),
                )
            } else {
                val quality = if (existing != null) PhotoQuality.FULL else staging.quality(candidate.photoId)
                val photo = if (existing?.mimeType == PhotoMediaFormat.JPEG.mime ||
                    existing == null && (isJpegSource(bytes) || !newExternalImport && !captures.outputDefinitelyAbsent(candidate.photoId))
                ) previewJpeg(candidate, bytes, existing, verifyMalformedHeader = !newExternalImport)
                else previewStaticImport(candidate, bytes, existing)
                photo.copy(quality = quality)
            }
        }
    }

    suspend fun confirmPreview(
        preview: ImportPreview, confirmation: PhotoConfirmation, copySource: CaptureSource? = null,
        timing: PhotoImportTiming? = null,
    ): OpenDocument {
        require(confirmation.permits(preview.sourceDamaged))
        if (copySource != null) {
            require(confirmation != PhotoConfirmation.AUTOMATIC)
            stageCaptureCopy(copySource, preview.candidate)
        }
        return if (preview.quality == PhotoQuality.FULL) confirm(preview.candidate, preview.photo)
        else confirmReduced(preview.candidate, preview.photo, preview.quality, timing) { source, output ->
            encodeReducedPhoto(source, output, preview.photo, preview.quality)
        }
    }

    /** The writer and recovery discard paths share the capture lock. A quality change
     * may only win before a publication exists, when the verified full source is intact. */
    suspend fun confirmReduced(
        candidate: ImportCandidate, source: StoredPhoto, quality: PhotoQuality, timing: PhotoImportTiming? = null,
        encode: (File, File) -> StoredPhoto,
    ): OpenDocument {
        require(source.id == candidate.photoId && quality != PhotoQuality.FULL)
        val verified = captureLock.withLock {
            check(staging.rejectedCapture(candidate.photoId) == null)
            val id = candidate.photoId
            val recorded = staging.publication(id)
            if (recorded == null && transactions.read { head(id.documentId)?.revisionId != null }) {
                val opened = DocumentRepository.openConfirmed(transactions, id, ::existingRepository)
                check(!opened.recovered && opened.snapshot.photo.sourceSha256 == candidate.digest &&
                    opened.snapshot.photo.quality == quality.storedName)
                return@withLock opened
            }
            val publication = recorded ?: run {
                require(source.quality == PhotoQuality.FULL.storedName && source.sha256 == candidate.digest)
                val base = transactions.read {
                    if (transactions.isRetiredPhotoIdentity(id.documentId, source.mediaId)) throw DocumentConflict()
                    check(!catalog.exists(id.name) && !hasRevisions(id.documentId))
                    val existing = head(id.documentId)
                    check(existing == null)
                    UUID.randomUUID().toString()
                }
                check(captureCandidate(id) == candidate && staging.quality(id) == quality)
                if (captures.hasOutput(id)) checkCaptureBytes(candidate)
                val result = storagePhase(StoragePhase.IMPORT_PROCESS) {
                    timing.measure(PhotoImportDiagnosticStage.QUALITY_PROCESS) {
                        staging.prepareResult(candidate, encode)
                    }.also {
                        require(it.quality == quality.storedName && it.mediaId == source.mediaId &&
                            it.sourceExifOrientation == source.sourceExifOrientation)
                        val (width, height) = photoDimensions(source.width, source.height, source.storedOrientation)
                        require((it.width to it.height) == quality.dimensions(width, height))
                    }
                }
                PhotoPublication(candidate, result, base).also { staging.recordPublication(it) }
            }
            check(publication.source == candidate && publication.result.quality == quality.storedName &&
                publication.result.mediaId == source.mediaId &&
                (source == publication.result || (source.quality == PhotoQuality.FULL.storedName &&
                    source.sha256 == candidate.digest)))
            val metadata = SnapshotCodec.encode(publication.snapshot)
            require(metadata.size <= MAX_IMPORT_CATALOG_BYTES)
            transactions.write {
                if (transactions.isRetiredPhotoIdentity(id.documentId, publication.result.mediaId)) throw DocumentConflict()
                val existing = head(id.documentId)
                if (existing == null) {
                    if (hasRevisions(id.documentId) || catalog.exists(id.name)) throw DocumentConflict()
                    insertHead(DocumentHead(id.documentId, publication.storageGeneration, null, null))
                } else if (existing.storageGeneration != publication.storageGeneration) throw DocumentConflict()
                val row = catalog.find(id.name)
                if (row == null) {
                    if (existing?.revisionId != null || catalog.exists(id.name)) throw DocumentConflict()
                    catalog.insert(PhotoImportRow(id.name, metadata))
                } else if (!row.metadata.contentEquals(metadata)) throw DocumentConflict()
            }
            val document = repository(publication.result) { staging.readResult(publication.result) }
            val ack = document.save(publication.request)
            check(ack.operationId == publication.request.operationId && ack.editGeneration == 1L &&
                ack.version == DocumentVersion(publication.storageGeneration, publication.request.targetId))
            document.open().also {
                check(!it.recovered && it.version == ack.version && it.snapshot == publication.snapshot)
            }
        }
        return verified.also { finishVerifiedImport(it) }
    }

    suspend fun confirm(candidate: ImportCandidate, photo: StoredPhoto): OpenDocument {
        val verified = captureLock.withLock { confirmFull(candidate, photo) }
        return verified.also { finishVerifiedImport(it) }
    }

    private suspend fun confirmFull(candidate: ImportCandidate, photo: StoredPhoto): OpenDocument {
        require(photo.id == candidate.photoId && photo.sha256 == candidate.digest &&
            photo.quality == PhotoQuality.FULL.storedName)
        check(!staging.hasPublication(photo.id) && staging.quality(photo.id) == PhotoQuality.FULL)
        val metadata = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, photo))
        transactions.write {
            if (transactions.isRetiredPhotoIdentity(photo.id.documentId, photo.mediaId)) throw DocumentConflict()
            check(staging.rejectedCapture(candidate.photoId) == null)
            val existing = catalog.find(candidate.photoId.name)
            if (existing == null) {
                check(candidate in staging.candidates())
                catalog.insert(PhotoImportRow(candidate.photoId.name, metadata))
            } else check(existing.metadata.contentEquals(metadata))
        }
        val document = repository(photo) { staging.read(candidate) }
        val base = document.open().version
        if (base.revisionId == null) {
            // These IDs already survived staging/restart. Retry never invents another operation.
            document.save(DocumentSave(base, 1, DocumentSnapshot(emptyList(), true, photo),
                operationId = photo.id.name, targetId = photo.mediaId.toString()))
        }
        return document.open().also { verified ->
            check(!verified.recovered && verified.version.revisionId != null && verified.snapshot.photo == photo)
        }
    }

    suspend fun open(id: PhotoId): OpenDocument =
        DocumentRepository.openConfirmed(transactions, id, ::existingRepository,
            isTrashed = { isHiddenInTransaction(id) },
        ).also { finishVerifiedImport(it) }

    suspend fun recoverConfirmed(id: PhotoId): OpenDocument = captureLock.withLock {
        val recovered = DocumentRepository.openConfirmedMedia(transactions, id,
            isTrashed = { isHiddenInTransaction(id) },
            readMedia = ::readMatchingRecoveryMedia,
        )
        // Match the snapshot and media to the authoritative revision, but keep this session read-only.
        storagePhase(StoragePhase.DB_DIRECTORY_SYNC) { syncDirectory(directory) }
        recovered.copy(recovered = true, recoveredFromMedia = true)
    }

    private fun readMatchingRecoveryMedia(photo: StoredPhoto): ByteArray {
        val expected = ImportCandidate(photo.id, photo.sha256)
        if (photo.sourceSha256 != null) {
            val publication = storagePhase(StoragePhase.PHOTO_VERIFY) { staging.publication(photo.id) }
            if (publication?.result != photo) throw StorageFailure(StoragePhase.PHOTO_VERIFY, MissingConfirmedPhoto())
            return storagePhase(StoragePhase.PHOTO_VERIFY) { staging.readResult(photo) }
        }
        val sources = listOf(CaptureSource.Stage(expected), CaptureSource.Camera(photo.id))
        var failure: Exception = MissingConfirmedPhoto()
        var hardFailure: Exception? = null
        for (source in sources) {
            try {
                val bytes = readCaptureSource(source)
                if (bytes.size == photo.size && sha256(bytes) == photo.sha256) return bytes
                failure = ImportValidationFailure(ImportRejection.STAGED_INTEGRITY)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                when (error) {
                    is FileNotFoundException, is NoSuchFileException, is IllegalArgumentException -> failure = error
                    else -> if (hardFailure == null) hardFailure = error
                }
            }
        }
        hardFailure?.let { throw it }
        // This revision cannot be shown with these bytes. Let the normal validator try its predecessor.
        throw StorageFailure(StoragePhase.PHOTO_VERIFY, MissingConfirmedPhoto().apply { initCause(failure) })
    }

    private suspend fun finishVerifiedImport(verified: OpenDocument) {
        if (verified.recovered) return
        // A visible head can be the result of an earlier save with a lost directory ACK.
        // Re-establish this barrier before acknowledging it or removing either private source.
        storagePhase(StoragePhase.DB_DIRECTORY_SYNC) { syncDirectory(directory) }
        val photo = verified.snapshot.photo
        captureLock.withLock {
            try {
                val publication = staging.publication(photo.id)
                if (publication != null) {
                    if (publication.result != photo || publication.storageGeneration != verified.version.storageGeneration) return
                    val expected = SnapshotCodec.encode(publication.snapshot)
                    val matches = transactions.read {
                        val row = operation(publication.request.operationId)
                        row != null && row.documentId == photo.id.documentId &&
                            row.storageGeneration == publication.storageGeneration && row.previousRevisionId == null &&
                            row.revisionId == publication.request.targetId && row.editGeneration == 1L &&
                            row.snapshotDigest == sha256(expected) && row.snapshot.contentEquals(expected)
                    }
                    if (!matches) return
                    // Remove only source bytes belonging to the verified publication. Keep any conflicts.
                    captures.removeIfMatching(photo.id, publication.source.digest)
                    staging.removeVerifiedSource(publication.source)
                    staging.clearPublication(publication)
                } else if (photo.sourceSha256 == null) {
                    captures.removeIfMatching(photo.id, photo.sha256)
                    staging.removeVerifiedSource(ImportCandidate(photo.id, photo.sha256))
                }
                staging.clearDraftFiles(photo.id)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // A verified photo can open even if redundant inputs need later review or cleanup.
            }
        }
    }

    suspend fun save(request: DocumentSave): DocumentAck =
        existingRepository(request.snapshot.photo).save(request)

    /**
     * A rejected admission is not saved work. Native content errors also cover truncated
     * images. A failed header alone may reject a fresh external selection, not a sole
     * recovery source. The original outside the app is never changed.
     * Camera cleanup uses the existing durable rejection protocol after a completed result.
     */
    suspend fun rejectInvalidPreview(
        candidate: ImportCandidate, error: Exception,
        freshExternal: Boolean = false, completedCamera: Boolean = false,
    ): Boolean {
        require(!(freshExternal && completedCamera))
        val phase = error as? StorageFailure ?: return false
        if (phase.phase != StoragePhase.IMPORT_PREVIEW) return false
        val failure = phase.cause as? ImportValidationFailure ?: return false
        val contentDamage = (failure.reason == ImportRejection.JPEG_DECODE_MALFORMED &&
            failure.decoderConfirmedMalformed) ||
            (failure.reason == ImportRejection.JPEG_TRUNCATED && failure.decoderConfirmedIncomplete)
        val refusedExternal = freshExternal && (failure.reason == ImportRejection.JPEG_HEADER_INVALID ||
            failure.reason == ImportRejection.JPEG_SIGNATURE ||
            failure.reason == ImportRejection.UNSUPPORTED_PHOTO_FORMAT)
        if (!contentDamage && !refusedExternal) return false
        if (hasConfirmationEvidence(candidate.photoId)) return false
        if (completedCamera) {
            rejectCapture(candidate)
        } else {
            if (!canDiscardUnconfirmedImport(candidate)) return false
            discard(candidate)
        }
        return true
    }

    private suspend fun DocumentDao.mayDiscardStandaloneStage(id: PhotoId): Boolean =
        !staging.hasPublication(id) && head(id.documentId) == null && !hasRevisions(id.documentId) && !catalog.exists(id.name) &&
            captures.outputDefinitelyAbsent(id) && staging.rejectedCapture(id) == null

    /** A UI hint for an explicit rejection, not permission to delete without rechecking. */
    suspend fun canDiscardUnconfirmedImport(candidate: ImportCandidate): Boolean = captureLock.withLock {
        transactions.read {
            if (!mayDiscardStandaloneStage(candidate.photoId)) return@read false
            if (staging.candidates().filter { it.photoId == candidate.photoId }.singleOrNull() != candidate) {
                return@read false
            }
            staging.read(candidate)
            true
        }
    }

    suspend fun discard(candidate: ImportCandidate) = captureLock.withLock {
        val id = candidate.photoId
        transactions.write {
            // Recheck the evidence inside the write transaction even after a UI check.
            if (!mayDiscardStandaloneStage(id)) {
                throw ImportValidationFailure(ImportRejection.CAMERA_SOURCE_PROTECTED)
            }
            val current = captureCandidate(id)
            check(current == null || current == candidate)
            if (current != null) staging.read(current)
            // An absent stage is also valid when retrying after an uncertain directory ACK.
            staging.remove(candidate)
            staging.clearDraftFiles(id)
        }
    }

    /** Display derivative only. Never performs editor open/recovery or any write. */
    suspend fun loadOrganizationThumbnail(id: PhotoId): Bitmap? =
        loadOrganizationThumbnail(id, fromTrash = false)

    /** Isolated QA presentation, never an editor open or an authority for
     * purge. Keep its cache separate from the active-gallery derivative. */
    suspend fun loadOrganizationTrashThumbnail(id: PhotoId): Bitmap? =
        loadOrganizationThumbnail(id, fromTrash = true)

    private suspend fun loadOrganizationThumbnail(id: PhotoId, fromTrash: Boolean): Bitmap? {
        val photo = transactions.read {
            if (isHiddenInTransaction(id) != fromTrash ||
                fromTrash && head(id.documentId)?.revisionId == null) null else catalogPhoto(id)
        } ?: return null
        val file = File(directory, photo.mediaFileName())
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) ||
            file.length() != photo.size.toLong()) return null
        val bytes = file.inputStream().use { it.readNBytes(photo.size + 1) }
        if (bytes.size != photo.size || sha256(bytes) != photo.sha256) return null
        return decodeOrganizationThumbnail(bytes, photo)
    }

    private suspend fun isHiddenInTransaction(id: PhotoId): Boolean =
        photoTrash?.isTrashed(id.documentId) == true || organization?.hidesPhotoInTransaction(id) == true

    private suspend fun catalogPhoto(id: PhotoId): StoredPhoto? =
        catalog.find(id.name)?.let {
            val snapshot = SnapshotCodec.decode(it.metadata)
            check(snapshot.photo.id == id && snapshot.dimensions.isEmpty())
            snapshot.photo
        }

    private fun existingRepository(photo: StoredPhoto): DocumentRepository =
        repository(photo) { error("Confirmed photos are reopened from their private final file") }

}
