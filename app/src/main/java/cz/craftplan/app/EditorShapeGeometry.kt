package cz.craftplan.app

import kotlin.math.abs
import kotlin.math.withSign

internal enum class ShapeKind { RECTANGLE, SQUARE }

internal enum class ShapeCorner { TOP_LEFT, TOP_RIGHT, BOTTOM_RIGHT, BOTTOM_LEFT }

@ConsistentCopyVisibility
internal data class ShapeOutline private constructor(val topLeft: PhotoAnchor, val bottomRight: PhotoAnchor) {
    init {
        require(topLeft.u < bottomRight.u && topLeft.v < bottomRight.v)
    }

    val corners: List<PhotoAnchor> get() = ShapeCorner.entries.map(::corner)

    fun corner(which: ShapeCorner): PhotoAnchor = when (which) {
        ShapeCorner.TOP_LEFT -> topLeft
        ShapeCorner.TOP_RIGHT -> PhotoAnchor(bottomRight.u, topLeft.v)
        ShapeCorner.BOTTOM_RIGHT -> bottomRight
        ShapeCorner.BOTTOM_LEFT -> PhotoAnchor(topLeft.u, bottomRight.v)
    }

    fun translate(du: Float, dv: Float): ShapeOutline? {
        val left = safeAnchor(topLeft.u.toDouble() + du, topLeft.v.toDouble() + dv) ?: return null
        val right = safeAnchor(bottomRight.u.toDouble() + du, bottomRight.v.toDouble() + dv) ?: return null
        return between(left, right)
    }

    companion object {
        internal fun between(a: PhotoAnchor, b: PhotoAnchor): ShapeOutline? {
            if (a.u == b.u || a.v == b.v) return null
            return ShapeOutline(PhotoAnchor(minOf(a.u, b.u), minOf(a.v, b.v)),
                PhotoAnchor(maxOf(a.u, b.u), maxOf(a.v, b.v)))
        }
    }
}

/** Drawing geometry only. Canonical display-axis photo dimensions determine the
 * raster aspect ratio, not the physical length or area of a photographed object. */
internal class PhotoShapeGeometry(private val width: Int, private val height: Int) {
    init {
        require(width > 0 && height > 0)
    }

    fun outline(kind: ShapeKind, fixed: PhotoAnchor, dragged: PhotoAnchor): ShapeOutline? {
        val du = dragged.u.toDouble() - fixed.u
        val dv = dragged.v.toDouble() - fixed.v
        if (du == 0.0 || dv == 0.0) return null
        if (kind == ShapeKind.RECTANGLE) return ShapeOutline.between(fixed, dragged)
        val side = maxOf(abs(du) * width, abs(dv) * height)
        val squareCorner = safeAnchor(fixed.u + (side / width).withSign(du),
            fixed.v + (side / height).withSign(dv)) ?: return null
        return ShapeOutline.between(fixed, squareCorner)
    }

    fun resize(kind: ShapeKind, original: ShapeOutline, corner: ShapeCorner, dragged: PhotoAnchor): ShapeOutline? {
        val opposite = ShapeCorner.entries[(corner.ordinal + 2) % ShapeCorner.entries.size]
        return outline(kind, original.corner(opposite), dragged)
    }
}

private fun safeAnchor(u: Double, v: Double): PhotoAnchor? {
    val x = u.toFloat()
    val y = v.toFloat()
    return if (x.isFinite() && y.isFinite()) PhotoAnchor(x, y) else null
}
