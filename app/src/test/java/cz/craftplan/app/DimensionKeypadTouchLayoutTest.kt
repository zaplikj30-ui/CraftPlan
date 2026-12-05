package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DimensionKeypadTouchLayoutTest {
    @Test fun oddPixelGapsCoverEveryPixelWithoutOverlapAndKeepThePaintedSpacing() {
        for (width in 240..940) for (gap in 1..13) {
            val keys = splitKeypadTouchWidth(width, gap, 4)
            assertEquals(width, keys.sumOf { it.touchWidth })
            assertEquals(0, keys.first().before)
            assertEquals(0, keys.last().after)
            assertTrue(keys.zipWithNext().all { (left, right) -> left.after + right.before == gap })
            assertTrue(keys.maxOf { it.paintedWidth } - keys.minOf { it.paintedWidth } <= 1)
        }
    }

    @Test fun narrowConstraintsDoNotCreateNegativeOrOverlapTargets() {
        for (width in 0..15) {
            val keys = splitKeypadTouchWidth(width, 12, 4)
            assertEquals(width, keys.sumOf { it.touchWidth })
            assertTrue(keys.all { it.paintedWidth >= 0 })
        }
    }
}
