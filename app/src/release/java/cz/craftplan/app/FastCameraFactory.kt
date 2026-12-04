package cz.craftplan.app

import android.content.Context

@Suppress("UNUSED_PARAMETER")
internal fun createFastCameraPort(
    context: Context, cameraId: String, nativeJpeg: FastCameraSize,
    onReady: (Boolean) -> Unit, onClosed: () -> Unit,
): FastCameraPort? = null
