package cz.craftplan.app

/**
 * F39 memory-only core. All calls belong to one owner thread (the future editor UI
 * session). No sinks, coroutines, editor references or arbitrary event payloads.
 */
internal class ProductEditorDiagnosticBuffer(
    private val nowNanos: () -> Long = System::nanoTime,
) {
    // Append only: ordinals are part of the private history v1 format.
    enum class Event {
        EDITOR_OPENED, EDITOR_CLOSED, UNDO_APPLIED, REDO_APPLIED, DIMENSION_CHANGED,
        SAVE_STARTED, SAVE_CONFIRMED, SAVE_FAILED, FRAME_LATE_PAN, FRAME_LATE_ZOOM, FRAME_LATE_DURING_SAVE;

        val isLateFrame get() = this == FRAME_LATE_PAN || this == FRAME_LATE_ZOOM || this == FRAME_LATE_DURING_SAVE
    }

    data class FrameTiming(val durationNanos: Long, val deadlineNanos: Long) {
        init { require(deadlineNanos > 0 && durationNanos > deadlineNanos) }
        val overrunNanos get() = durationNanos - deadlineNanos
    }

    data class Sample(val event: Event, val elapsedNanos: Long, val frameTiming: FrameTiming? = null) {
        init { require(frameTiming == null || event.isLateFrame) }
    }

    private class Session(val startedAt: Long) {
        val events = arrayOfNulls<Event>(CAPACITY)
        val times = LongArray(CAPACITY)
        val frameTimings = arrayOfNulls<FrameTiming>(CAPACITY)
        var next = 0
        var size = 0
        var dropped = 0L
    }

    private var session: Session? = null
    var faulted = false
        private set
    val isRecording get() = session != null

    /** Call only on explicit start, never as part of opening or saving a document. */
    fun start() {
        if (session != null || faulted) return
        isolate { session = Session(nowNanos()) }
    }

    fun stop() {
        session = null
        faulted = false
    }

    fun record(event: Event, atNanos: Long? = null, frameTiming: FrameTiming? = null) {
        val active = session ?: return
        isolate {
            val elapsed = ((atNanos ?: nowNanos()) - active.startedAt).coerceAtLeast(0)
            active.events[active.next] = event
            active.times[active.next] = elapsed
            active.frameTimings[active.next] = frameTiming.takeIf { event.isLateFrame }
            active.next = (active.next + 1) % CAPACITY
            if (active.size < CAPACITY) active.size++ else active.dropped++
        }
    }

    /** Copies only on explicit inspection, never in the recording path. */
    fun snapshot(): List<Sample> {
        val active = session ?: return emptyList()
        return List(active.size) { offset ->
            val index = (active.next - active.size + offset + CAPACITY) % CAPACITY
            Sample(checkNotNull(active.events[index]), active.times[index], active.frameTimings[index])
        }
    }

    fun capture(): ProductDiagnosticCapture? = session?.let { active ->
        ProductDiagnosticCapture(snapshot().sortedBy(Sample::elapsedNanos), active.dropped)
    }

    private inline fun isolate(block: () -> Unit) {
        try {
            block()
        } catch (_: RuntimeException) {
            session = null
            faulted = true
        }
    }

    companion object {
        const val CAPACITY = 128
    }
}
