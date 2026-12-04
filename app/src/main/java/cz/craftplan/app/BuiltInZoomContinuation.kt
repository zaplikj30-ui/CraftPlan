package cz.craftplan.app

internal fun validBuiltInZoom(ratio: Float?): Float? = ratio?.takeIf { it.isFinite() && it > 0f }

internal fun carriedCameraZoom(ratio: Float, minimum: Float, maximum: Float): Float? {
    if (validBuiltInZoom(minimum) == null || validBuiltInZoom(maximum) == null || minimum > maximum) return null
    return validBuiltInZoom(ratio)?.coerceIn(minimum, maximum)
}

/** A one-use UI hint. Does not authorize a continuation or take part in photo storage. */
internal class BuiltInZoomContinuation {
    var ratio: Float? = null
        private set

    fun record(builtIn: Boolean, successful: Boolean, ratio: Float?) {
        this.ratio = if (builtIn && successful) validBuiltInZoom(ratio) else null
    }

    fun take(builtIn: Boolean, continuing: Boolean): Float? {
        val carried = ratio
        clear()
        return if (builtIn && continuing) carried else null
    }

    fun clear() { ratio = null }
}
