package cz.craftplan.app

import android.view.View
import java.io.File

/** A diagnostic implementation is linked only in debug/test builds. UI calls are on Main. */
internal interface FastCameraPort : AutoCloseable {
    val view: View
    /** Reports on Main after the requested zoom is verified, or false to request fallback. */
    fun changeZoom(ratio: Float, result: (Boolean) -> Unit)

    fun capture(target: File, phoneDegrees: Int, result: (Boolean) -> Unit)
}

internal object FastCameraTestSelection {
    var enabled = false
}
