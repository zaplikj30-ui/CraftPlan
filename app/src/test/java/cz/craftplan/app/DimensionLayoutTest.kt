package cz.craftplan.app

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Test

class DimensionLayoutTest {
    @Test
    fun screenPlacementPreservesExistingFormulas() {
        for (density in listOf(1f, 2.625f, 3f))
            for (scale in listOf(0.35f, 0.72f, 2f, 8f))
                for (length in listOf(0f, 8f, 80f, 800f))
                    for (angle in listOf(-180f, -90f, -89f, 0f, 90f, 91f, 180f))
                        for (inline in listOf(false, true))
                            for (labelT in listOf(-0.92f, 0f, 0.92f)) {
                                val base = dimensionLabelGeometry(density, 70f, 18f, true, true)
                                val geometry = if (inline) base.centeredOnLine() else base
                                val strokeDensity = density * 1.4f
                                val outlineWidth = 3.2f
                                val handleRadius = 20f * density
                                val halfStroke = maxOf(outlineWidth, 5f) * strokeDensity / 2f
                                val clearance = maxOf(handleRadius, minOf(9f * strokeDensity, length / 4f) + halfStroke)
                                val expected = placeDimensionLabel(geometry, length, labelT, scale,
                                    angle > 90f || angle <= -90f, inline, clearance, halfStroke + 2f * density)
                                val actual = screenDimensionLabelPlacement(geometry, length, angle, labelT,
                                    inline, scale, strokeDensity, outlineWidth, handleRadius, density)
                                check(expected == actual)
                                check(dimensionLabelFraction(actual, length) ==
                                    (if (length > 0f) expected.distance / length else 0.5f))
                                check(dimensionBodyExtension(actual, length) ==
                                    (expected.bodySpans?.maxOfOrNull { maxOf(-it.start, it.end - length, 0f) } ?: 0f))
                            }
    }

    @Test
    fun drawnLabelCentersAreHitInBothDirectionsAndOrientations() {
        val density = 2f
        for (inline in listOf(false, true))
            for (scale in listOf(0.4f, 1f, 3f))
                for (end in listOf(EditorPoint(900f, 100f), EditorPoint(-700f, 100f),
                    EditorPoint(100f, 900f), EditorPoint(100f, -700f), EditorPoint(110f, 110f))) {
                    val start = EditorPoint(100f, 100f)
                    val axis = end - start
                    val length = hypot(axis.x, axis.y)
                    val angle = screenDimensionAngle(axis.x, axis.y)
                    val base = dimensionLabelGeometry(density, 90f, 20f, true, true)
                    val geometry = if (inline) base.centeredOnLine() else base
                    val placement = screenDimensionLabelPlacement(geometry, length, angle, 0f,
                        inline, scale, density, 3f, 20f, density)
                    val fraction = dimensionLabelFraction(placement, length)
                    val labelX = start.x + axis.x * fraction
                    val labelY = start.y + axis.y * fraction
                    val readable = Math.toRadians(readableDegrees(angle).toDouble())
                    val neighbor = geometry.rulerNeighborOffset(scale)
                    for ((bounds, partScale, offset, notebook) in listOf(
                        LabelCenter(checkNotNull(geometry.ruler), geometry.rulerScale(scale), 0f, false),
                        LabelCenter(checkNotNull(geometry.text), scale, neighbor, false),
                        LabelCenter(checkNotNull(geometry.notebook), scale, neighbor, true),
                    )) {
                        val along = bounds.centerX * partScale + offset
                        val across = bounds.centerY * partScale
                        val point = EditorPoint(
                            labelX + (along * cos(readable) - across * sin(readable)).toFloat(),
                            labelY + (along * sin(readable) + across * cos(readable)).toFloat(),
                        )
                        val hits = dimensionLabelHitDistances(point, start, end, geometry, placement, scale)
                        check(hits.any { it.notebook == notebook && it.hit.distance == 0f })
                    }
                    check(dimensionLabelHitDistances(EditorPoint(100_000f, 100_000f),
                        start, end, geometry, placement, scale).isEmpty())
                }
    }

    private data class LabelCenter(val bounds: LabelRect, val scale: Float, val offset: Float, val notebook: Boolean)

    @Test
    fun angleAndCullingPaddingPreserveExistingFormulas() {
        for (dx in listOf(-100f, -1f, 0f, 1f, 100f))
            for (dy in listOf(-100f, -1f, 0f, 1f, 100f))
                check(screenDimensionAngle(dx, dy) == Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat())
        for (density in listOf(1f, 2.625f, 3f))
            for (scale in listOf(0.35f, 1f, 8f))
                for (inline in listOf(false, true))
                    for (width in listOf(null, 80f, 400f)) {
                        val base = dimensionLabelGeometry(density, width, 18f, false, true)
                        val geometry = if (inline) base.centeredOnLine() else base
                        val length = 100f
                        val strokeDensity = 2f * density
                        val handlePadding = 20f * density
                        val expected = maxOf(24f * density, geometry.cullingRadius + 15f) * geometry.cullingScale(scale)
                        val padding = dimensionLabelPadding(geometry, scale, 15f, density)
                        check(expected == padding)
                        val broad = if (inline)
                            length * 0.46f + 3f * padding + handlePadding + 14f * strokeDensity + 2f * density
                            else maxOf(padding, handlePadding, 14f * strokeDensity)
                        check(broad == dimensionBroadPadding(inline, length, padding, handlePadding, strokeDensity, density))
                    }
    }
}
