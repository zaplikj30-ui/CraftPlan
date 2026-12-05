package cz.craftplan.app

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

/** Non-authoritative, fresh read. Missing/bad media must never remove its catalog entry. */
internal fun readOrganizationDisplayMedia(directory: File, photo: StoredPhoto): ByteArray? {
    val file = File(directory, photo.mediaFileName()).toPath()
    val bytes = try {
        val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attributes.isRegularFile || attributes.size() != photo.size.toLong()) return null
        // Do not follow a replacement symbolic link even if it appeared after the type check.
        Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(photo.size + 1) }
    } catch (_: NoSuchFileException) {
        return null
    }
    return bytes.takeIf { it.size == photo.size && sha256(it) == photo.sha256 }
}
