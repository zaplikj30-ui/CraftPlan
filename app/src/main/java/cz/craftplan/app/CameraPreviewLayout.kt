package cz.craftplan.app

internal const val CAMERA_CONTROL_SIZE_DP = 64f
internal const val CAMERA_CONTROL_EDGE_DP = 44f
internal const val CAMERA_CONTROL_SIDE_MARGIN_DP = 12f
internal const val CAMERA_CONTROL_GAP_DP = 8f
internal const val CAMERA_CONTROL_RAIL_DP = CAMERA_CONTROL_SIZE_DP + CAMERA_CONTROL_EDGE_DP + CAMERA_CONTROL_SIDE_MARGIN_DP
internal const val CAMERA_CONTROLS_ROW_MIN_DP =
    5f * CAMERA_CONTROL_SIZE_DP + 2f * CAMERA_CONTROL_SIDE_MARGIN_DP + 4f * CAMERA_CONTROL_GAP_DP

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
    val rail = minOf(CAMERA_CONTROL_RAIL_DP, if (sideControls) widthDp else heightDp)
    val availableWidth = widthDp - if (sideControls) rail else 0f
    val availableHeight = heightDp - if (sideControls) 0f else rail
    val ratio = if (landscape) 4f / 3f else 3f / 4f
    val imageWidth = minOf(availableWidth, availableHeight * ratio)
    val imageHeight = minOf(availableHeight, imageWidth / ratio)
    return CameraPreviewLayout(sideControls, rail, imageWidth, imageHeight)
}

internal const val CAMERA_SHUTTER_SIZE_DP = 88f
internal const val CAMERA_ZOOM_CONTROL_DP = 48f

/** Use only the space outside the already-sized viewfinder. Never feed this back into image sizing. */
internal data class CameraControlLayout(
    val spaceDp: Float,
    val separateShutter: Boolean,
    val edgeDp: Float,
)

internal fun cameraControlLayout(
    widthDp: Float, heightDp: Float, preview: CameraPreviewLayout, withZoom: Boolean = false,
): CameraControlLayout {
    val space = (if (preview.sideControls) widthDp - preview.imageWidthDp
        else heightDp - preview.imageHeightDp).coerceAtLeast(0f)
    val separateSize = CAMERA_SHUTTER_SIZE_DP + CAMERA_CONTROL_SIZE_DP + CAMERA_CONTROL_GAP_DP +
        if (withZoom) CAMERA_ZOOM_CONTROL_DP + CAMERA_CONTROL_GAP_DP else 0f
    val separate = space >= separateSize + 2f * CAMERA_CONTROL_SIDE_MARGIN_DP
    val occupied = if (separate) separateSize else CAMERA_SHUTTER_SIZE_DP
    val edge = (space - occupied - CAMERA_CONTROL_SIDE_MARGIN_DP)
        .coerceIn(0f, CAMERA_CONTROL_EDGE_DP)
    return CameraControlLayout(space, separate, edge)
}

/** Largest exact 4:3 (or 3:4) integer-pixel rectangle within the available viewfinder space. */
internal fun exactCameraPreviewSize(availableWidthPx: Int, availableHeightPx: Int, landscape: Boolean): Pair<Int, Int> {
    require(availableWidthPx >= 0 && availableHeightPx >= 0)
    val widthUnits = if (landscape) 4 else 3
    val heightUnits = if (landscape) 3 else 4
    val units = minOf(availableWidthPx / widthUnits, availableHeightPx / heightUnits)
    return units * widthUnits to units * heightUnits
}
