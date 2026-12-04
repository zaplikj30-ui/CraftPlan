package cz.craftplan.app

import android.os.Build
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
import android.view.WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.luminance

private const val CAPTION_APPEARANCE_MASK =
    APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND or APPEARANCE_LIGHT_CAPTION_BARS

internal fun captionAppearance(themeLuminance: Float, darkCanvas: Boolean): Int =
    APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND or
        if (!darkCanvas && themeLuminance >= 0.5f) APPEARANCE_LIGHT_CAPTION_BARS else 0

/** Shared by all CraftPlan activities; new screens inherit their activity policy. */
@Composable
internal fun CraftPlanWindowTheme(
    window: Window,
    colorScheme: ColorScheme,
    darkCanvas: Boolean = false,
    content: @Composable () -> Unit,
) {
    MaterialTheme(colorScheme = colorScheme) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            // Fixed dark canvas stays independent of the app theme. Never sample media.
            CaptionContrast(window, captionAppearance(colorScheme.background.luminance(), darkCanvas))
        }
        content()
    }
}

@Composable
private fun CaptionContrast(window: Window, appearance: Int) {
    DisposableEffect(window, appearance) {
        val decor = window.decorView
        val observer = decor.viewTreeObserver
        var previous: Int? = null
        fun applyAppearance() {
            val controller = window.insetsController ?: return
            if (previous == null) previous = controller.systemBarsAppearance and CAPTION_APPEARANCE_MASK
            // The platform owns the handle and may ignore this request in some window modes.
            controller.setSystemBarsAppearance(appearance, CAPTION_APPEARANCE_MASK)
        }
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) applyAppearance()
        }
        observer.addOnWindowFocusChangeListener(listener)
        applyAppearance()
        onDispose {
            if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
            else decor.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
            previous?.let { window.insetsController?.setSystemBarsAppearance(it, CAPTION_APPEARANCE_MASK) }
        }
    }
}
