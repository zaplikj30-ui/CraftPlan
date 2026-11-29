package cz.craftplan.app

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Shortest equivalent icon rotation in the current display coordinate space. */
internal fun nearestCameraIconRotation(previous: Int, physicalDegrees: Int, displayDegrees: Int): Int {
    val relative = physicalDegrees - displayDegrees
    val delta = Math.floorMod(relative - Math.floorMod(previous, 360) + 180, 360) - 180
    return previous + delta
}

/**
 * Clockwise angle of screen-up in the device's natural coordinates. Use the projection
 * of gravity onto the screen, which is independent of heading. When the screen is
 * within 30° of horizontal the projection is too small to reliably choose an edge.
 */
internal fun cameraGravityRoll(x: Float, y: Float, z: Float): Float? {
    if (!x.isFinite() || !y.isFinite() || !z.isFinite()) return null
    val planar = hypot(x.toDouble(), y.toDouble())
    val magnitude = hypot(planar, z.toDouble())
    if (magnitude == 0.0 || planar < magnitude * 0.5) return null
    return Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat()
}

/** A 3° margin past the 45° midpoint prevents oscillation without delaying a valid turn. */
internal fun confirmedCameraDirection(previous: Int, roll: Float?): Int {
    if (roll == null) return previous
    val distance = abs((roll - previous + 540f) % 360f - 180f)
    if (distance < 48f) return previous
    return Math.floorMod((roll / 90f).roundToInt() * 90, 360)
}
