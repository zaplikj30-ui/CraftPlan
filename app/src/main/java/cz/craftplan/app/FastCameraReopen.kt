package cz.craftplan.app

internal data class FastCameraZoomState(val zoomRatio: Float, val minZoomRatio: Float, val maxZoomRatio: Float)

internal data class FastCameraReopenRoute(
    val cameraId: String,
    val jpeg: FastCameraSize,
    val zoom: FastCameraZoomState,
    val hasFlash: Boolean,
) {
    fun matches(defaultBackCameraId: String?): Boolean = cameraId == defaultBackCameraId
}

/** Main-thread, process-local, one use. Never owns a camera, image, session, or capture identity. */
internal class FastCameraReopenCache {
    private var last: Pair<FastCameraReopenRoute, Long>? = null

    fun remember(route: FastCameraReopenRoute, nowMs: Long) {
        last = route to nowMs
    }

    fun take(continuation: Boolean, enabled: Boolean, nowMs: Long): FastCameraReopenRoute? {
        val (route, at) = last ?: return null
        last = null
        return route.takeIf { continuation && enabled && nowMs - at in 0L..120_000L }
    }
}

internal val fastCameraReopenCache = FastCameraReopenCache()

/** A recent route verified by CameraX and an actually running Camera2 session.
 * The age is not refreshed by direct starts; no persisted data or camera resources. */
internal class FastCameraOpenCache {
    private var last: Pair<FastCameraReopenRoute, Long>? = null

    fun remember(route: FastCameraReopenRoute, nowMs: Long) {
        last = route to nowMs
    }

    fun get(enabled: Boolean, nowMs: Long): FastCameraReopenRoute? {
        val (route, at) = last ?: return null
        if (!enabled || nowMs - at !in 0L..120_000L) {
            invalidate()
            return null
        }
        return route
    }

    fun invalidate() { last = null }
}

internal val fastCameraOpenCache = FastCameraOpenCache()
