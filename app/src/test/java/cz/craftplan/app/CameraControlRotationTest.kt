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
}
