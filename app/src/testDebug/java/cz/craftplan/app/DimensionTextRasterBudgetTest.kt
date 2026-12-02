package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class DimensionTextRasterBudgetTest {
    @Test
    fun bucketsDoNotUpscaleCachedPixelsEvenInTheMagnifier() {
        for ((scale, bucket) in listOf(0.6f to 1, 1f to 1, 1.01f to 2, 2.4f to 4, 6f to 8, 8f to 8)) {
            assertEquals(bucket, DimensionTextRasterBudget.bucket(scale))
        }
        assertNull(DimensionTextRasterBudget.bucket(4.01f * 2f))
        assertNull(DimensionTextRasterBudget.bucket(0.6f * 64f))
        assertNull(DimensionTextRasterBudget.bucket(Float.NaN))
        assertNull(DimensionTextRasterBudget.bucket(Float.POSITIVE_INFINITY))
        assertNull(DimensionTextRasterBudget.bucket(Float.NEGATIVE_INFINITY))
        assertNull(DimensionTextRasterBudget.bucket(0f))
        assertNull(DimensionTextRasterBudget.bucket(-0.1f))
        assertNull(DimensionTextRasterBudget.bucket(Math.nextUp(8f)))
    }

    @Test
    fun fitScaleBelowHalfUsesExistingOneTimesRaster() {
        for (scale in listOf(Float.MIN_VALUE, 0.1f, 0.4678111f, 0.49f, 0.5f, 1f)) {
            assertEquals(1, DimensionTextRasterBudget.bucket(scale))
        }
        assertEquals(2, DimensionTextRasterBudget.bucket(Math.nextUp(1f)))
    }

    @Test
    fun pixelBudgetRejectsOversizeAndInvalidAllocations() {
        assertEquals(512 * 1024, DimensionTextRasterBudget.pixelBytes(1024, 128))
        assertNull(DimensionTextRasterBudget.pixelBytes(1024, 129))
        assertNull(DimensionTextRasterBudget.pixelBytes(2049, 1))
        assertNull(DimensionTextRasterBudget.pixelBytes(Int.MAX_VALUE, Int.MAX_VALUE))
        assertNull(DimensionTextRasterBudget.pixelBytes(0, 50))
    }
    @Test
    fun fullCacheKeepsItsEntriesAndRejectsNewAllocations() {
        val budget = DimensionTextRasterBudget
        assertTrue(budget.canAdmit(500, budget.TOTAL_BYTES - 1024, 1024))
        assertFalse(budget.canAdmit(500, budget.TOTAL_BYTES - 1024, 1025))
        assertFalse(budget.canAdmit(budget.MAX_ENTRIES, 1024, 1024))
        assertFalse(budget.canAdmit(0, 0, budget.MAX_ENTRY_BYTES + 1))
    }

}
