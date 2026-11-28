package cz.craftplan.app

/** Shortest equivalent icon rotation in the current display coordinate space.
 * Both physical and display rotation are Surface rotations expressed in degrees.
 * No preview transform, camera target rotation, or photo data is changed here.
 */
internal fun nearestCameraIconRotation(previous: Int, physicalDegrees: Int, displayDegrees: Int): Int {
    val relative = physicalDegrees - displayDegrees
    val delta = Math.floorMod(relative - Math.floorMod(previous, 360) + 180, 360) - 180
    return previous + delta
}

// A UI-only dead band around the 45-degree quadrant boundary. Raw Android
// orientation is opposite in sign to Surface rotation. Unknown/flat samples
// never change the confirmed orientation.
internal const val CAMERA_ICON_ROTATION_CONFIRM_MS = 250L
private const val CAMERA_ICON_ROTATION_THRESHOLD_DEG = 60

internal fun cameraIconOrientationCandidate(previousSurfaceDegrees: Int, rawDegrees: Int): Int? {
    if (rawDegrees !in 0..359) return null
    val surface = Math.floorMod(-rawDegrees, 360)
    val distance = kotlin.math.abs(Math.floorMod(surface - previousSurfaceDegrees + 180, 360) - 180)
    if (distance < CAMERA_ICON_ROTATION_THRESHOLD_DEG) return previousSurfaceDegrees
    return ((surface + 45) / 90 * 90) % 360
}

/** State for the UI listener; the caller confirms only after the same candidate
 * has remained pending for the full dwell time on the main looper.
 * Neither this filter nor the timer changes the camera capture target rotation.
 */
internal class CameraIconOrientationFilter {
    var confirmedDegrees: Int? = null
        private set
    var pendingDegrees: Int? = null
        private set

    fun reset() {
        confirmedDegrees = null
        pendingDegrees = null
    }

    /** Returns true exactly when the caller must cancel/restart its pending timer. */
    fun observe(rawDegrees: Int, displayDegrees: Int): Boolean {
        val base = confirmedDegrees ?: displayDegrees
        val candidate = cameraIconOrientationCandidate(base, rawDegrees)
        if (confirmedDegrees == null && candidate == base) confirmedDegrees = base
        val next = candidate?.takeIf { it != base }
        val changed = next != pendingDegrees
        pendingDegrees = next
        return changed
    }

    fun confirm(): Boolean {
        val next = pendingDegrees ?: return false
        confirmedDegrees = next
        pendingDegrees = null
        return true
    }
}
