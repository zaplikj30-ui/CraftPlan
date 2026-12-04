package cz.craftplan.app

import kotlin.math.atan2
import kotlin.math.hypot

internal data class EditorPoint(val x: Float, val y: Float) {
    operator fun minus(other: EditorPoint) = EditorPoint(x - other.x, y - other.y)
    fun distanceTo(other: EditorPoint): Float = hypot(x - other.x, y - other.y)
}

internal enum class DimensionHit {
    START, END, BODY,
}

internal enum class InlineLabelDragMode { LABEL, BODY }

internal const val MIN_INLINE_DRAG_TOLERANCE_DEGREES = 10
internal const val MAX_INLINE_DRAG_TOLERANCE_DEGREES = 40
internal const val DEFAULT_INLINE_DRAG_TOLERANCE_DEGREES = 22

internal fun clampInlineDragTolerance(degrees: Int): Int =
    degrees.coerceIn(MIN_INLINE_DRAG_TOLERANCE_DEGREES, MAX_INLINE_DRAG_TOLERANCE_DEGREES)

/** Resolve only the first meaningful motion, relative to the undirected line axis.
 * Keep the chosen mode for the entire contact; the caller discards it on UP/CANCEL/pinch.
 */
internal fun resolveInlineLabelDrag(
    previous: InlineLabelDragMode?, axis: EditorPoint, delta: EditorPoint,
    threshold: Float, labelsLocked: Boolean,
    toleranceDegrees: Int = DEFAULT_INLINE_DRAG_TOLERANCE_DEGREES,
): InlineLabelDragMode? {
    if (previous != null) return previous
    val motion = hypot(delta.x, delta.y)
    if (!motion.isFinite() || motion <= threshold ||
        !axis.x.isFinite() || !axis.y.isFinite() || (axis.x == 0f && axis.y == 0f)) return null
    if (labelsLocked) return InlineLabelDragMode.BODY
    val along = kotlin.math.abs(axis.x.toDouble() * delta.x + axis.y.toDouble() * delta.y)
    val across = kotlin.math.abs(axis.x.toDouble() * delta.y - axis.y.toDouble() * delta.x)
    // Resolve only once per contact; dot/cross avoid normalizing the axis.
    val tolerance = Math.tan(Math.toRadians(clampInlineDragTolerance(toleranceDegrees).toDouble()))
    return if (across <= along * tolerance) InlineLabelDragMode.LABEL
        else InlineLabelDragMode.BODY
}

/** Screen-space distance to the finite line segment, not to its generous hit zone. */
internal fun distanceToDimensionLine(point: EditorPoint, start: EditorPoint, end: EditorPoint): Float {
    val axis = end - start
    val squared = axis.x * axis.x + axis.y * axis.y
    if (squared <= 0f) return point.distanceTo(start)
    val relative = point - start
    val t = ((relative.x * axis.x + relative.y * axis.y) / squared).coerceIn(0f, 1f)
    return point.distanceTo(EditorPoint(start.x + t * axis.x, start.y + t * axis.y))
}

/** All eligible stroke parts are retained until the shared resolver runs. */
internal data class DimensionStrokeTarget(
    val hit: DimensionHit,
    val distance: Float,
    val centerDistance: Float,
    val direct: Boolean,
    val gripCore: Boolean = false,
)

internal fun dimensionStrokeTargets(
    point: EditorPoint, start: EditorPoint, end: EditorPoint, density: Float, strokeScale: Float = 1f,
    tickScale: Float = 1f,
    bodySpans: List<DimensionLineSpan>? = null,
): List<DimensionStrokeTarget> {
    val axis = end - start
    val length = hypot(axis.x, axis.y)
    if (!length.isFinite() || length <= 0f || !density.isFinite() || density <= 0f) return emptyList()
    val ux = axis.x / length
    val uy = axis.y / length
    val t = ((point.x - start.x) * ux + (point.y - start.y) * uy) / length
    // Direct hits follow the drawn strokes, but keep the established grip core,
    // expanded touch tolerances and endpoint/body partition at device density.
    val strokeDensity = density * strokeScale
    val strokeRadius = strokeDensity
    val tick = dimensionTickHalfLength(strokeDensity, tickScale)
    val arrow = minOf(9f * strokeDensity, length / 4f)
    fun from(center: EditorPoint, along: Float, across: Float) =
        EditorPoint(center.x + ux * along - uy * across, center.y + uy * along + ux * across)
    val result = mutableListOf<DimensionStrokeTarget>()
    fun endpoint(hit: DimensionHit, center: EditorPoint, direction: Float) {
        val centerDistance = point.distanceTo(center)
        // Large display sizes can draw a tick beyond the existing expanded zone.
        // Allow direct hits there, without enlarging the ordinary touch tolerance.
        if (centerDistance >= 31f * density &&
            centerDistance > maxOf(tick, hypot(arrow, arrow / 2f)) + strokeRadius) return
        val distance = minOf(
            distanceToDimensionLine(point, from(center, 0f, -tick), from(center, 0f, tick)),
            distanceToDimensionLine(point, center, from(center, direction * arrow, arrow / 2f)),
            distanceToDimensionLine(point, center, from(center, direction * arrow, -arrow / 2f)),
        )
        if (centerDistance >= 31f * density && distance > strokeRadius) return
        // Keep the visible handle center separate from the broader touch tolerance.
        result += DimensionStrokeTarget(
            hit, distance, centerDistance, distance <= strokeRadius, gripCore = centerDistance <= 4f * density,
        )
    }
    if (t <= 0.27f) endpoint(DimensionHit.START, start, 1f)
    if (t >= 0.73f) endpoint(DimensionHit.END, end, -1f)
    // Inline labels leave a real gap. Do not rank the invisible stroke as a direct hit.
    val lineDistance = bodySpans?.minOfOrNull { span ->
        distanceToDimensionLine(point, from(start, span.start, 0f), from(start, span.end, 0f))
    } ?: if (bodySpans == null) distanceToDimensionLine(point, start, end) else Float.POSITIVE_INFINITY
    if (lineDistance <= 20f * density) {
        result += DimensionStrokeTarget(DimensionHit.BODY, lineDistance, 0f, lineDistance <= strokeRadius)
    }
    return result
}

internal data class LabelHitDistance(val distance: Float, val centerDistance: Float)

/** Distance to a visible rectangle in the label's rotated local coordinates. */
internal fun labelRectangleDistance(
    along: Float, across: Float, left: Float, top: Float, right: Float, bottom: Float,
): LabelHitDistance = LabelHitDistance(
    hypot(maxOf(left - along, along - right, 0f), maxOf(top - across, across - bottom, 0f)),
    hypot(along - (left + right) / 2f, across - (top + bottom) / 2f),
)

/** Baseline label geometry, scaled as a single unit in the Canvas. */
internal data class LabelRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    fun translateY(dy: Float) = copy(top = top + dy, bottom = bottom + dy)
    fun contains(x: Float, y: Float): Boolean = x in left..right && y in top..bottom

    /** Preserve the baseline hit zone and margins while ranking the actual scaled rectangle. */
    fun hit(x: Float, y: Float, scale: Float, touch: LabelRect): LabelHitDistance? {
        val l = left * scale
        val t = top * scale
        val r = right * scale
        val b = bottom * scale
        val expanded = x in (l - (left - touch.left))..(r + (touch.right - right)) &&
            y in (t - (top - touch.top))..(b + (touch.bottom - bottom))
        if (!expanded && !touch.contains(x, y)) return null
        return labelRectangleDistance(x, y, l, t, r, b)
    }
}

internal data class DimensionLabelGeometry(
    val ruler: LabelRect?,
    val text: LabelRect?,
    val notebook: LabelRect?,
    val rulerTouch: LabelRect,
    val textTouch: LabelRect?,
    val notebookTouch: LabelRect?,
) {
    /** Preserve the ruler's 0.8x reference size when labels are 0.6x.
     *  Both now follow the same photo-relative scale at every zoom.
     */
    fun rulerScale(labelScale: Float): Float = labelScale * (4f / 3f)

    /** Screen-pixel offset for adjacent note/notebook, retaining their original gap. */
    fun rulerNeighborOffset(labelScale: Float): Float =
        (ruler?.right ?: 0f) * (rulerScale(labelScale) - labelScale)

    // Includes every baseline corner even when the decoration rotates.
    val cullingRadius: Float = listOfNotNull(ruler, text, notebook).maxOfOrNull {
        hypot(maxOf(kotlin.math.abs(it.left), kotlin.math.abs(it.right)),
            maxOf(kotlin.math.abs(it.top), kotlin.math.abs(it.bottom)))
    } ?: 0f

    /** Conservative scale also covers the shifted neighbors of a larger ruler. */
    fun cullingScale(labelScale: Float): Float =
        maxOf(1f, if (ruler != null) rulerScale(labelScale) else labelScale)

    /** Center each decoration vertically, retaining its original touch margins. */
    fun centeredOnLine(): DimensionLabelGeometry = copy(
        ruler = ruler?.let { it.translateY(-it.centerY) },
        text = text?.let { it.translateY(-it.centerY) },
        notebook = notebook?.let { it.translateY(-it.centerY) },
        rulerTouch = rulerTouch.translateY(-(ruler?.centerY ?: 0f)),
        textTouch = textTouch?.translateY(-(text?.centerY ?: 0f)),
        notebookTouch = notebookTouch?.translateY(-(notebook?.centerY ?: 0f)),
    )

    /** Whole displayed group, in readable-axis screen pixels relative to the label anchor. */
    fun horizontalBounds(scale: Float): Pair<Float, Float> {
        val offset = rulerNeighborOffset(scale)
        val rs = rulerScale(scale)
        val left = minOf(ruler?.let { it.left * rs } ?: Float.POSITIVE_INFINITY,
            text?.let { it.left * scale + offset } ?: Float.POSITIVE_INFINITY,
            notebook?.let { it.left * scale + offset } ?: Float.POSITIVE_INFINITY)
        val right = maxOf(ruler?.let { it.right * rs } ?: Float.NEGATIVE_INFINITY,
            text?.let { it.right * scale + offset } ?: Float.NEGATIVE_INFINITY,
            notebook?.let { it.right * scale + offset } ?: Float.NEGATIVE_INFINITY)
        return if (left.isFinite() && right.isFinite()) left to right else 0f to 0f
    }
}

internal const val MIN_DIMENSION_SIZE_PERCENT = 50
internal const val MAX_DIMENSION_SIZE_PERCENT = 250
internal const val DIMENSION_SIZE_STEP_PERCENT = 5
internal const val DIMENSION_GEOMETRY_BASE_PERCENT = 110
internal const val DIMENSION_LABEL_BASE_PERCENT = 120

/** Old 100% meant the previous default; adopt the newly approved default.
 * Other saved sizes keep their physical appearance as closely as the 5% grid permits.
 */
internal fun rebaseLegacyDimensionSize(value: Int, basePercent: Int): Int {
    val old = dimensionSizePercent(value)
    if (old == 100) return 100
    return dimensionSizePercent((old * 100 + basePercent / 2) / basePercent)
}

internal fun dimensionSizePercent(value: Int): Int =
    ((value.coerceIn(MIN_DIMENSION_SIZE_PERCENT, MAX_DIMENSION_SIZE_PERCENT) +
        DIMENSION_SIZE_STEP_PERCENT / 2) / DIMENSION_SIZE_STEP_PERCENT) * DIMENSION_SIZE_STEP_PERCENT

/** Trial calibration in orientation-independent dp, not bitmap pixels.
 *  Normal phones stay at 100%; interpolate to 115% at 600dp and 130% at 840dp.
 */
internal fun automaticDimensionSizeFactor(smallestWidthDp: Int): Float = when {
    smallestWidthDp <= 480 -> 1f
    smallestWidthDp <= 600 -> 1f + 0.15f * (smallestWidthDp - 480) / 120f
    smallestWidthDp < 840 -> 1.15f + 0.15f * (smallestWidthDp - 600) / 240f
    else -> 1.3f
}

/** Opaque sRGB colors with a precomputed WCAG black/white contrast choice. */
internal enum class DimensionColor(val argb: Int) {
    YELLOW(0xFFF7DC27.toInt()), WHITE(0xFFFFFFFF.toInt()), BLACK(0xFF000000.toInt()),
    RED(0xFFF44336.toInt()), BLUE(0xFF2196F3.toInt()), GREEN(0xFF4CAF50.toInt()),
    ORANGE(0xFFFF9800.toInt()), PINK(0xFFE91E63.toInt());

    val contrastArgb: Int = contrastForDimensionColor(argb)

    companion object {
        fun fromPreference(name: String?, fallback: DimensionColor): DimensionColor =
            entries.firstOrNull { it.name == name } ?: fallback
    }
}

internal fun contrastForDimensionColor(argb: Int): Int {
    fun linear(shift: Int): Double {
        val c = ((argb ushr shift) and 255) / 255.0
        return if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
    }
    val luminance = 0.2126 * linear(16) + 0.7152 * linear(8) + 0.0722 * linear(0)
    return if ((luminance + 0.05) / 0.05 >= 1.05 / (luminance + 0.05))
        0xFF000000.toInt() else 0xFFFFFFFF.toInt()
}

internal enum class DimensionLabelBackground {
    TRANSPARENT, AUTO, BLACK, WHITE;

    fun argb(label: DimensionColor): Int? = when (this) {
        TRANSPARENT -> null
        AUTO -> label.contrastArgb
        BLACK -> 0xFF000000.toInt()
        WHITE -> 0xFFFFFFFF.toInt()
    }

    companion object {
        fun fromPreference(name: String?, legacyTransparent: Boolean): DimensionLabelBackground =
            entries.firstOrNull { it.name == name } ?: if (legacyTransparent) TRANSPARENT else AUTO
    }
}

/** App-wide or temporary per-dimension display preferences, not stored measurement data. */
internal data class DimensionAppearance(
    val inline: Boolean = true,
    val background: DimensionLabelBackground = DimensionLabelBackground.TRANSPARENT,
    val geometryPercent: Int = 100,
    val labelPercent: Int = 100,
    val inlineDragToleranceDegrees: Int = DEFAULT_INLINE_DRAG_TOLERANCE_DEGREES,
    val geometryColor: DimensionColor = DimensionColor.YELLOW,
    val labelColor: DimensionColor = DimensionColor.WHITE,
) {
    fun geometryFactor(automaticFactor: Float): Float =
        automaticFactor * (DIMENSION_GEOMETRY_BASE_PERCENT / 100f) * (dimensionSizePercent(geometryPercent) / 100f)

    fun labelFactor(automaticFactor: Float): Float =
        automaticFactor * (DIMENSION_LABEL_BASE_PERCENT / 100f) * (dimensionSizePercent(labelPercent) / 100f)

    fun resetSizes(): DimensionAppearance = copy(geometryPercent = 100, labelPercent = 100)
}

/** Temporary comparison styles for one open photo. Never part of a document snapshot. */
internal data class DimensionTestAppearances(
    val photoId: PhotoId? = null,
    val values: Map<java.util.UUID, DimensionAppearance> = emptyMap(),
) {
    fun effective(dimension: PhotoDimension, global: DimensionAppearance): DimensionAppearance =
        if (dimension.photoId == photoId) values[dimension.id] ?: global else global

    fun withOverride(dimension: PhotoDimension, value: DimensionAppearance): DimensionTestAppearances =
        DimensionTestAppearances(dimension.photoId,
            (if (photoId == dimension.photoId) values else emptyMap()) + (dimension.id to value))

    fun withoutOverride(dimension: PhotoDimension): DimensionTestAppearances {
        if (dimension.photoId != photoId || dimension.id !in values) return this
        val remaining = values - dimension.id
        return if (remaining.isEmpty()) DimensionTestAppearances() else copy(values = remaining)
    }
}

internal data class DimensionLineSpan(val start: Float, val end: Float)
internal data class DimensionLabelPlacement(
    val distance: Float,
    val bodySpans: List<DimensionLineSpan>?,
    val dragTravel: Float,
    val minLabelT: Float = -0.92f,
    val maxLabelT: Float = 0.92f,
)

/**
 * The same placement is used for painting, culling, touch and manual label movement.
 * All distances are screen pixels along the original start->end axis.
 * For short dimensions the readable right is the default outside side; a manually
 * negative readable label offset selects the left side instead.
 */
internal fun placeDimensionLabel(
    geometry: DimensionLabelGeometry,
    length: Float,
    labelT: Float,
    scale: Float,
    reversed: Boolean,
    inline: Boolean,
    endClearance: Float,
    gap: Float,
): DimensionLabelPlacement {
    val requested = length * (1f + labelT) / 2f
    if (!inline || length <= 0f || !length.isFinite() || scale <= 0f || !scale.isFinite()) {
        return DimensionLabelPlacement(requested, null, length * 0.92f)
    }
    val (left, right) = geometry.horizontalBounds(scale)
    val readableT = if (reversed) -labelT else labelT
    val first = endClearance + gap - left
    val last = length - endClearance - gap - right
    fun original(x: Float) = if (reversed) length - x else x
    fun span(a: Float, b: Float): DimensionLineSpan {
        val x = original(a)
        val y = original(b)
        return DimensionLineSpan(minOf(x, y), maxOf(x, y))
    }
    if (first <= last) {
        val travel = last - first
        val position = first + travel * ((readableT + 0.92f) / 1.84f).coerceIn(0f, 1f)
        return DimensionLabelPlacement(original(position), listOf(
            span(0f, position + left - gap),
            span(position + right + gap, length),
        ), travel)
    }

    // The full label (including visible note, ruler or notebook) stays beyond
    // the endpoint and its unchanged handle. Extend the body up to its near edge.
    val outward = kotlin.math.abs(readableT) * length / 2f
    val position: Float
    val body: DimensionLineSpan
    if (readableT < 0f) {
        val edge = -endClearance - outward
        position = edge - gap - right
        body = span(edge, length)
    } else {
        val edge = length + endClearance + outward
        position = edge + gap - left
        body = span(0f, edge)
    }
    // Do not jump across the whole dimension on a tiny drag crossing zero.
    // Preserve the chosen outside side throughout the manual drag.
    val leftSide = readableT < 0f
    val negativeSide = if (reversed) !leftSide else leftSide
    val minT = if (negativeSide) -0.92f else if (leftSide) 0.0001f else 0f
    val maxT = if (!negativeSide) 0.92f else if (leftSide) -0.0001f else 0f
    return DimensionLabelPlacement(original(position), listOf(body), length * 0.92f, minT, maxT)
}

internal fun dimensionLabelGeometry(
    density: Float, textWidth: Float?, labelHeight: Float, besideRuler: Boolean, notebook: Boolean,
): DimensionLabelGeometry {
    val height = maxOf(36f * density, labelHeight + 12f * density)
    val ruler = if (textWidth == null || besideRuler)
        LabelRect(-14f * density, -17f * density, 14f * density, -7f * density) else null
    val text = textWidth?.let {
        val half = it / 2f + 5f * density
        val center = if (besideRuler) 18f * density + half else 0f
        val bottom = -5f * density
        LabelRect(center - half, bottom - labelHeight - 4f * density, center + half, bottom)
    }
    val notebookRect = if (notebook) {
        val left = (textWidth?.div(2f) ?: (14f * density)) + 10f * density
        LabelRect(left, -24f * density, left + 15f * density, -7f * density)
    } else null
    return DimensionLabelGeometry(
        ruler, text, notebookRect,
        // Ruler only: add 3dp to each touch edge, never to the visible marker.
        LabelRect(-27f * density, -height - 3f * density, 27f * density, density),
        text?.let { LabelRect(it.left - 3f * density, -height, it.right + 3f * density, -2f * density) },
        notebookRect?.let { LabelRect(it.left - 8f * density, -32f * density, it.right + 8f * density, density) },
    )
}

internal fun PhotoDimension.move(hit: DimensionHit, du: Float, dv: Float): PhotoDimension {
    val movedStart = if (hit == DimensionHit.END) start else start.shift(du, dv) ?: return this
    val movedEnd = if (hit == DimensionHit.START) end else end.shift(du, dv) ?: return this
    return if (movedStart == movedEnd) this else copy(start = movedStart, end = movedEnd)
}

internal fun PhotoDimension.shiftLabel(axis: EditorPoint, delta: EditorPoint, locked: Boolean): PhotoDimension {
    if (locked) return this
    val lengthSquared = axis.x.toDouble() * axis.x + axis.y.toDouble() * axis.y
    val projected = (delta.x.toDouble() * axis.x + delta.y.toDouble() * axis.y) / lengthSquared
    if (!projected.isFinite()) return this
    val updated = (labelT + 2.0 * projected).coerceIn(-0.92, 0.92).toFloat()
    return if (updated == labelT) this else copy(labelT = updated)
}

/** Match manual movement to the available travel without changing stored anchor semantics. */
internal fun PhotoDimension.shiftPlacedLabel(
    axis: EditorPoint, delta: EditorPoint, locked: Boolean, placement: DimensionLabelPlacement,
): PhotoDimension {
    if (locked) return this
    val length = hypot(axis.x, axis.y)
    if (length <= 0f || placement.dragTravel <= 0f) return this
    val ratio = placement.dragTravel / (0.92f * length)
    val moved = shiftLabel(EditorPoint(axis.x * ratio, axis.y * ratio), delta, false)
    if (moved == this) return this
    val limited = moved.labelT.coerceIn(placement.minLabelT, placement.maxLabelT)
    return if (limited == labelT) this else moved.copy(labelT = limited)
}

private fun PhotoAnchor.shift(du: Float, dv: Float): PhotoAnchor? {
    val x = u + du
    val y = v + dv
    return if (x.isFinite() && y.isFinite()) PhotoAnchor(x, y) else null
}

/** A pointer sequence belongs to its original DOWN and stays pinch-only until it ends. */
internal class EditorTouchStream {
    var downTime: Long? = null
        private set
    var pinchOnly = false
        private set

    fun begin(time: Long) {
        downTime = time
        pinchOnly = false
    }

    fun accepts(time: Long, cancel: Boolean = false): Boolean {
        val start = downTime ?: return false
        // ViewGroup can synthesize CANCEL with the current time as its down time.
        return if (cancel) time >= start else time == start
    }

    fun beginPinch(cancelPreview: () -> Unit) {
        if (downTime == null || pinchOnly) return
        pinchOnly = true
        cancelPreview()
    }

    fun end() {
        downTime = null
        pinchOnly = false
    }
}

internal fun readableAngle(axis: EditorPoint): Float =
    readableDegrees(Math.toDegrees(atan2(axis.y.toDouble(), axis.x.toDouble())).toFloat())

internal fun readableDegrees(degrees: Float): Float = when {
    degrees > 90f -> degrees - 180f
    degrees <= -90f -> degrees + 180f
    else -> degrees
}

/** Conservative screen bounds; an intersection can be a false positive, never a clipped decoration. */
internal fun boundsMayBeVisible(
    x1: Float, y1: Float, x2: Float, y2: Float, padding: Float, width: Int, height: Int,
): Boolean =
    maxOf(x1, x2) + padding >= 0f && minOf(x1, x2) - padding <= width &&
        maxOf(y1, y2) + padding >= 0f && minOf(y1, y2) - padding <= height

internal fun magnifierOnRight(x: Float, width: Int, previous: Boolean?): Boolean = when {
    x < width * 0.45f -> true
    x > width * 0.55f -> false
    else -> previous ?: (x <= width / 2f)
}

internal fun passesDragThreshold(down: EditorPoint, current: EditorPoint, threshold: Float): Boolean =
    down.distanceTo(current) > threshold

/** A short stroke can be deliberately dragged without first leaving its entire hit region. */
internal fun dimensionDragThreshold(span: Float, density: Float, usualThreshold: Float): Float =
    (span * 0.2f).coerceIn(3f * density, usualThreshold)

/** Screen-space dot grid phase following the workspace offset in either direction. */
internal fun workspaceGridOffset(workspaceOffset: Float, spacing: Float): Float {
    if (!workspaceOffset.isFinite() || !spacing.isFinite() || spacing <= 0f) return 0f
    return ((workspaceOffset % spacing) + spacing) % spacing
}

/** Inset the opaque bitmap footprint so edge filtering and partly visible dots stay unchanged. */
internal class WorkspaceGridOcclusion(
    left: Float, top: Float, right: Float, bottom: Float, inset: Float, opaque: Boolean,
) {
    private val innerLeft = left + inset
    private val innerTop = top + inset
    private val innerRight = right - inset
    private val innerBottom = bottom - inset
    private val enabled = opaque && inset.isFinite() && inset >= 0f &&
        innerLeft.isFinite() && innerTop.isFinite() && innerRight.isFinite() && innerBottom.isFinite() &&
        innerLeft <= innerRight && innerTop <= innerBottom

    fun covers(x: Float, y: Float): Boolean = enabled &&
        x >= innerLeft && x <= innerRight && y >= innerTop && y <= innerBottom

    fun coversViewport(width: Int, height: Int): Boolean = width > 0 && height > 0 &&
        covers(0f, 0f) && covers(width.toFloat(), height.toFloat())
}

/** Same narrow edge zone for drawing and editing, in either orientation. */
internal fun verticalAutoPanEdgeSize(height: Int, density: Float): Float {
    if (height <= 0 || !density.isFinite() || density <= 0f) return 0f
    return minOf(height / 2f, 48f * density)
}

/** Both drawing and endpoint editing use the measured fixed toolbar as their lower edge. */
internal fun verticalAutoPanSpeed(
    y: Float, height: Int, safeTopPx: Int, fixedToolbarTopPx: Int?, density: Float,
): Float {
    val top = safeTopPx.coerceIn(0, height.coerceAtLeast(0))
    val bottom = (fixedToolbarTopPx ?: height).coerceIn(top, height.coerceAtLeast(top))
    val usableHeight = bottom - top
    val edge = verticalAutoPanEdgeSize(usableHeight, density)
    return edgePanSpeed(y - top, usableHeight, edge, 440f * density)
}

/** Signed camera speed. The photo moves toward the middle of the view. */
internal fun edgePanSpeed(position: Float, size: Int, edgeSize: Float, maxSpeed: Float): Float {
    val edge = minOf(edgeSize, size / 2f)
    if (edge <= 0f || !position.isFinite()) return 0f
    val near = ((edge - position) / edge).coerceIn(0f, 1f)
    val far = ((position - (size - edge)) / edge).coerceIn(0f, 1f)
    return (near - far) * maxSpeed
}

private fun dimensionTickHalfLength(strokeDensity: Float, tickScale: Float): Float =
    11f * strokeDensity * tickScale

/** Visual ring encloses the same tick geometry including its square outline caps.
 *  The 2.2dp margin is a 1.5dp clear gap plus half the 1.4dp ring stroke.
 *  This is deliberately not used by hit testing.
 */
internal fun dimensionHandleRadius(
    density: Float, strokeScale: Float, tickScale: Float, outlineWidth: Float,
): Float {
    val strokeDensity = density * strokeScale
    val halfOutline = outlineWidth * strokeDensity / 2f
    return hypot(dimensionTickHalfLength(strokeDensity, tickScale) + halfOutline, halfOutline) + 2.2f * density
}

/** Seven independent segments in the same order as the individually drawn strokes. */
internal fun writeDimensionSegments(segments: FloatArray, length: Float, density: Float, tickScale: Float = 1f) {
    val tick = dimensionTickHalfLength(density, tickScale)
    val arrow = minOf(9f * density, length / 4f)
    val wing = arrow / 2f
    fun line(offset: Int, x1: Float, y1: Float, x2: Float, y2: Float) {
        segments[offset] = x1
        segments[offset + 1] = y1
        segments[offset + 2] = x2
        segments[offset + 3] = y2
    }
    line(0, 0f, 0f, length, 0f)
    line(4, 0f, -tick, 0f, tick)
    line(8, length, -tick, length, tick)
    line(12, 0f, 0f, arrow, -wing)
    line(16, length, 0f, length - arrow, -wing)
    line(20, 0f, 0f, arrow, wing)
    line(24, length, 0f, length - arrow, wing)
}
