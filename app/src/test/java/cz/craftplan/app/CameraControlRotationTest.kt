package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraControlRotationTest {
    @Test fun physicalRotationWithLockedPortraitDisplay() {
        assertEquals(0, nearestCameraIconRotation(0, 0, 0))
        assertEquals(90, nearestCameraIconRotation(0, 90, 0))
        assertEquals(-90, nearestCameraIconRotation(0, 270, 0))
        assertEquals(-180, nearestCameraIconRotation(0, 180, 0))
    }

    @Test fun matchingPhysicalAndDisplayRotationNeedsNoVisualRotation() {
        for (rotation in listOf(0, 90, 180, 270)) {
            assertEquals(0, nearestCameraIconRotation(0, rotation, rotation))
        }
    }

    @Test fun lockedLandscapeUsesRelativeRotation() {
        assertEquals(-90, nearestCameraIconRotation(0, 0, 90))
        assertEquals(90, nearestCameraIconRotation(0, 0, 270))
    }

    @Test fun wrapAroundNeverSpinsThrough270Degrees() {
        assertEquals(360, nearestCameraIconRotation(270, 0, 0))
        assertEquals(-360, nearestCameraIconRotation(-270, 0, 0))
        assertEquals(270, nearestCameraIconRotation(360, 270, 0))
        assertEquals(-90, nearestCameraIconRotation(0, 270, 0))
    }

    @Test fun everyQuarterTurnMatchesRelativeOrientationAndShortestPath() {
        for (previous in -720..720 step 90) {
            for (physical in listOf(0, 90, 180, 270)) {
                for (display in listOf(0, 90, 180, 270)) {
                    val result = nearestCameraIconRotation(previous, physical, display)
                    assertEquals(Math.floorMod(physical - display, 360), Math.floorMod(result, 360))
                    assertTrue(kotlin.math.abs(result - previous) <= 180)
                }
            }
        }
    }

    @Test fun rawAndroidDegreesMapToSurfaceDegrees() {
        assertEquals(0, cameraIconOrientationCandidate(180, 0))
        assertEquals(270, cameraIconOrientationCandidate(0, 90))
        assertEquals(180, cameraIconOrientationCandidate(0, 180))
        assertEquals(90, cameraIconOrientationCandidate(0, 270))
    }

    @Test fun landscapeHoldsAcrossNoisyBoundary() {
        val filter = CameraIconOrientationFilter()
        filter.observe(270, 90)
        for (raw in listOf(313, 315, 317, 314, 316, 320, 329, 315)) {
            assertTrue(!filter.observe(raw, 90))
            assertEquals(90, filter.confirmedDegrees)
            assertEquals(null, filter.pendingDegrees)
        }
    }

    @Test fun realRotationNeedsConfirmationAndUnknownCancelsIt() {
        val filter = CameraIconOrientationFilter()
        filter.observe(270, 90)
        assertTrue(filter.observe(350, 90))
        assertEquals(0, filter.pendingDegrees)
        assertEquals(90, filter.confirmedDegrees)
        assertTrue(!filter.observe(355, 90))
        assertTrue(filter.observe(-1, 90))
        assertTrue(!filter.confirm())
        assertEquals(90, filter.confirmedDegrees)
        assertTrue(filter.observe(0, 90))
        assertTrue(filter.confirm())
        assertEquals(0, filter.confirmedDegrees)
        assertTrue(!filter.confirm())
    }

    @Test fun briefCrossingAndReturnCannotRotateUi() {
        val filter = CameraIconOrientationFilter()
        filter.observe(270, 90)
        assertTrue(filter.observe(350, 90))
        assertTrue(filter.observe(270, 90))
        assertTrue(!filter.confirm())
        assertEquals(90, filter.confirmedDegrees)
    }

    @Test fun resumeClearsPendingAndAnchorsToDisplay() {
        val filter = CameraIconOrientationFilter()
        filter.observe(0, 0)
        filter.observe(270, 0)
        filter.reset()
        assertTrue(!filter.confirm())
        assertEquals(null, filter.confirmedDegrees)
        filter.observe(-1, 90)
        assertEquals(null, filter.confirmedDegrees)
        filter.observe(270, 90)
        assertEquals(90, filter.confirmedDegrees)
        assertEquals(null, filter.pendingDegrees)
    }

    @Test fun allRawAnglesAndConfirmedQuadrantsStayValid() {
        for (previous in listOf(0, 90, 180, 270)) {
            for (raw in 0..359) {
                val next = cameraIconOrientationCandidate(previous, raw)
                assertTrue(next in listOf(0, 90, 180, 270))
                val surface = Math.floorMod(-raw, 360)
                val distance = kotlin.math.abs(Math.floorMod(surface - previous + 180, 360) - 180)
                if (distance < 60) assertEquals(previous, next)
            }
        }
    }
}
