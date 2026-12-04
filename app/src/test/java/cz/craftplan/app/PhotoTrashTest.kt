package cz.craftplan.app

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class PhotoTrashTest {
    private val photo = PhotoId(UUID.randomUUID().toString())
    private val node = UUID.randomUUID().toString()
    private val token = UUID.randomUUID()

    @Test
    fun trashRecordsTheExactOriginalPlacementAndRefusesStaleOrReplacedMoves() {
        val expected = PhotoTrashLocation(node)
        val entry = planPhotoTrash(photo, expected, node, null, token, 100)
        assertEquals(PhotoTrashEntry(photo.documentId, node, token.toString(), 100), entry)
        assertEquals(entry, planPhotoTrash(photo, expected, null, entry, token, 100))
        assertThrows(PhotoTrashConflict::class.java) {
            planPhotoTrash(photo, expected, null, entry, UUID.randomUUID(), 101)
        }
        assertThrows(PhotoTrashConflict::class.java) {
            planPhotoTrash(photo, expected, UUID.randomUUID().toString(), null, token, 100)
        }
    }

    @Test
    fun restoreReturnsToOriginalOrMarksRecoveryWithoutInventingADestination() {
        val placed = PhotoTrashEntry(photo.documentId, node, token.toString(), 100)
        assertEquals(PhotoTrashRestore(node), planPhotoTrashRestore(placed, null, placed, true))
        assertEquals(PhotoTrashRestore(node), planPhotoTrashRestore(placed, node, null, true))
        val recovered = placed.copy(restoredToRecovery = true)
        assertEquals(PhotoTrashRestore(null, recovered), planPhotoTrashRestore(placed, null, placed, false))
        assertEquals(PhotoTrashRestore(null, recovered), planPhotoTrashRestore(placed, null, recovered, false))

        val loose = placed.copy(originalNodeId = null)
        assertEquals(PhotoTrashRestore(null), planPhotoTrashRestore(loose, null, loose, false))
        assertEquals(PhotoTrashRestore(null), planPhotoTrashRestore(loose, null, null, false))
        assertThrows(PhotoTrashConflict::class.java) {
            planPhotoTrashRestore(placed, null, placed.copy(token = UUID.randomUUID().toString()), true)
        }
        assertThrows(PhotoTrashConflict::class.java) {
            planPhotoTrashRestore(placed, UUID.randomUUID().toString(), null, true)
        }
    }

    @Test
    fun recoveredPhotosAreKeptSeparateFromOrdinaryDraftsAndCanBeTrashedAgain() {
        val draft = PhotoId(UUID.randomUUID().toString())
        val recovery = PhotoTrashEntry(photo.documentId, node, token.toString(), 100, true)
        val list = PhotoList(listOf(draft, photo), emptyList(), trashEntries = listOf(recovery))
        assertEquals(listOf(draft), list.inOrganization(null))
        assertEquals(listOf(photo), list.projectOrganizationPhotos(OrganizationPhotoScope.Recovered).visible)
        assertEquals(listOf(draft, photo), list.projectOrganizationPhotos(OrganizationPhotoScope.All).visible)
        val newToken = UUID.randomUUID()
        assertEquals(recovery.copy(token = newToken.toString(), trashedAt = 101, restoredToRecovery = false),
            planPhotoTrash(photo, PhotoTrashLocation(null, recovery), null, recovery, newToken, 101))
    }
}
