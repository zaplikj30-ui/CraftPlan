package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraZoomPresetsTest {
    @Test fun onlyActualSupportedRatiosAreOffered() {
        assertEquals(listOf(.6f, 1f, 2f, 3f, 5f, 10f), cameraZoomPresets(.6f, 10f))
        assertEquals(listOf(1f, 2f, 3f), cameraZoomPresets(1f, 4f))
        assertEquals(listOf(1f, 1.5f), cameraZoomPresets(1f, 1.5f))
        assertEquals(listOf(1.2f, 2f), cameraZoomPresets(1.2f, 2f))
        assertEquals(listOf(.5f, .8f), cameraZoomPresets(.5f, .8f))
        assertTrue(cameraZoomPresets(1f, 1f).isEmpty())
        assertTrue(cameraZoomPresets(Float.NaN, 10f).isEmpty())
        assertTrue(cameraZoomPresets(2f, 1f).isEmpty())
    }

    @Test fun pinchBetweenPresetsIsNotShownAsSelectedPreset() {
        assertTrue(isCameraZoomPresetSelected(2f, 2f))
        assertFalse(isCameraZoomPresetSelected(2f, 2.4f))
    }

    @Test
    fun pinchKeepsControllerSensitivityAndRespectsEachLensRange() {
        assertEquals(3f, cameraPinchZoomRatio(2f, 1.25f, .6f, 10f))
        assertEquals(1f, cameraPinchZoomRatio(2f, .75f, .6f, 10f))
        assertEquals(.6f, cameraPinchZoomRatio(1f, .1f, .6f, 10f))
        assertEquals(10f, cameraPinchZoomRatio(9f, 2f, .6f, 10f))
        assertEquals(1f, cameraPinchZoomRatio(1f, 2f, 1f, 1f))
    }

    @Test
    fun pinchRejectsInvalidScaleOrCameraState() {
        assertEquals(null, cameraPinchZoomRatio(1f, Float.NaN, .6f, 10f))
        assertEquals(null, cameraPinchZoomRatio(1f, 0f, .6f, 10f))
        assertEquals(null, cameraPinchZoomRatio(1f, 1.2f, 2f, 10f))
        assertEquals(null, cameraPinchZoomRatio(1f, 1.2f, 1f, Float.POSITIVE_INFINITY))
    }
}
