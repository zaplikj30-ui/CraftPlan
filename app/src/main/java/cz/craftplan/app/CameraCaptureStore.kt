package cz.craftplan.app

import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID

/** Only this directory is shared through FileProvider, one UUID-named file per grant. */
internal class CameraCaptureStore(
    private val directory: File,
    private val syncDirectory: (File) -> Unit,
) {
    fun begin(id: PhotoId = PhotoId(UUID.randomUUID().toString())): PhotoId {
        require(id != PhotoId.SYNTHETIC_WORKBENCH)
        if (!directory.isDirectory) check(directory.mkdir() || directory.isDirectory)
        check(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
        syncDirectory(checkNotNull(directory.parentFile))
        val output = file(id)
        Files.createFile(output.toPath())
        FileOutputStream(output).use { it.fd.sync() }
        syncDirectory(directory)
        return id
    }

    fun attempts(): List<PhotoId> {
        if (Files.notExists(directory.toPath(), NOFOLLOW_LINKS)) return emptyList()
        check(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
        return checkNotNull(directory.list()).mapNotNull { name ->
            if (name.length != 40 || !name.endsWith(".jpg")) return@mapNotNull null
            val id = try {
                PhotoId(name.removeSuffix(".jpg"))
            } catch (_: IllegalArgumentException) {
                return@mapNotNull null
            }
            // Keep malformed known outputs discoverable. Byte access still requires a regular file.
            id.takeUnless { it == PhotoId.SYNTHETIC_WORKBENCH }
        }.sortedBy(PhotoId::name)
    }

    fun <T> readOutput(id: PhotoId, read: (FileInputStream) -> T): T {
        requireNoBuiltInWriter(id)
        val output = file(id)
        if (!Files.isRegularFile(output.toPath(), NOFOLLOW_LINKS)) throw FileNotFoundException()
        return FileInputStream(output).use {
            // The camera owns its write, but the app must own the durability barrier.
            it.fd.sync()
            syncDirectory(directory)
            read(it)
        }
    }

    // Used only as a lightweight list hint; an external writer may still change the file.
    fun isEmptyOutput(id: PhotoId): Boolean = try {
        val attributes = Files.readAttributes(file(id).toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        attributes.isRegularFile && attributes.size() == 0L
    } catch (_: java.io.IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    fun discardEmpty(id: PhotoId) {
        requireNoBuiltInWriter(id)
        val output = file(id).toPath()
        if (Files.isRegularFile(output, NOFOLLOW_LINKS) && Files.size(output) == 0L) remove(id)
    }

    fun hasOutput(id: PhotoId): Boolean = Files.exists(file(id).toPath(), NOFOLLOW_LINKS)

    // A false exists() can also mean that the filesystem could not determine existence.
    fun outputDefinitelyAbsent(id: PhotoId): Boolean = Files.notExists(file(id).toPath(), NOFOLLOW_LINKS)

    fun matches(id: PhotoId, digest: String): Boolean {
        val output = file(id).toPath()
        val before = Files.readAttributes(output, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        val matches = readOutput(id) { input ->
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var size = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                if (size > MAX_PHOTO_BYTES) return@readOutput false
                hash.update(buffer, 0, count)
            }
            size == before.size() && hash.digest().joinToString("") { "%02x".format(it) } == digest
        }
        if (!matches) return false
        val after = Files.readAttributes(output, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        return after.isRegularFile && before.fileKey() == after.fileKey() &&
            before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime()
    }

    fun removeIfMatching(id: PhotoId, digest: String) {
        if (hasOutput(id) && matches(id, digest)) remove(id)
    }

    fun removeApprovedOutput(id: PhotoId, digest: String) {
        requireNoBuiltInWriter(id)
        if (hasOutput(id)) {
            if (!matches(id, digest)) throw ImportValidationFailure(ImportRejection.CAMERA_OUTPUT_CHANGED)
            Files.deleteIfExists(file(id).toPath())
        }
        // Retry after a lost unlink acknowledgement even when the name is already absent.
        syncDirectory(directory)
    }

    fun remove(id: PhotoId) {
        requireNoBuiltInWriter(id)
        if (Files.deleteIfExists(file(id).toPath())) syncDirectory(directory)
    }

    private fun requireNoBuiltInWriter(id: PhotoId) {
        if (BuiltInCaptureWrites.contains(id)) throw ImportValidationFailure(ImportRejection.CAMERA_OUTPUT_WRITING)
    }

    private fun file(id: PhotoId): File = File(directory, outputName(id))

    companion object {
        const val DIRECTORY = "camera-output"
        fun outputFile(filesDir: File, id: PhotoId): File = File(File(filesDir, DIRECTORY), outputName(id))

        fun unusedOutputFile(filesDir: File, id: PhotoId): File = outputFile(filesDir, id).also {
            val attrs = Files.readAttributes(it.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(attrs.isRegularFile && attrs.size() == 0L)
        }

        private fun outputName(id: PhotoId): String {
            require(id != PhotoId.SYNTHETIC_WORKBENCH)
            return "${id.name}.jpg"
        }
    }
}
