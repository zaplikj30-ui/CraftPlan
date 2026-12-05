package cz.craftplan.app

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

/** Lease for the explicitly disposable backup work area. The app storage
 * singleton retains it for the process lifetime, including after an export
 * returns its private stage to the UI. Never scan the parent for old files. */
internal class PortableBackupScratch private constructor(
    val directory: File,
    private val lease: FileChannel,
) : Closeable {
    override fun close() = lease.close()

    companion object {
        internal const val DIRECTORY_NAME = "portable-backup-work-v1"
        private const val LOCK_FILE = ".lease"
        private val exportName = Regex("""\.craftplan-backup--?[0-9]+\.zip""")
        private val restoreName = Regex("""\.craftplan-restore--?[0-9]+""")

        fun acquire(appPrivateDirectory: File): PortableBackupScratch {
            val root = appPrivateDirectory.toPath().resolve(DIRECTORY_NAME)
            try {
                Files.createDirectory(root)
            } catch (_: FileAlreadyExistsException) {
                // An existing directory is expected; never follow links.
            }
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw IOException("Backup work directory is not a directory")
            val channel = FileChannel.open(root.resolve(LOCK_FILE), CREATE, WRITE, NOFOLLOW_LINKS)
            try {
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (lock == null) throw IOException("Backup work directory is active")
                removeAbandonedStages(root)
                return PortableBackupScratch(root.toFile(), channel)
            } catch (error: Exception) {
                try { channel.close() } catch (closeError: IOException) { error.addSuppressed(closeError) }
                throw error
            }
        }

        private fun removeAbandonedStages(root: Path) {
            Files.newDirectoryStream(root).use { entries ->
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    when {
                        exportName.matches(name) && Files.isRegularFile(entry, NOFOLLOW_LINKS) -> Files.deleteIfExists(entry)
                        restoreName.matches(name) && Files.isDirectory(entry, NOFOLLOW_LINKS) -> removeRestoreStage(entry)
                    }
                }
            }
        }

        private fun removeRestoreStage(stage: Path) {
            Files.newDirectoryStream(stage).use { entries ->
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    if (Files.isRegularFile(entry, NOFOLLOW_LINKS) && (name == "incoming.zip" || isMediaStageName(name))) {
                        Files.deleteIfExists(entry)
                    }
                }
            }
            // Never recurse into an unexpected directory or follow a link.
            if (Files.newDirectoryStream(stage).use { !it.iterator().hasNext() }) Files.deleteIfExists(stage)
        }

        private fun isMediaStageName(value: String): Boolean =
            value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    }
}
