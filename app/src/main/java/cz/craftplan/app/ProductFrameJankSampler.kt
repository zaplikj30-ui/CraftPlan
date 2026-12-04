package cz.craftplan.app

import cz.craftplan.app.ProductEditorDiagnosticBuffer.Event

/**
 * One UI-thread sampler per explicit recording. No timings for individual touches
 * are retained in history; approximate action windows live only here in RAM.
 */
internal class ProductFrameJankSampler(private val started: Long) {
    enum class Gesture { PAN, ZOOM }
    private val gestures = Windows()
    private val saves = Windows()
    private val lastReported = LongArray(3) { Long.MIN_VALUE }
    private var saving = false

    fun markGesture(gesture: Gesture, time: Long) {
        if (time >= started) gestures.extend(gesture.ordinal, time, GESTURE_CONTINUITY, RENDER_TAIL)
    }

    fun markSaving(active: Boolean, time: Long) {
        if (active == saving || time < started) return
        saving = active
        if (active) saves.open(0, time, Long.MAX_VALUE) else saves.close(time)
    }

    fun onFrame(vsync: Long, duration: Long, deadline: Long, firstDraw: Boolean): Event? {
        // Unavailable/early or stale reports are never assigned to the new recording.
        if (firstDraw || vsync <= 0 || vsync < started || deadline <= 0 ||
            duration <= deadline || duration > Long.MAX_VALUE - vsync) return null
        // At most the first display interval is used for attribution, not an
        // action that happened much later while the same long frame was finishing.
        val end = vsync + deadline
        val pan = gestures.overlaps(Gesture.PAN.ordinal, vsync, end)
        val zoom = gestures.overlaps(Gesture.ZOOM.ordinal, vsync, end)
        val action = when {
            pan && zoom -> return null
            pan -> 0
            zoom -> 1
            saves.overlaps(0, vsync, end) -> 2
            else -> return null
        }
        val previous = lastReported[action]
        if (previous != Long.MIN_VALUE && (vsync <= previous || vsync - previous < SAMPLE_SPACING)) return null
        lastReported[action] = vsync
        return when (action) {
            0 -> Event.FRAME_LATE_PAN
            1 -> Event.FRAME_LATE_ZOOM
            else -> Event.FRAME_LATE_DURING_SAVE
        }
    }

    private class Windows {
        private val kinds = IntArray(LIMIT) { -1 }
        private val starts = LongArray(LIMIT)
        private val ends = LongArray(LIMIT)
        private var next = 0

        fun open(kind: Int, start: Long, end: Long) {
            kinds[next] = kind
            starts[next] = start
            ends[next] = end
            next = (next + 1) % LIMIT
        }

        fun close(end: Long) {
            ends[(next + LIMIT - 1) % LIMIT] = end
        }

        fun extend(kind: Int, time: Long, gap: Long, tail: Long) {
            val last = (next + LIMIT - 1) % LIMIT
            if (kinds[last] == kind && time >= starts[last] && time - ends[last] <= gap - tail) {
                ends[last] = maxOf(ends[last], time + tail)
            } else {
                open(kind, time, time + tail)
            }
        }

        fun overlaps(kind: Int, start: Long, end: Long): Boolean {
            for (i in kinds.indices) {
                if (kinds[i] == kind && starts[i] < end && ends[i] > start) return true
            }
            return false
        }
    }

    private companion object {
        const val LIMIT = 32
        const val RENDER_TAIL = 32_000_000L
        const val GESTURE_CONTINUITY = 100_000_000L
        const val SAMPLE_SPACING = 250_000_000L
    }
}
