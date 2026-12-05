package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Test

class OrganizationPhotoDragSelectionTest {
    private val photos = (1..6).map { PhotoId("12345678-0000-0000-0000-${it.toString().padStart(12, '0')}") }
    private val filteredOut = photos[1]
    private val blocked = photos[3]
    private val visible = photos - filteredOut
    private val projection = OrganizationPhotoProjection(visible, (visible - blocked).toSet())

    @Test
    fun holdingWithoutMovementAddsOnlyTheTouchedPhoto() {
        assertEquals(setOf(photos[2]), projection.addSelectionRange(emptySet(), photos[2], photos[2]))
    }

    @Test
    fun draggingUpSelectsTheDisplayedRangeButSkipsIneligibleAndOutsidePhotos() {
        val prior = setOf(photos.last(), filteredOut)
        assertEquals(setOf(photos[0], photos[2], photos[4], photos[5]),
            projection.addSelectionRange(prior, photos[4], photos[0]))
    }

    @Test
    fun reversingDirectionKeepsPreviouslySelectedPhotos() {
        val selected = projection.addSelectionRange(emptySet(), photos[0], photos[4])
        assertEquals(selected, projection.addSelectionRange(selected, photos[0], photos[2]))
    }

    @Test
    fun invalidEndpointsCannotAddExcludedPhotos() {
        val selected = setOf(photos[2])
        assertEquals(selected, projection.addSelectionRange(selected, blocked, photos[4]))
        assertEquals(selected, projection.addSelectionRange(selected, photos[0], filteredOut))
    }
}
