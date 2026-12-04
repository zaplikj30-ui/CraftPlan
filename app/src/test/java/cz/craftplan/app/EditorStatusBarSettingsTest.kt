package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorStatusBarSettingsTest {
    @Test
    fun editorHidesStatusBarByDefaultInBothOrientations() {
        val settings = EditorStatusBarSettings()
        assertTrue(settings.hidden(portrait = true))
        assertTrue(settings.hidden(portrait = false))
    }

    @Test
    fun showingIsPersistableAndIndependentForEachOrientation() {
        val portraitVisible = EditorStatusBarSettings(portraitOverride = false)
        assertFalse(portraitVisible.hidden(portrait = true))
        assertTrue(portraitVisible.hidden(portrait = false))

        val landscapeVisible = EditorStatusBarSettings(landscapeOverride = false)
        assertTrue(landscapeVisible.hidden(portrait = true))
        assertFalse(landscapeVisible.hidden(portrait = false))

        val bothVisible = portraitVisible.withHidden(portrait = false, hidden = false)
        assertFalse(bothVisible.hidden(portrait = true))
        assertFalse(bothVisible.hidden(portrait = false))
        val portraitHidden = bothVisible.withHidden(portrait = true, hidden = true)
        assertTrue(portraitHidden.hidden(portrait = true))
        assertFalse(portraitHidden.hidden(portrait = false))
    }

    @Test
    fun overlayUsesUnionAndSubtractsExistingTopPadding() {
        assertEquals(24, editorOverlayTop(24, 0, 0))
        assertEquals(36, editorOverlayTop(24, 36, 0))
        assertEquals(16, editorOverlayTop(24, 36, 20))
        assertEquals(0, editorOverlayTop(24, 36, 40))
        assertEquals(0, editorOverlayTop(0, 0, 0))
    }
}
