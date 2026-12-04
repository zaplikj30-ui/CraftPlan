package cz.craftplan.app

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** The serialized writer must already have validated ownership of the target
 * identity. Media are copied without recompression using the existing barriers. */
internal class OrganizationPhotoCopyMedia(
    private val directory: File,
    private val syncDirectory: (File) -> Unit,
    private val rename: (File, File) -> Unit,
) {
    fun prepare(source: StoredPhoto, target: StoredPhoto) {
        require(source.id != target.id && source.mediaId != target.mediaId)
        require(source.copy(id = target.id, mediaId = target.mediaId) == target)

        val sourceStore = PrivatePhotoStore(directory, syncDirectory, rename, source) {
            error("A copy must use verified confirmed bytes, not a fallback")
        }
        // Verify even if this operation left an identical target file from a
        // rolled-back attempt. A missing or corrupt source must never be copied.
        val bytes = sourceStore.readConfirmed()
        PrivatePhotoStore(directory, syncDirectory, rename, target) { bytes }.prepareForNewRevision()
    }

    /** Only for a verified private target whose identity the writer proved is unused.
     * An already absent file can be retried after interruption; never unlink an
     * unrelated entry, symlink, or file that fails length and digest verification. */
    fun discardUnpublished(target: StoredPhoto) {
        require(target.id != PhotoId.SYNTHETIC_WORKBENCH)
        val path = File(directory, target.mediaFileName()).toPath()
        val noFollow = LinkOption.NOFOLLOW_LINKS
        if (!Files.notExists(path, noFollow)) {
            if (!Files.isRegularFile(path, noFollow)) throw PhotoCopyConflict()
            PrivatePhotoStore(directory, syncDirectory, rename, target) {
                error("Discard must not create or replace media")
            }.readConfirmed()
            Files.delete(path)
        }
        // Also sync when absent: the previous attempt may have unlinked but not synced.
        syncDirectory(directory)
    }
}
