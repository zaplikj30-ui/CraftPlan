package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraPreviewLayoutTest {
    @Test fun portraitPhoneUsesFullWidth() {
        val layout = cameraPreviewLayout(400f, 900f)
        assertFalse(layout.sideControls)
        assertEquals(56f, layout.railDp, 0f)
        assertEquals(400f, layout.imageWidthDp, .001f)
        assertEquals(533.3333f, layout.imageHeightDp, .001f)
    }

    @Test fun landscapePhoneUsesFullHeight() {
        val layout = cameraPreviewLayout(900f, 400f)
        assertTrue(layout.sideControls)
        assertEquals(56f, layout.railDp, 0f)
        assertEquals(533.3333f, layout.imageWidthDp, .001f)
        assertEquals(400f, layout.imageHeightDp, .001f)
    }

    @Test fun tabletReservesControlRailWithoutStretching() {
        val layout = cameraPreviewLayout(800f, 600f)
        assertTrue(layout.sideControls)
        assertEquals(744f, layout.imageWidthDp, .001f)
        assertEquals(558f, layout.imageHeightDp, .001f)
    }

    @Test fun narrowLandscapeWindowKeepsLandscapeAspect() {
        val layout = cameraPreviewLayout(280f, 200f)
        assertFalse(layout.sideControls)
        assertEquals(192f, layout.imageWidthDp, .001f)
        assertEquals(144f, layout.imageHeightDp, .001f)
    }

    @Test fun zeroAndVerySmallWindowsNeverProduceNegativeSizes() {
        for ((w, h) in listOf(0f to 0f, 40f to 20f, 20f to 40f, 0f to 100f)) {
            val layout = cameraPreviewLayout(w, h)
            assertTrue(layout.railDp >= 0f)
            assertTrue(layout.imageWidthDp >= 0f)
            assertTrue(layout.imageHeightDp >= 0f)
        }
    }

    @Test fun allSampledWindowsFitWithoutCroppingOrDistortion() {
        for (w in listOf(100f, 280f, 300f, 400f, 600f, 900f, 1200f)) {
            for (h in listOf(100f, 200f, 400f, 600f, 900f)) {
                val layout = cameraPreviewLayout(w, h)
                val availW = w - if (layout.sideControls) layout.railDp else 0f
                val availH = h - if (layout.sideControls) 0f else layout.railDp
                assertTrue(layout.imageWidthDp <= availW + .001f)
                assertTrue(layout.imageHeightDp <= availH + .001f)
                assertTrue(kotlin.math.abs(layout.imageWidthDp - availW) < .001f ||
                    kotlin.math.abs(layout.imageHeightDp - availH) < .001f)
                assertEquals(if (w > h) 4f/3f else 3f/4f,
                    layout.imageWidthDp / layout.imageHeightDp, .001f)
            }
        }
    }
}
