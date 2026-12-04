package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class DimensionTextAtlasTest {
    @Test
    fun rowsLeaveTransparentGuttersAndKeepAnExistingRowOnOverflow() {
        val rows = DimensionAtlasRows(side = 20, gutter = 2)
        assertEquals(2 to 2, rows.allocate(8, 6))
        assertEquals(12 to 2, rows.allocate(6, 10))
        assertNull(rows.allocate(12, 5))
        assertEquals(2 to 14, rows.allocate(16, 4))
        assertEquals(20, rows.usedHeight)
        assertNull(rows.allocate(1, 1))
    }

    @Test
    fun supportedResolutionIsBoundedAndContinuous() {
        assertTrue(dimensionAtlasScaleSupported(.30f))
        assertTrue(dimensionAtlasScaleSupported(1f))
        assertTrue(dimensionAtlasScaleSupported(1.50f))
        for (invalid in listOf(.299f, 1.501f, 0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertFalse(dimensionAtlasScaleSupported(invalid))
        }
    }

    @Test
    fun atlasIsSyntheticOnly() {
        assertEquals(DimensionTextMode.H, DimensionTextMode.H.forPhoto(PhotoId.SYNTHETIC_WORKBENCH, true))
        assertEquals(DimensionTextMode.F, DimensionTextMode.H.forPhoto(PhotoId.SYNTHETIC_WORKBENCH, false))
    }
}
