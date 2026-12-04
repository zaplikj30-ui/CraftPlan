package cz.craftplan.app

import kotlin.math.abs

internal fun fastCameraZoomSupported(ratio: Float, minimum: Float?, maximum: Float?): Boolean =
    minimum != null && maximum != null && minimum > 0f && maximum.isFinite() &&
        ratio.isFinite() && ratio in minimum..maximum

/** A repeating capture result is proof only for the request that actually set this ratio. */
internal data class FastCameraZoomProof(val generation: Long, val ratio: Float, val issuedAtNs: Long) {
    fun accepts(generation: Long, sensorNs: Long, reported: Float?): Boolean =
        generation == this.generation && sensorNs >= issuedAtNs && matchesRatio(reported)

    fun matchesRatio(reported: Float?): Boolean =
        reported != null && reported.isFinite() && reported > 0f &&
            abs(reported - ratio) <= Math.ulp(ratio) * 2f
}

/** After observing a logical-camera lens switch, never reuse frames from an older lens epoch. */
internal class FastCameraPhysicalRoute {
    private var activeId: String? = null
    private var activeSinceNs = 0L
    private var lastObservedNs = 0L

    fun observe(sensorNs: Long, id: String?) {
        if (id == null || sensorNs <= lastObservedNs) return
        lastObservedNs = sensorNs
        if (id != activeId) {
            activeId = id
            activeSinceNs = sensorNs
        }
    }

    fun matches(sensorNs: Long, id: String?): Boolean =
        activeId == null || (id == activeId && sensorNs >= activeSinceNs)
}
