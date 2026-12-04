package cz.craftplan.app

import java.io.File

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
}
