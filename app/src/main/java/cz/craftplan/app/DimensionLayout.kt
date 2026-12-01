package cz.craftplan.app

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Screen-pixel layout only. No Canvas, View, document mutation or measurement conversion. */
internal fun screenDimensionAngle(dx: Float, dy: Float): Float =
    Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()

internal fun dimensionLabelFraction(placement: DimensionLabelPlacement, length: Float): Float =
    if (length > 0f) placement.distance / length else 0.5f

internal fun dimensionLabelPadding(
    geometry: DimensionLabelGeometry, labelScale: Float, textSize: Float, density: Float,
): Float = maxOf(24f * density, geometry.cullingRadius + textSize) * geometry.cullingScale(labelScale)

internal fun dimensionBroadPadding(
    inline: Boolean, length: Float, labelPadding: Float, handlePadding: Float,
    strokeDensity: Float, density: Float,
): Float = if (inline)
    length * 0.46f + 3f * labelPadding + handlePadding + 14f * strokeDensity + 2f * density
    else maxOf(labelPadding, handlePadding, 14f * strokeDensity)

internal fun dimensionBodyExtension(placement: DimensionLabelPlacement, length: Float): Float =
    placement.bodySpans?.maxOfOrNull { maxOf(-it.start, it.end - length, 0f) } ?: 0f

/** Shared by drawing, hit testing and manual label movement. */
internal fun screenDimensionLabelPlacement(
    geometry: DimensionLabelGeometry, length: Float, angle: Float, labelT: Float,
    inline: Boolean, labelScale: Float, strokeDensity: Float, outlineWidth: Float,
    handleRadius: Float, density: Float,
): DimensionLabelPlacement {
    // Protect the full existing selected handle and the inward arrowheads,
    // accounting for square caps and the selected-body highlight as well.
    val halfStroke = maxOf(outlineWidth, 5f) * strokeDensity / 2f
    val clearance = maxOf(handleRadius, minOf(9f * strokeDensity, length / 4f) + halfStroke)
    return placeDimensionLabel(geometry, length, labelT, labelScale,
        angle > 90f || angle <= -90f, inline, clearance, halfStroke + 2f * density)
}

internal data class DimensionLabelCandidate(val hit: LabelHitDistance, val notebook: Boolean)

internal fun dimensionLabelHitDistances(
    point: EditorPoint, start: EditorPoint, end: EditorPoint, geometry: DimensionLabelGeometry,
    placement: DimensionLabelPlacement, labelScale: Float,
): List<DimensionLabelCandidate> {
    val axis = end - start
    val length = hypot(axis.x, axis.y)
    val fraction = dimensionLabelFraction(placement, length)
    val x = point.x - (start.x + axis.x * fraction)
    val y = point.y - (start.y + axis.y * fraction)
    val angle = Math.toRadians(readableAngle(axis).toDouble())
    val along = (x * cos(angle) + y * sin(angle)).toFloat()
    val across = (-x * sin(angle) + y * cos(angle)).toFloat()
    val candidates = mutableListOf<DimensionLabelCandidate>()
    val neighborOffset = geometry.rulerNeighborOffset(labelScale)
    fun candidate(bounds: LabelRect?, touch: LabelRect?, scale: Float, offset: Float,
        notebook: Boolean = false) {
        if (bounds == null || touch == null) return
        bounds.hit(along - offset, across, scale, touch)?.let {
            candidates += DimensionLabelCandidate(it, notebook)
        }
    }
    candidate(geometry.ruler, geometry.rulerTouch, geometry.rulerScale(labelScale), 0f)
    candidate(geometry.text, geometry.textTouch, labelScale, neighborOffset)
    candidate(geometry.notebook, geometry.notebookTouch, labelScale, neighborOffset, notebook = true)
    return candidates
}
