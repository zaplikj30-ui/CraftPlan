package cz.craftplan.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import java.util.UUID

/** Durable record for the candidate restore path. It records planned names,
 * not authorization to unlink: a recovery caller must prove ownership again
 * under the database writer lock and preserve uncertain results.
 * Keep the backup scratch lease through all reads/writes. */
internal class PortableBackupRestoreJournal(
    private val scratch: File,
    private val syncDirectory: (File) -> Unit,
) {
    internal data class Media(val canonicalName: String, val size: Int)
    internal data class Attempt(val id: UUID, val media: List<Media>)

    /** Caller holds the Room writer lock and has positively established that
     * each destination is absent. This must succeed before the first rename. */
    fun reserve(attempt: Attempt) {
        validate(attempt)
        val journal = path()
        if (!Files.notExists(journal, NOFOLLOW_LINKS)) throw IOException("Unresolved restore journal")
        val body = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeInt(MAGIC)
                out.writeLong(attempt.id.mostSignificantBits)
                out.writeLong(attempt.id.leastSignificantBits)
                out.writeInt(attempt.media.size)
                for ((name, size) in attempt.media) {
                    out.writeUTF(name)
                    out.writeInt(size)
                }
            }
        }.toByteArray()
        if (body.size > MAX_RECORD_BYTES - DIGEST_BYTES) throw IOException("Restore journal size limit")
        val temp = Files.createTempFile(scratch.toPath(), ".publication-record-", ".tmp")
        try {
            FileOutputStream(temp.toFile()).use { out ->
                out.write(body)
                out.write(digest(body))
                out.fd.sync()
            }
            Files.move(temp, journal, ATOMIC_MOVE)
            syncDirectory(scratch)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** Null denotes verified absence only. A damaged or unreadable file
     * blocks recovery; it is never evidence that a path may be removed. */
    fun read(): Attempt? {
        val journal = path()
        if (Files.notExists(journal, NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(journal, NOFOLLOW_LINKS)) throw IOException("Invalid restore journal file")
        val raw = Files.newInputStream(journal, READ, NOFOLLOW_LINKS).use { it.readNBytes(MAX_RECORD_BYTES + 1) }
        if (raw.size !in (24 + DIGEST_BYTES)..MAX_RECORD_BYTES) throw IOException("Restore journal length")
        val body = raw.copyOfRange(0, raw.size - DIGEST_BYTES)
        if (!MessageDigest.isEqual(digest(body), raw.copyOfRange(body.size, raw.size))) throw IOException("Restore journal digest")
        return DataInputStream(ByteArrayInputStream(body)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("Restore journal version")
            val id = UUID(input.readLong(), input.readLong())
            val count = input.readInt()
            if (count !in 0..MAX_BACKUP_DOCUMENTS) throw IOException("Restore journal entry limit")
            val entries = List(count) { Media(input.readUTF(), input.readInt()) }
            if (input.read() != -1) throw IOException("Unexpected restore journal data")
            Attempt(id, entries).also(::validate)
        }
    }

    /** Only after database commit or successful recovery and filesystem sync.
     * If there is a competing or uncertain record, leave it intact. */
    fun finish(expected: Attempt) {
        if (read() != expected) throw IOException("Restore journal no longer matches")
        Files.delete(path())
        syncDirectory(scratch)
    }

    private fun path() = scratch.toPath().also {
        if (!Files.isDirectory(it, NOFOLLOW_LINKS)) throw IOException("Invalid restore journal directory")
    }.resolve(FILE)

    private fun validate(attempt: Attempt) {
        val entries = attempt.media
        if (entries.size > MAX_BACKUP_DOCUMENTS ||
            entries.any { !NAME.matches(it.canonicalName) || it.size !in 1..MAX_PHOTO_BYTES } ||
            entries.map { it.canonicalName }.toSet().size != entries.size) {
            throw IOException("Invalid restore journal entries")
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    companion object {
        internal const val FILE = ".restore-publication-v1"
        private const val MAGIC = 0x43505231
        private const val DIGEST_BYTES = 32
        private const val MAX_RECORD_BYTES = 256 * 1024
        private val NAME = Regex(
            """photo-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-[0-9a-f]{64}\.(jpg|png|heic)""",
        )
    }
}
