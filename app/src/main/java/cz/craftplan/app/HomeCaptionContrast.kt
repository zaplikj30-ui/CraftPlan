package cz.craftplan.app

import android.os.Build
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
import android.view.WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.luminance

private const val HOME_CAPTION_MASK =
    APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND or APPEARANCE_LIGHT_CAPTION_BARS

internal fun homeCaptionAppearance(backgroundLuminance: Float): Int =
    APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND or
        if (backgroundLuminance >= 0.5f) APPEARANCE_LIGHT_CAPTION_BARS else 0

@Composable
internal fun HomeCaptionContrast(window: Window) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
    val appearance = homeCaptionAppearance(MaterialTheme.colorScheme.background.luminance())
    DisposableEffect(window, appearance) {
        val decor = window.decorView
        val observer = decor.viewTreeObserver
        var previous: Int? = null
        fun applyAppearance() {
            val controller = window.insetsController ?: return
            if (previous == null) previous = controller.systemBarsAppearance and HOME_CAPTION_MASK
            // The platform owns the handle and may ignore this request in some window modes.
            controller.setSystemBarsAppearance(appearance, HOME_CAPTION_MASK)
        }
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) applyAppearance()
        }
        observer.addOnWindowFocusChangeListener(listener)
        applyAppearance()
        onDispose {
            if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
            else decor.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
            previous?.let { window.insetsController?.setSystemBarsAppearance(it, HOME_CAPTION_MASK) }
        }
    }
}
