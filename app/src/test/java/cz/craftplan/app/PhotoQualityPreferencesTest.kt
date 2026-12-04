package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhotoQualityPreferencesTest {
    @Test
    fun firstInstallationAndUnknownPreferencesDefaultBothQualitiesToFull() {
        val defaults = PhotoQualityPreferences.fromPreferences(null, "invalid")
        assertEquals(PhotoQuality.FULL, defaults.camera)
        assertEquals(PhotoQuality.FULL, defaults.imported)
        assertNull(PhotoCamera.fromPreference(null))
        assertNull(PhotoCamera.fromPreference("invalid"))
    }

    @Test
    fun defaultsAreIndependentAndRetakeKeepsItsSelectionWithoutChangingFutureCaptures() {
        val defaults = PhotoQualityPreferences()
            .update(forCamera = true, PhotoQuality.MEDIUM)
            .update(forCamera = false, PhotoQuality.ECONOMY)
        val restored = PhotoQualityPreferences.fromPreferences(defaults.camera.storedName, defaults.imported.storedName)
        assertEquals(defaults, restored)
        assertEquals(PhotoQuality.ECONOMY, restored.imported)
        assertEquals(PhotoQuality.FULL, restored.forCapture(retake = null, oneShot = PhotoQuality.FULL))
        assertEquals(PhotoQuality.ECONOMY, restored.forCapture(retake = PhotoQuality.ECONOMY, oneShot = PhotoQuality.FULL))
        assertEquals(PhotoQuality.MEDIUM, restored.forCapture(retake = null, oneShot = null))
        for (kind in PhotoCamera.entries) assertEquals(kind, PhotoCamera.fromPreference(kind.preferenceValue))
    }
}
