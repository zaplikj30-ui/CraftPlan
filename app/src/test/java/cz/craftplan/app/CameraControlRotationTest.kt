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

    @Test fun gravityAxesMatchPhysicalTurnsInNaturalDisplayCoordinates() {
        assertEquals(0f, cameraGravityRoll(0f, 1f, 0f)!!, 0.001f)
        assertEquals(90f, cameraGravityRoll(1f, 0f, 0f)!!, 0.001f)
        assertEquals(180f, cameraGravityRoll(0f, -1f, 0f)!!, 0.001f)
        assertEquals(-90f, cameraGravityRoll(-1f, 0f, 0f)!!, 0.001f)
    }

    @Test fun tiltKeepsProjectedDirectionAndLowProjectionHoldsIt() {
        assertEquals(0f, cameraGravityRoll(0f, 6f, 7f)!!, 0.001f)
        assertEquals(90f, cameraGravityRoll(6f, 0f, -7f)!!, 0.001f)
        assertEquals(45f, cameraGravityRoll(5f, 5f, 6f)!!, 0.001f)
        assertEquals(null, cameraGravityRoll(0f, 0.2f, 1f))
        assertEquals(null, cameraGravityRoll(0f, 0f, -1f))
        assertEquals(null, cameraGravityRoll(0f, 0f, 0f))
        assertEquals(null, cameraGravityRoll(Float.NaN, 0f, 1f))
        assertEquals(90, confirmedCameraDirection(90, null))
    }

    @Test fun firstReliableSampleSupportsReopeningInLandscape() {
        assertEquals(90, confirmedCameraDirection(0, cameraGravityRoll(1f, 0f, 0f)))
        assertEquals(90, confirmedCameraDirection(90, cameraGravityRoll(1f, 0f, 0f)))
        assertEquals(270, confirmedCameraDirection(0, cameraGravityRoll(-1f, 0f, 0f)))
    }

    @Test fun crossesTheBoundaryImmediatelyWithASmallDeadBand() {
        assertEquals(0, confirmedCameraDirection(0, 47.9f))
        assertEquals(90, confirmedCameraDirection(0, 48f))
        assertEquals(90, confirmedCameraDirection(90, 43f))
        assertEquals(0, confirmedCameraDirection(90, 42f))
        assertEquals(270, confirmedCameraDirection(0, -48f))
        assertEquals(270, confirmedCameraDirection(270, -43f))
        assertEquals(0, confirmedCameraDirection(270, -42f))
        assertEquals(180, confirmedCameraDirection(0, 180f))
        assertEquals(0, confirmedCameraDirection(180, 0f))
    }
}
