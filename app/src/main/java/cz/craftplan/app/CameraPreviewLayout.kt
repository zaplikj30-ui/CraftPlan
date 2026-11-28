package cz.craftplan.app

/** Viewfinder layout in dp only, unrelated to photo pixels or measured dimensions. */
internal data class CameraPreviewLayout(
    val sideControls: Boolean,
    val railDp: Float,
    val imageWidthDp: Float,
    val imageHeightDp: Float,
)

internal fun cameraPreviewLayout(widthDp: Float, heightDp: Float): CameraPreviewLayout {
    require(widthDp.isFinite() && heightDp.isFinite() && widthDp >= 0f && heightDp >= 0f)
    val landscape = widthDp > heightDp
    val sideControls = landscape && widthDp >= 300f
    val rail = minOf(56f, if (sideControls) widthDp else heightDp)
    val availableWidth = widthDp - if (sideControls) rail else 0f
    val availableHeight = heightDp - if (sideControls) 0f else rail
    val ratio = if (landscape) 4f / 3f else 3f / 4f
    val imageWidth = minOf(availableWidth, availableHeight * ratio)
    val imageHeight = minOf(availableHeight, imageWidth / ratio)
    return CameraPreviewLayout(sideControls, rail, imageWidth, imageHeight)
}
