package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class OrganizationViewModeTest {
    @Test fun stablePreferenceKeysRoundTripAndUnknownMeansNames() {
        assertEquals(4, OrganizationViewMode.entries.map { it.preference }.toSet().size)
        for (mode in OrganizationViewMode.entries) assertEquals(mode, OrganizationViewMode.fromPreference(mode.preference))
        assertEquals(OrganizationViewMode.NAMES, OrganizationViewMode.fromPreference(null))
        assertEquals(OrganizationViewMode.NAMES, OrganizationViewMode.fromPreference("future"))
    }

    @Test fun namesNeverDecodeAndOnlyTilesUseAdaptiveColumns() {
        assertFalse(OrganizationViewMode.NAMES.showsThumbnail)
        assertTrue(listOf(OrganizationViewMode.LARGE, OrganizationViewMode.SMALL, OrganizationViewMode.LIST)
            .all { it.showsThumbnail })
        assertNull(OrganizationViewMode.LIST.minimumTileDp)
        assertNull(OrganizationViewMode.NAMES.minimumTileDp)
        assertTrue(OrganizationViewMode.LARGE.minimumTileDp!! > OrganizationViewMode.SMALL.minimumTileDp!!)
    }

    @Test fun longEdgeOfLegacyDecodeIsBoundedForPortraitAndLandscape() {
        for ((w, h) in listOf(96 to 72, 257 to 35, 4080 to 3060, 3060 to 4080, 1 to 120_000_000)) {
            val sample = legacyThumbnailSample(w, h, ORGANIZATION_THUMBNAIL_EDGE)
            assertEquals(0, sample and (sample - 1))
            val edge = maxOf(w, h)
            assertTrue((edge.toLong() + sample - 1) / sample <= ORGANIZATION_THUMBNAIL_EDGE)
            if (sample > 1) assertTrue((edge.toLong() + sample / 2 - 1) / (sample / 2) > ORGANIZATION_THUMBNAIL_EDGE)
        }
    }
}
