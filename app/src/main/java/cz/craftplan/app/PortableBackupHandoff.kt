package cz.craftplan.app

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class BackupHandoffUnverified : IOException("The new copy could not be verified")

internal data class BackupHandoffReceipt(val bytes: Long, val sha256: String)

/** Only for a NEW destination selected using Android CreateDocument. No append,
 * update, rename, delete, sharing, or claim about the provider's cloud upload.
 * The verified private source belongs to the caller and is not modified here. */
internal suspend fun saveAndReadBackPortableBackup(
    privateStage: File,
    openNewDestination: () -> OutputStream,
    reopenDestination: () -> InputStream,
): BackupHandoffReceipt = copyAndReadBackPortableBackup(privateStage, MAX_BACKUP_FILE_BYTES,
    openNewDestination, reopenDestination)

internal suspend fun saveAndReadBackZip64Candidate(
    privateStage: File, openNewDestination: () -> OutputStream, reopenDestination: () -> InputStream,
): BackupHandoffReceipt = copyAndReadBackPortableBackup(privateStage, PortableBackupArchivePolicy.ZIP64_CANDIDATE.maxBytes,
    openNewDestination, reopenDestination)

private suspend fun copyAndReadBackPortableBackup(
    privateStage: File, maxBytes: Long, openNewDestination: () -> OutputStream, reopenDestination: () -> InputStream,
): BackupHandoffReceipt {
    val context = currentCoroutineContext()
    val expectedLength = privateStage.length()
    require(privateStage.isFile && expectedLength in 22..maxBytes)
    val digest = MessageDigest.getInstance("SHA-256")
    privateStage.inputStream().use { source ->
        val buffer = ByteArray(64 * 1024)
        context.ensureActive()
        openNewDestination().use { target ->
            var remaining = expectedLength
            while (remaining > 0) {
                context.ensureActive()
                val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 1) throw BackupHandoffUnverified()
                target.write(buffer, 0, count)
                digest.update(buffer, 0, count)
                remaining -= count
            }
            if (source.read() != -1) throw BackupHandoffUnverified()
            target.flush()
        }
    }

    val expected = digest.digest()
    val actual = MessageDigest.getInstance("SHA-256")
    context.ensureActive()
    DigestInputStream(reopenDestination(), actual).use { readBack ->
        val buffer = ByteArray(64 * 1024)
        var remaining = expectedLength
        while (remaining > 0) {
            context.ensureActive()
            val n = readBack.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 1) throw BackupHandoffUnverified()
            remaining -= n
        }
        // Check at most one excess byte, not an unbounded stream from a provider.
        if (readBack.read() != -1) throw BackupHandoffUnverified()
    }
    context.ensureActive()
    if (!MessageDigest.isEqual(expected, actual.digest())) throw BackupHandoffUnverified()
    return BackupHandoffReceipt(expectedLength, expected.joinToString("") { "%02x".format(it) })
}
