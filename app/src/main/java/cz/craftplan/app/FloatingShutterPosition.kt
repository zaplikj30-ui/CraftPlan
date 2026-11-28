package cz.craftplan.app

internal const val CAMERA_FLOATING_SHUTTER_DP = 64f

/** Normalized position of the button's top-left in the available viewfinder travel.
 * These are UI coordinates only, never photo/measurement data.
 */
internal data class FloatingShutterPosition private constructor(val x: Float, val y: Float) {
    companion object {
        fun normalized(x: Float, y: Float): FloatingShutterPosition =
            FloatingShutterPosition(
                if (x.isFinite()) x.coerceIn(0f, 1f) else .18f,
                if (y.isFinite()) y.coerceIn(0f, 1f) else .72f,
            )
    }

    fun move(dx: Float, dy: Float, travelX: Float, travelY: Float): FloatingShutterPosition =
        normalized(
            if (travelX > 0f && dx.isFinite()) x + dx / travelX else x,
            if (travelY > 0f && dy.isFinite()) y + dy / travelY else y,
        )
}

internal enum class FloatingShutterAction { CAPTURE, MOVE, NONE }

/** One pointer sequence has exactly one outcome, even if dragged back to its start. */
internal class FloatingShutterGesture(
    start: FloatingShutterPosition,
    private val touchSlop: Float,
    private val travelX: Float,
    private val travelY: Float,
) {
    var position = start
        private set
    var dragged = false
        private set
    private var cancelled = false
    private var finished = false
    private var pendingX = 0f
    private var pendingY = 0f

    fun move(dx: Float, dy: Float) {
        if (cancelled || finished) return
        if (!dx.isFinite() || !dy.isFinite()) {
            cancel()
            return
        }
        if (!dragged) {
            pendingX += dx
            pendingY += dy
            if (kotlin.math.hypot(pendingX, pendingY) <= touchSlop) return
            dragged = true
            position = position.move(pendingX, pendingY, travelX, travelY)
        } else {
            position = position.move(dx, dy, travelX, travelY)
        }
    }

    fun cancel() { cancelled = true }

    fun finish(shortTap: Boolean): FloatingShutterAction {
        if (finished) return FloatingShutterAction.NONE
        finished = true
        return when {
            cancelled -> FloatingShutterAction.NONE
            dragged -> FloatingShutterAction.MOVE
            shortTap -> FloatingShutterAction.CAPTURE
            else -> FloatingShutterAction.NONE
        }
    }
}
