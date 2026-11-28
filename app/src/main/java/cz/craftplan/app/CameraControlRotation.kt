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
