package cz.craftplan.app

internal data class Camera2PreviewGeometry(val buffer: ProbeSize, val sensorDegrees: Int, val displayDegrees: Int)
internal data class Camera2PreviewTransform(val scaleX: Float, val scaleY: Float, val degrees: Float)

internal fun camera2LivePreviewTransform(
    buffer: ProbeSize, viewport: ProbeSize, sensorDegrees: Int, displayDegrees: Int,
): Camera2PreviewTransform {
    // TextureView applies the sensor orientation before filling its own bounds.
    val natural = if (sensorDegrees % 180 == 0) buffer else ProbeSize(buffer.height, buffer.width)
    val quarterTurn = displayDegrees % 180 != 0
    // Fit in the space available after compensating the display rotation.
    val available = if (quarterTurn) ProbeSize(viewport.height, viewport.width) else viewport
    val uniformScale = minOf(available.width.toFloat() / natural.width, available.height.toFloat() / natural.height)
    return Camera2PreviewTransform(
        natural.width * uniformScale / viewport.width,
        natural.height * uniformScale / viewport.height,
        -displayDegrees.toFloat(),
    )
}
