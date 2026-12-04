package cz.craftplan.app

import android.view.WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
import android.view.WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND
import org.junit.Assert.assertEquals
import org.junit.Test

class CaptionContrastTest {
    @Test
    fun blackUsesLightControlsWithoutStylingTheStatusOrNavigationBar() {
        assertEquals(APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND, captionAppearance(0f, darkCanvas = false))
    }

    @Test
    fun editorUsesLightControlsEvenWithLightAppTheme() {
        assertEquals(APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND, captionAppearance(0.9f, darkCanvas = true))
    }

    @Test
    fun lightBackgroundUsesDarkControls() {
        assertEquals(
            APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND or APPEARANCE_LIGHT_CAPTION_BARS,
            captionAppearance(0.9f, darkCanvas = false),
        )
    }
}
