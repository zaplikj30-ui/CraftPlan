package cz.craftplan.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FileInputStream
import kotlinx.coroutines.CancellationException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.UUID

internal data class ImportCandidate(val photoId: PhotoId, val digest: String) {
    init {
        require(photoId != PhotoId.SYNTHETIC_WORKBENCH)
        require(digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' })
    }

    val fileName: String get() = "import-${photoId.name}-$digest.ready"
}

/** Immutable once published. The derived bytes are kept for retry without another encode. */
internal data class PhotoPublication(
    val source: ImportCandidate,
    val result: StoredPhoto,
    val storageGeneration: String,
) {
    init {
        require(source.photoId == result.id && source.digest == result.sourceSha256)
        require(UUID.fromString(storageGeneration).toString() == storageGeneration)
    }

    val snapshot get() = DocumentSnapshot(emptyList(), true, result)
    val request get() = DocumentSave(DocumentVersion(storageGeneration, null), 1, snapshot,
        operationId = source.photoId.name, targetId = result.mediaId.toString())
}

internal class ImportStaging(
    private val directory: File,
    private val syncDirectory: (File) -> Unit,
    private val rename: (File, File) -> Unit,
) {
    @Synchronized
    fun receive(
        input: InputStream,
        photoId: PhotoId = PhotoId(UUID.randomUUID().toString()),
        timing: PhotoImportTiming? = null,
        recoverCompletedExternalReceive: Boolean = false,
        beforePublish: (ImportCandidate) -> Unit = {},
    ): ImportCandidate {
        val tmp = Files.createTempFile(directory.toPath(), ".import-", ".part").toFile()
        var proof: File? = null
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0
            val candidate = FileOutputStream(tmp).use { output ->
                timing.measure(PhotoImportDiagnosticStage.STAGE_STREAM) {
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        check(count > 0) { "Photo stream stopped making progress" }
                        size += count
                        if (size > MAX_PHOTO_BYTES) throw ImportValidationFailure(ImportRejection.PHOTO_SIZE_LIMIT)
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
                val candidate = ImportCandidate(
                    photoId, digest.digest().joinToString("") { "%02x".format(it) },
                )
                if (recoverCompletedExternalReceive && size > 0) {
                    // Record EOF first. Recovery will only promote those exact bytes after
                    // validating the length and digest and redoing the file barrier.
                    val record = completedReceiveFile(candidate)
                    check(Files.notExists(record.toPath(), LinkOption.NOFOLLOW_LINKS))
                    proof = record
                    writeSmallFile(record, "${tmp.name}:$size".toByteArray(Charsets.US_ASCII))
                }
                timing.measure(PhotoImportDiagnosticStage.STAGE_FILE_SYNC) { output.fd.sync() }
                candidate
            }
            timing.measure(PhotoImportDiagnosticStage.STAGE_VERIFY) { verifyOnDisk(tmp, candidate) }
            beforePublish(candidate)
            val ready = File(directory, candidate.fileName)
            check(Files.notExists(ready.toPath(), LinkOption.NOFOLLOW_LINKS))
            timing.measure(PhotoImportDiagnosticStage.STAGE_RENAME) { rename(tmp, ready) }
            timing.measure(PhotoImportDiagnosticStage.STAGE_DIRECTORY_SYNC) { syncDirectory(directory) }
            proof?.let(::removeCompletedReceiveProof)
            return candidate
        } finally {
            // Once EOF is recorded, an I/O failure must not discard the only complete source.
            if (proof?.let { !Files.notExists(it.toPath(), LinkOption.NOFOLLOW_LINKS) } != true) tmp.delete()
        }
    }

    private fun completedReceiveFile(candidate: ImportCandidate) =
        File(directory, candidate.fileName.removeSuffix(".ready") + ".complete")

    private fun parseCompletedReceive(name: String): ImportCandidate? =
        if (name.endsWith(".complete")) parseCandidate(name.removeSuffix(".complete") + ".ready") else null

    fun hasCompletedExternalReceive(id: PhotoId): Boolean =
        checkNotNull(directory.list()).any { parseCompletedReceive(it)?.photoId == id }

    @Synchronized
    fun recoverCompletedExternalReceives() {
        for (name in checkNotNull(directory.list())) {
            val candidate = parseCompletedReceive(name) ?: continue
            val proof = File(directory, name)
            try {
                val parts = readSmallFile(proof, 128).toString(Charsets.US_ASCII).split(':')
                require(parts.size == 2 && parts[0].matches(Regex("[.]import-[0-9]+[.]part")))
                val size = requireNotNull(parts[1].toIntOrNull())
                require(size in 1..MAX_PHOTO_BYTES)
                val part = File(directory, parts[0])
                val ready = File(directory, candidate.fileName)
                if (Files.notExists(ready.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    verifyOnDisk(part, candidate, size)
                    FileInputStream(part).use { it.fd.sync() }
                    rename(part, ready)
                } else {
                    // The prior rename may already have completed. Never replace a ready file
                    // or discard a second source whose existence we didn't expect.
                    check(Files.notExists(part.toPath(), LinkOption.NOFOLLOW_LINKS))
                    verifyOnDisk(ready, candidate, size)
                    FileInputStream(ready).use { it.fd.sync() }
                }
                syncDirectory(directory)
                removeCompletedReceiveProof(proof)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Incomplete, conflicting or unreadable records are not presented or deleted.
            }
        }
    }

    private fun removeCompletedReceiveProof(proof: File) {
        // If deletion is lost, the already-verified ready file can resolve the marker again.
        try { Files.deleteIfExists(proof.toPath()) } catch (_: java.io.IOException) { }
        catch (_: SecurityException) { }
    }

    // Source candidates are the only files enumerated by candidates(). The derivative is
    // private to its publication and can never be mistaken for a conflicting source.
    private fun resultFile(id: PhotoId) = File(directory, "import-result-${id.name}.jpg")
    private fun publicationFile(id: PhotoId) = File(directory, "import-publication-${id.name}.ready")
    private fun qualityFile(id: PhotoId) = File(directory, "import-quality-${id.name}")

    fun publicationIds(): List<PhotoId> = checkNotNull(directory.list()).mapNotNull { name ->
        val prefix = "import-publication-"
        val suffix = ".ready"
        if (!name.startsWith(prefix) || !name.endsWith(suffix)) return@mapNotNull null
        val id = runCatching { PhotoId(name.removePrefix(prefix).removeSuffix(suffix)) }.getOrNull()
        id?.takeUnless { it == PhotoId.SYNTHETIC_WORKBENCH }
    }

    fun hasPublication(id: PhotoId): Boolean =
        !Files.notExists(publicationFile(id).toPath(), LinkOption.NOFOLLOW_LINKS)

    fun publication(id: PhotoId): PhotoPublication? {
        if (!hasPublication(id)) return null
        val record = readSmallFile(publicationFile(id), MAX_PUBLICATION_BYTES + 64)
        require(record.size > 64)
        val body = record.copyOfRange(64, record.size)
        require(record.copyOfRange(0, 64).toString(Charsets.US_ASCII) == sha256(body))
        return DataInputStream(ByteArrayInputStream(body)).use { input ->
            require(input.readInt() == 1)
            val source = ImportCandidate(id, input.readUTF())
            val generation = input.readUTF()
            val snapshot = SnapshotCodec.decode(input.readAllBytes())
            require(snapshot.dimensions.isEmpty() && snapshot.showNotes)
            PhotoPublication(source, snapshot.photo, generation)
        }.also { syncDirectory(directory) }
    }

    fun recordPublication(publication: PhotoPublication) {
        val id = publication.source.photoId
        check(!hasPublication(id))
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeInt(1)
            it.writeUTF(publication.source.digest)
            it.writeUTF(publication.storageGeneration)
            it.write(SnapshotCodec.encode(publication.snapshot))
        }
        val body = bytes.toByteArray()
        require(body.size <= MAX_PUBLICATION_BYTES)
        writeSmallFile(publicationFile(id), sha256(body).toByteArray(Charsets.US_ASCII) + body)
    }

    fun prepareResult(source: ImportCandidate, encode: (File, File) -> StoredPhoto): StoredPhoto {
        check(!hasPublication(source.photoId))
        val sourceFile = File(directory, source.fileName)
        verifyOnDisk(sourceFile, source)
        syncDirectory(directory)
        val tmp = freshScratch(resultFile(source.photoId))
        try {
            val result = encode(sourceFile, tmp)
            require(result.id == source.photoId && result.sourceSha256 == source.digest)
            FileOutputStream(tmp, true).use { it.fd.sync() }
            verifyOnDisk(tmp, ImportCandidate(result.id, result.sha256), result.size)
            rename(tmp, resultFile(result.id))
            syncDirectory(directory)
            return result
        } finally {
            tmp.delete()
        }
    }

    fun verifyResult(result: StoredPhoto) {
        verifyOnDisk(resultFile(result.id), ImportCandidate(result.id, result.sha256), result.size)
        syncDirectory(directory)
    }

    fun readResult(result: StoredPhoto): ByteArray =
        readVerified(resultFile(result.id), ImportCandidate(result.id, result.sha256)).also {
            require(it.size == result.size)
            syncDirectory(directory)
        }

    fun clearPublication(publication: PhotoPublication) {
        val id = publication.source.photoId
        check(this.publication(id) == publication)
        val result = resultFile(id)
        if (!Files.notExists(result.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            verifyOnDisk(result, ImportCandidate(id, publication.result.sha256), publication.result.size)
            Files.delete(result.toPath())
        }
        syncDirectory(directory)
        Files.deleteIfExists(publicationFile(id).toPath())
        syncDirectory(directory)
    }

    fun quality(id: PhotoId): PhotoQuality {
        val file = qualityFile(id)
        if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return PhotoQuality.FULL
        val record = readSmallFile(file, 128).toString(Charsets.US_ASCII)
        val (identity, value, digest) = record.split(':').also { require(it.size == 3) }
        require(identity == id.name && digest == sha256("$identity:$value".toByteArray(Charsets.US_ASCII)))
        return requireNotNull(PhotoQuality.fromStoredName(value)).also { syncDirectory(directory) }
    }

    fun recordQuality(id: PhotoId, quality: PhotoQuality) {
        check(!hasPublication(id))
        val content = "${id.name}:${quality.storedName}"
        val digest = sha256(content.toByteArray(Charsets.US_ASCII))
        writeSmallFile(qualityFile(id), "$content:$digest".toByteArray(Charsets.US_ASCII))
    }

    fun clearDraftFiles(id: PhotoId) {
        check(!hasPublication(id))
        // An outcome file without a published intent is scratch owned only by this draft.
        Files.deleteIfExists(resultFile(id).toPath())
        Files.deleteIfExists(qualityFile(id).toPath())
        for (file in listOf(resultFile(id), qualityFile(id), publicationFile(id))) {
            Files.deleteIfExists(scratch(file).toPath())
        }
        syncDirectory(directory)
    }

    private fun readSmallFile(file: File, maximum: Int): ByteArray {
        require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        return file.inputStream().use { it.readNBytes(maximum + 1) }.also { require(it.size in 1..maximum) }
    }

    private fun scratch(file: File) = File(directory, ".${file.name}.part")

    private fun freshScratch(file: File): File = scratch(file).also {
        // Scratch files are only touched by the serialized owner of this attempt.
        Files.deleteIfExists(it.toPath())
        Files.createFile(it.toPath())
    }

    private fun writeSmallFile(file: File, bytes: ByteArray) {
        val temp = freshScratch(file)
        try {
            FileOutputStream(temp).use {
                it.write(bytes)
                it.fd.sync()
            }
            rename(temp, file)
            syncDirectory(directory)
        } finally {
            temp.delete()
        }
    }

    private companion object {
        const val MAX_PUBLICATION_BYTES = 64 * 1024
    }

    private fun rejectionFile(id: PhotoId) = File(directory, ".camera-rejected-${id.name}")

    fun rejectedCapture(id: PhotoId): ImportCandidate? {
        val path = rejectionFile(id).toPath()
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        val digest = Files.newInputStream(path).use { it.readNBytes(65).toString(Charsets.US_ASCII) }
        return ImportCandidate(id, digest)
    }

    fun rejectedCaptureIds(): List<PhotoId> =
        checkNotNull(directory.list()).mapNotNull { name ->
            val prefix = ".camera-rejected-"
            if (!name.startsWith(prefix)) return@mapNotNull null
            val id = runCatching { PhotoId(name.removePrefix(prefix)) }.getOrNull()
            id?.takeUnless { it == PhotoId.SYNTHETIC_WORKBENCH }
        }

    fun recordCaptureRejection(candidate: ImportCandidate) {
        val existing = rejectedCapture(candidate.photoId)
        if (existing == null) {
            val temp = Files.createTempFile(directory.toPath(), ".camera-reject-", ".tmp").toFile()
            try {
                FileOutputStream(temp).use {
                    it.write(candidate.digest.toByteArray(Charsets.US_ASCII))
                    it.fd.sync()
                }
                rename(temp, rejectionFile(candidate.photoId))
            } finally {
                temp.delete()
            }
        } else check(existing == candidate)
        syncDirectory(directory)
    }

    fun clearCaptureRejection(id: PhotoId) {
        Files.deleteIfExists(rejectionFile(id).toPath())
        syncDirectory(directory)
    }

    fun candidates(): List<ImportCandidate> =
        checkNotNull(directory.list()).mapNotNull(::parseCandidate).sortedBy { it.fileName }

    fun read(candidate: ImportCandidate): ByteArray =
        readVerified(File(directory, candidate.fileName), candidate).also { syncDirectory(directory) }

    fun removeVerifiedSource(candidate: ImportCandidate) {
        val file = File(directory, candidate.fileName)
        if (!Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) verifyOnDisk(file, candidate)
        remove(candidate)
    }

    fun remove(candidate: ImportCandidate) {
        Files.deleteIfExists(File(directory, candidate.fileName).toPath())
        syncDirectory(directory)
    }

    private fun verifyOnDisk(file: File, candidate: ImportCandidate, expectedSize: Int? = null) {
        require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var size = 0
        file.inputStream().use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                if (size > MAX_PHOTO_BYTES) throw ImportValidationFailure(ImportRejection.PHOTO_SIZE_LIMIT)
                digest.update(buffer, 0, count)
            }
        }
        if (size == 0) throw ImportValidationFailure(ImportRejection.JPEG_DECODE_FAILED)
        if ((expectedSize != null && size != expectedSize) ||
            digest.digest().joinToString("") { "%02x".format(it) } != candidate.digest
        ) throw ImportValidationFailure(ImportRejection.STAGED_INTEGRITY)
    }

    private fun readVerified(file: File, candidate: ImportCandidate): ByteArray {
        require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        val bytes = file.inputStream().use { it.readNBytes(MAX_PHOTO_BYTES + 1) }
        if (bytes.size > MAX_PHOTO_BYTES) throw ImportValidationFailure(ImportRejection.PHOTO_SIZE_LIMIT)
        if (sha256(bytes) != candidate.digest) throw ImportValidationFailure(ImportRejection.STAGED_INTEGRITY)
        if (bytes.isEmpty()) throw ImportValidationFailure(ImportRejection.JPEG_DECODE_FAILED)
        return bytes
    }

    private fun parseCandidate(name: String): ImportCandidate? {
        if (!name.startsWith("import-") || !name.endsWith(".ready") || name.length != 114) return null
        return try {
            ImportCandidate(PhotoId(name.substring(7, 43)), name.substring(44, 108))
                .takeIf { it.fileName == name }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
