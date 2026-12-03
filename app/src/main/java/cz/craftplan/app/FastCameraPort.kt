package cz.craftplan.app

import android.view.View
import java.io.File

/** A diagnostic implementation is linked only in debug/test builds. UI calls are on Main. */
internal interface FastCameraPort : AutoCloseable {
    val view: View
    fun capture(target: File, phoneDegrees: Int, result: (Boolean) -> Unit)
}

internal object FastCameraTestSelection {
    var enabled = false
}
