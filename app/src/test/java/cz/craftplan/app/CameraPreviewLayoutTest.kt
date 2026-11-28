package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraPreviewLayoutTest {
    @Test fun buttonRailFitsVisibleTouchTargetAndEdgePadding() {
        assertEquals(64f, CAMERA_CONTROL_SIZE_DP, 0f)
        assertEquals(44f, CAMERA_CONTROL_EDGE_DP, 0f)
        assertEquals(12f, CAMERA_CONTROL_SIDE_MARGIN_DP, 0f)
        assertEquals(8f, CAMERA_CONTROL_GAP_DP, 0f)
        assertEquals(120f, CAMERA_CONTROL_RAIL_DP, 0f)
        assertEquals(376f, CAMERA_CONTROLS_ROW_MIN_DP, 0f)
    }

    @Test fun portraitPhoneUsesFullWidth() {
        val layout = cameraPreviewLayout(400f, 900f)
        assertFalse(layout.sideControls)
        assertEquals(120f, layout.railDp, 0f)
        assertEquals(400f, layout.imageWidthDp, .001f)
        assertEquals(533.3333f, layout.imageHeightDp, .001f)
    }

    @Test fun landscapePhoneUsesFullHeight() {
        val layout = cameraPreviewLayout(900f, 400f)
        assertTrue(layout.sideControls)
        assertEquals(120f, layout.railDp, 0f)
        assertEquals(533.3333f, layout.imageWidthDp, .001f)
        assertEquals(400f, layout.imageHeightDp, .001f)
    }

    @Test fun tabletReservesControlRailWithoutStretching() {
        val layout = cameraPreviewLayout(800f, 600f)
        assertTrue(layout.sideControls)
        assertEquals(680f, layout.imageWidthDp, .001f)
        assertEquals(510f, layout.imageHeightDp, .001f)
    }

    @Test fun narrowLandscapeWindowKeepsLandscapeAspect() {
        val layout = cameraPreviewLayout(280f, 200f)
        assertFalse(layout.sideControls)
        assertEquals(106.66667f, layout.imageWidthDp, .001f)
        assertEquals(80f, layout.imageHeightDp, .001f)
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
                if (availW > 0f && availH > 0f) {
                    assertEquals(if (w > h) 4f/3f else 3f/4f,
                        layout.imageWidthDp / layout.imageHeightDp, .001f)
                } else {
                    assertEquals(0f, layout.imageWidthDp, 0f)
                    assertEquals(0f, layout.imageHeightDp, 0f)
                }
            }
        }
    }
    @Test fun freeSpaceAllowsSeparateLargeShutterOnLongPhones() {
        for ((w, h) in listOf(400f to 900f, 900f to 400f)) {
            val preview = cameraPreviewLayout(w, h)
            val controls = cameraControlLayout(w, h, preview)
            assertTrue(controls.separateShutter)
            assertEquals(366.6667f, controls.spaceDp, .001f)
            assertEquals(44f, controls.edgeDp, 0f)
            assertTrue(CAMERA_SHUTTER_SIZE_DP > CAMERA_CONTROL_SIZE_DP)
        }
    }

    @Test fun crampedWindowUsesCompactControlsWithoutChangingPreview() {
        for ((w, h) in listOf(600f to 800f, 800f to 600f)) {
            val preview = cameraPreviewLayout(w, h)
            val controls = cameraControlLayout(w, h, preview)
            assertFalse(controls.separateShutter)
            assertEquals(120f, controls.spaceDp, .001f)
            assertEquals(20f, controls.edgeDp, .001f)
        }
    }

    @Test fun panelNeverOverlapsTheExistingImageBounds() {
        for (w in listOf(0f, 20f, 100f, 280f, 400f, 600f, 900f, 1200f)) {
            for (h in listOf(0f, 20f, 100f, 200f, 400f, 600f, 900f)) {
                val preview = cameraPreviewLayout(w, h)
                val controls = cameraControlLayout(w, h, preview)
                assertTrue(controls.spaceDp >= 0f)
                assertTrue(controls.edgeDp in 0f..CAMERA_CONTROL_EDGE_DP)
                val image = if (preview.sideControls) preview.imageWidthDp else preview.imageHeightDp
                val window = if (preview.sideControls) w else h
                assertEquals(window, image + controls.spaceDp, .001f)
                if (controls.separateShutter) assertTrue(controls.spaceDp >=
                    CAMERA_SHUTTER_SIZE_DP + CAMERA_CONTROL_SIZE_DP + CAMERA_CONTROL_GAP_DP +
                        2f * CAMERA_CONTROL_SIDE_MARGIN_DP)
            }
        }
    }

    @Test fun zoomGroupUsesOnlyFreeSpaceAndFallsBackOnCompactWindows() {
        for ((w, h) in listOf(400f to 900f, 900f to 400f)) {
            val preview = cameraPreviewLayout(w, h)
            assertTrue(cameraControlLayout(w, h, preview, withZoom = true).separateShutter)
        }
        for ((w, h) in listOf(600f to 800f, 800f to 600f)) {
            val preview = cameraPreviewLayout(w, h)
            assertFalse(cameraControlLayout(w, h, preview, withZoom = true).separateShutter)
        }
    }
    @Test fun recordedPreviewSizesSnapToExactAspectRatio() {
        assertEquals(1748 to 1311, exactCameraPreviewSize(1749, 1312, true))
        assertEquals(1311 to 1748, exactCameraPreviewSize(1312, 1749, false))
        assertEquals(1920 to 1440, exactCameraPreviewSize(1920, 1440, true))
        assertEquals(1440 to 1920, exactCameraPreviewSize(1440, 1920, false))
    }

    @Test fun exactPixelRectangleFitsAndIsMaximalInBothOrientations() {
        for (w in 0..2000 step 7) for (h in 0..2000 step 11) for (landscape in listOf(false, true)) {
            val (x, y) = exactCameraPreviewSize(w, h, landscape)
            val a = if (landscape) 4 else 3
            val b = if (landscape) 3 else 4
            assertTrue(x in 0..w && y in 0..h)
            assertEquals(x * b, y * a)
            assertTrue(x + a > w || y + b > h)
        }
    }

    @Test fun exactPixelRectangleHandlesTinyAndLargeBounds() {
        assertEquals(0 to 0, exactCameraPreviewSize(2, 3, true))
        assertEquals(0 to 0, exactCameraPreviewSize(3, 2, false))
        for (landscape in listOf(false, true)) {
            val (x, y) = exactCameraPreviewSize(Int.MAX_VALUE, Int.MAX_VALUE, landscape)
            assertEquals(x.toLong() * (if (landscape) 3 else 4), y.toLong() * (if (landscape) 4 else 3))
        }
    }
}
