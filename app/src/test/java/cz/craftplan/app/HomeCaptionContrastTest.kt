package cz.craftplan.app

import android.view.WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
import android.view.WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeCaptionContrastTest {
    @Test
    fun blackUsesLightControlsWithoutStylingTheStatusOrNavigationBar() {
        assertEquals(APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND, homeCaptionAppearance(0f))
    }

    @Test
    fun lightBackgroundUsesDarkControls() {
        assertEquals(
            APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND or APPEARANCE_LIGHT_CAPTION_BARS,
            homeCaptionAppearance(0.9f),
        )
    }
}
