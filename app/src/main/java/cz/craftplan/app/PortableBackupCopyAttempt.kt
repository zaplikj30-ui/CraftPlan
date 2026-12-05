package cz.craftplan.app

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

/** Neither the provider URI nor an instruction to replay is persisted. */
internal data class BackupCopyAttempt(val id: UUID, val archiveSha256: String) {
    init { require(archiveSha256.length == 64 && archiveSha256.all { it in "0123456789abcdef" }) }
}

internal data class BackupCopyAttemptStatus(
    val attempt: BackupCopyAttempt,
    val receipt: BackupCopyReceipt?,
)

internal class BackupCopyAttemptNeedsReview : IOException("Previous copy confirmation needs review")

/** One local confirmation slot, owned by the process-wide backup startup gate.
 * The file is not an archive, cannot authorize a replay, and never names media. */
internal class PortableBackupCopyAttempt(
    directory: File,
    private val syncDirectory: (File) -> Unit,
) {
    private val file = File(directory, "backup-copy-confirmation-v1")
    private val temporary = File(directory, "backup-copy-confirmation-v1.write")

    fun read(): BackupCopyAttempt? {
        val path = file.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) != ENCODED_BYTES) {
            throw BackupCopyAttemptNeedsReview()
        }
        val text = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(ENCODED_BYTES.toInt() + 1) }
            .toString(Charsets.US_ASCII)
        if (text.length.toLong() != ENCODED_BYTES || text[36] != '\n' || text[101] != '\n' ||
            text.last() != '\n' || sha256(text.substring(0, 102).toByteArray(Charsets.US_ASCII)) != text.substring(102, 166)) {
            throw BackupCopyAttemptNeedsReview()
        }
        val id = text.substring(0, 36)
        return try {
            BackupCopyAttempt(UUID.fromString(id).also { require(it.toString() == id) }, text.substring(37, 101))
        } catch (_: IllegalArgumentException) {
            throw BackupCopyAttemptNeedsReview()
        }
    }

    fun persist(attempt: BackupCopyAttempt) {
        if (read() != null) throw BackupCopyAttemptNeedsReview()
        // Leftover .write is from a process which could not reach publication.
        // Unlink that exact private stage; never follow a link when opening it.
        Files.deleteIfExists(temporary.toPath())
        Files.createFile(temporary.toPath())
        try {
            FileOutputStream(temporary).use { out ->
                val body = "${attempt.id}\n${attempt.archiveSha256}\n".toByteArray(Charsets.US_ASCII)
                out.write(body)
                out.write("${sha256(body)}\n".toByteArray(Charsets.US_ASCII))
                out.fd.sync()
            }
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE)
            syncDirectory(checkNotNull(file.parentFile))
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }
    }

    suspend fun status(findReceipt: suspend (UUID) -> BackupCopyReceipt?): BackupCopyAttemptStatus? {
        val attempt = read() ?: return null
        val receipt = findReceipt(attempt.id)
        if (receipt != null && (receipt.operationId != attempt.id.toString() ||
                receipt.archiveSha256 != attempt.archiveSha256)) throw BackupCopyAttemptNeedsReview()
        return BackupCopyAttemptStatus(attempt, receipt)
    }

    fun acknowledge(expected: BackupCopyAttempt) {
        if (read() != expected) throw BackupCopyAttemptNeedsReview()
        Files.delete(file.toPath())
        syncDirectory(checkNotNull(file.parentFile))
    }

    private companion object { const val ENCODED_BYTES = 167L }
}
