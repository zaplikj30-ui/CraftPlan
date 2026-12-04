package cz.craftplan.app

/** Presets are requests to CameraX, not claims about physical lenses. */
internal fun cameraZoomPresets(min: Float, max: Float): List<Float> {
    if (!min.isFinite() || !max.isFinite() || min <= 0f || max < min || max == min) return emptyList()
    return buildList {
        if (min < 1f || min > 1f) add(min)
        for (ratio in listOf(1f, 2f, 3f, 5f, 10f)) {
            if (ratio in min..max && ratio !in this) add(ratio)
        }
        // Even a small optical/zoom range must have a usable second choice.
        if (size < 2 && max !in this) add(max)
    }.sorted()
}

internal fun isCameraZoomPresetSelected(ratio: Float, current: Float): Boolean =
    kotlin.math.abs(ratio - current) <= 0.005f

internal fun cameraZoomLabel(ratio: Float): String =
    java.text.DecimalFormat("0.##").format(ratio) + "×"

// Match the previous CameraController pinch sensitivity, within the active lens range.
internal fun cameraPinchZoomRatio(current: Float, scale: Float, min: Float, max: Float): Float? {
    if (!scale.isFinite() || scale <= 0f || !min.isFinite() || !max.isFinite() ||
        min <= 0f || min > max || current !in min..max
    ) return null
    return (current * (1f + 2f * (scale - 1f))).coerceIn(min, max)
}
