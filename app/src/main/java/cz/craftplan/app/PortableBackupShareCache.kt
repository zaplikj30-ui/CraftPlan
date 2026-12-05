package cz.craftplan.app

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A chooser or URI grant does not establish when the recipient has finished
 * reading. Never prune published URI copies ourselves: deny new copies rather
 * than revoke an earlier handoff. Android may independently clear its cache.
 */
internal class BackupShareCacheLimit : IOException("Verified backup share cache limit")

internal class PortableBackupShareCache(
    private val cacheDirectory: File,
    private val availableBytes: (File) -> Long,
    private val cacheMaxBytes: Long = MAX_BACKUP_FILE_BYTES,
    private val cacheMaxCopies: Int = 8,
    private val freeSpaceReserve: Long = 16L * 1024 * 1024,
) {
    /** [publish] builds a URI/chooser but must not launch it or grant permission.
     * Once it returns, the copy must stay readable after this lease closes. */
    suspend fun <T> verifiedCopy(source: File, publish: (File) -> T): T = inProcess.withLock {
        val root = cacheDirectory.toPath().resolve(DIRECTORY)
        if (!Files.isDirectory(cacheDirectory.toPath(), NOFOLLOW_LINKS)) throw BackupHandoffUnverified()
        try {
            Files.createDirectory(root)
        } catch (_: FileAlreadyExistsException) {
            // Expected on subsequent requests; reject anything but a real directory below.
        }
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw BackupHandoffUnverified()
        FileChannel.open(root.resolve(LOCK), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            val lease = channel.tryLock() ?: throw BackupHandoffUnverified()
            lease.use {
                val expected = Files.readAttributes(source.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                // Never route ZIP64/large archives through Android Share.
                if (!expected.isRegularFile || expected.size() !in 22..MAX_BACKUP_FILE_BYTES) {
                    throw BackupHandoffUnverified()
                }
                checkAdmission(root, expected.size())
                val directory = Files.createTempDirectory(root, BOUNDED_PREFIX)
                val pending = directory.resolve(PENDING)
                val final = directory.resolve(FINAL)
                var retained = false
                try {
                    val receipt = saveAndReadBackPortableBackup(source, {
                        boundedOutput(Files.newOutputStream(pending, CREATE_NEW, WRITE, NOFOLLOW_LINKS), expected.size())
                    }, { Files.newInputStream(pending, READ, NOFOLLOW_LINKS) })
                    if (receipt.bytes != expected.size()) throw BackupHandoffUnverified()
                    // Only the final name is ever supplied to FileProvider.
                    Files.move(pending, final, ATOMIC_MOVE)
                    publish(final.toFile()).also { retained = true }
                } finally {
                    if (!retained) {
                        // Only the directory from this invocation; no recursive removal.
                        pending.toFile().delete()
                        final.toFile().delete()
                        directory.toFile().delete()
                    }
                }
            }
        }
    }

    private fun checkAdmission(root: Path, newBytes: Long) {
        var retainedBytes = 0L
        var retainedCopies = 0
        Files.newDirectoryStream(root).use { directories ->
            for (directory in directories) {
                val name = directory.fileName.toString()
                val isBounded = boundedName.matches(name)
                if ((!isBounded && !legacyName.matches(name)) || !Files.isDirectory(directory, NOFOLLOW_LINKS)) continue
                val final = directory.resolve(FINAL)
                if (Files.notExists(final, NOFOLLOW_LINKS)) {
                    if (isBounded) cleanupPending(directory)
                    continue
                }
                if (!Files.isRegularFile(final, NOFOLLOW_LINKS)) throw BackupHandoffUnverified()
                val bytes = Files.readAttributes(final, BasicFileAttributes::class.java, NOFOLLOW_LINKS).size()
                if (++retainedCopies >= cacheMaxCopies || bytes > cacheMaxBytes - retainedBytes) {
                    throw BackupShareCacheLimit()
                }
                retainedBytes += bytes
            }
        }
        if (newBytes > cacheMaxBytes - retainedBytes) throw BackupShareCacheLimit()
        if (availableBytes(root.toFile()) < newBytes + freeSpaceReserve) throw PhotoSpaceUnavailable()
    }

    /** Pending files were never offered to a recipient. Call only under both
     * locks and only for our new exact directory shape with no final name. */
    private fun cleanupPending(directory: Path) {
        val pending = directory.resolve(PENDING)
        Files.newDirectoryStream(directory).use { entries ->
            if (entries.any { it != pending || !Files.isRegularFile(it, NOFOLLOW_LINKS) }) return
        }
        Files.deleteIfExists(pending)
        Files.deleteIfExists(directory)
    }

    private fun boundedOutput(output: OutputStream, expected: Long): OutputStream = object : OutputStream() {
        private var remaining = expected
        override fun write(byte: Int) {
            if (remaining == 0L) throw BackupHandoffUnverified()
            output.write(byte)
            remaining--
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (length.toLong() > remaining) throw BackupHandoffUnverified()
            output.write(bytes, offset, length)
            remaining -= length
        }
        override fun flush() = output.flush()
        override fun close() = output.close()
    }

    companion object {
        internal const val DIRECTORY = "backup-share"
        internal const val FINAL = "CraftPlan-zaloha.zip"
        internal const val PENDING = "unpublished.part"
        private const val LOCK = ".bounded-share.lock"
        private const val BOUNDED_PREFIX = "bounded-"
        private val boundedName = Regex("""bounded--?[0-9]{1,20}""")
        private val legacyName = Regex("""share--?[0-9]{1,20}""")
        private val inProcess = Mutex()
    }
}
