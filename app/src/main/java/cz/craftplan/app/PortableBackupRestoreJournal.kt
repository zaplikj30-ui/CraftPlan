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
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID

/** Durable record for the candidate restore path. It records planned names,
 * not authorization to unlink: a recovery caller must prove ownership again
 * under the database writer lock and preserve uncertain results.
 * Keep the backup scratch lease through all reads/writes. */
internal class PortableBackupRestoreJournal(
    private val scratch: File,
    private val syncDirectory: (File) -> Unit,
    private val mode: Mode = Mode.RESTORE,
) {
    internal enum class Mode(
        val fileName: String, val magic: Int, val maxEntries: Int, val maxRecordBytes: Int,
    ) {
        // Per-entry size is bounded by the fixed media name, file-key ASCII
        // validation and numeric fields. Keep the existing on-disk encoding.
        RESTORE(FILE, 0x43505232, MAX_ZIP64_DOCUMENTS, 6 * 1024 * 1024),
        COPY(".copy-publication-v1", 0x43504331, MAX_BACKUP_DOCUMENTS, 448 * 1024),
    }

    internal data class Media(val canonicalName: String, val size: Int, val fileKey: String) {
        val documentId: String get() = canonicalName.substring(6, 42)
        val sha256: String get() = canonicalName.substring(43, 107)
    }
    internal data class Attempt(val id: UUID, val media: List<Media>)

    /** Caller holds the Room writer lock and has positively established that
     * each destination is absent. This must succeed before the first rename. */
    fun reserve(attempt: Attempt) {
        validate(attempt)
        val journal = path()
        if (!Files.notExists(journal, NOFOLLOW_LINKS)) throw IOException("Unresolved restore journal")
        val body = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeInt(mode.magic)
                out.writeLong(attempt.id.mostSignificantBits)
                out.writeLong(attempt.id.leastSignificantBits)
                out.writeInt(attempt.media.size)
                for (entry in attempt.media) {
                    val (name, size) = entry
                    out.writeUTF(name)
                    out.writeInt(size)
                    out.writeUTF(entry.fileKey)
                }
            }
        }.toByteArray()
        if (body.size > mode.maxRecordBytes - DIGEST_BYTES) throw IOException("Restore journal size limit")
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
        val raw = Files.newInputStream(journal, READ, NOFOLLOW_LINKS).use { it.readNBytes(mode.maxRecordBytes + 1) }
        if (raw.size !in (24 + DIGEST_BYTES)..mode.maxRecordBytes) throw IOException("Restore journal length")
        val body = raw.copyOfRange(0, raw.size - DIGEST_BYTES)
        if (!MessageDigest.isEqual(digest(body), raw.copyOfRange(body.size, raw.size))) throw IOException("Restore journal digest")
        return DataInputStream(ByteArrayInputStream(body)).use { input ->
            if (input.readInt() != mode.magic) throw IOException("Restore journal version")
            val id = UUID(input.readLong(), input.readLong())
            val count = input.readInt()
            if (count !in 0..mode.maxEntries) throw IOException("Restore journal entry limit")
            val entries = List(count) { Media(input.readUTF(), input.readInt(), input.readUTF()) }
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

    /** Under the same Room writer lock used for publishing, and only for a
     * verified empty workspace or explicit proof that none of the copy targets
     * are claimed. Validate *all* present names before unlinking.
     * An absent file allows idempotent retry after an interrupted cleanup. */
    fun discardUncommitted(expected: Attempt, destination: File) {
        if (read() != expected) throw IOException("Restore journal no longer matches")
        if (!Files.isDirectory(destination.toPath(), NOFOLLOW_LINKS)) throw IOException("Invalid media directory")
        val verified = expected.media.mapNotNull { media ->
            val file = File(destination, media.canonicalName)
            if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) null
            else {
                if (!matches(file, media, requireFileKey = true)) throw IOException("Uncertain restored media identity")
                file
            }
        }
        verified.forEach { Files.delete(it.toPath()) }
        syncDirectory(destination)
        finish(expected)
    }

    /** Used as evidence, never as the database ownership decision. */
    fun matches(file: File, entry: Media, requireFileKey: Boolean): Boolean {
        val path = file.toPath()
        val before = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!before.isRegularFile || before.size() != entry.size.toLong()) return false
        if (requireFileKey && before.fileKey()?.toString() != entry.fileKey) return false
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(path, READ, NOFOLLOW_LINKS), digest).use { input ->
            val buffer = ByteArray(64 * 1024)
            var remaining = entry.size
            while (remaining > 0) {
                val n = input.read(buffer, 0, minOf(remaining, buffer.size))
                if (n <= 0) return false
                remaining -= n
            }
            if (input.read() != -1) return false
        }
        val after = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        return after.isRegularFile && before.fileKey() == after.fileKey() &&
            after.size() == before.size() && after.lastModifiedTime() == before.lastModifiedTime() &&
            digest.digest().joinToString("") { "%02x".format(it) } == entry.sha256
    }

    private fun path() = scratch.toPath().also {
        if (!Files.isDirectory(it, NOFOLLOW_LINKS)) throw IOException("Invalid restore journal directory")
    }.resolve(mode.fileName)

    private fun validate(attempt: Attempt) {
        val entries = attempt.media
        if (entries.size > mode.maxEntries ||
            entries.any { !NAME.matches(it.canonicalName) || it.size !in 1..MAX_PHOTO_BYTES ||
                it.fileKey.length !in 1..96 || it.fileKey.any { char -> char !in ' '..'~' } } ||
            entries.map { it.canonicalName }.toSet().size != entries.size) {
            throw IOException("Invalid restore journal entries")
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    companion object {
        internal const val FILE = ".restore-publication-v1"
        private const val DIGEST_BYTES = 32
        /** Presence alone blocks a read-only Trash preview: never acquire
         * a scratch lease or try to repair an unknown publication here. */
        fun definitelyAbsentForTrashPreview(scratch: File): Boolean {
            val root = scratch.toPath()
            if (Files.notExists(root, NOFOLLOW_LINKS)) return true
            return Files.isDirectory(root, NOFOLLOW_LINKS) && Mode.entries.all {
                Files.notExists(root.resolve(it.fileName), NOFOLLOW_LINKS)
            }
        }

        fun mediaForStage(name: String, size: Int, stage: File): Media {
            val attributes = Files.readAttributes(stage.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isRegularFile || attributes.size() != size.toLong()) throw IOException("Invalid restore media stage")
            val fileKey = attributes.fileKey()?.toString() ?: throw IOException("Restore media file identity unavailable")
            return Media(name, size, fileKey)
        }

        private val NAME = Regex(
            """photo-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-[0-9a-f]{64}\.(jpg|png|heic)""",
        )
    }
}
