package cz.craftplan.app

import java.util.ArrayDeque
/** Aggregate-only, main-thread probe. No document IDs, text, coordinates or media. */
internal enum class ProbeScope { PHOTO, SYNTHETIC, CLOSED }
internal enum class ProbePhase { IDLE, PAN, ZOOM, OTHER, UNKNOWN }

internal class EditorPerformanceProbe(private val now: () -> Long = System::nanoTime) {
    private class Timing {
        var count = 0L
        var total = 0L
        var max = 0L
        var deadlines = 0L
        var misses = 0L

        fun add(ns: Long, deadline: Long = -1) {
            if (ns <= 0) return
            count++
            total += ns
            max = maxOf(max, ns)
            if (deadline > 0) {
                deadlines++
                if (ns >= deadline) misses++
            }
        }

        fun report() = "samples=$count mean_ms=${if (count > 0) total / count.toDouble() / 1e6 else "NA"}" +
            " max_ms=${if (count > 0) max / 1e6 else "NA"} deadlines=$deadlines misses=${if (deadlines > 0) misses else "NA"}"
    }

    private class SampleRange {
        var count = 0L
        private var first = 0L
        private var last = 0L
        private var max = 0L

        fun add(value: Long) {
            if (value < 0) return
            if (count == 0L) first = value
            count++
            last = value
            max = maxOf(max, value)
        }

        fun report() = if (count == 0L) "NA" else "samples=$count first=$first last=$last sampled_max=$max"
    }

    private data class Marker(val time: Long, val phase: ProbePhase)

    private class Session(
        val id: Long, val scope: ProbeScope, val mode: DimensionTextMode?, val started: Long,
        val performance: Boolean, val memory: Boolean, val initialCount: Int,
    ) {
        var ended: Long? = null
        var lastCount = initialCount
        var maxCount = initialCount
        val markers = ArrayDeque<Marker>().apply { addLast(Marker(started, ProbePhase.IDLE)) }
        val cpu = ProbePhase.entries.associateWith { Timing() }
        val window = ProbePhase.entries.associateWith { Timing() }
        val windowAll = Timing()
        var listener: Boolean? = null
        var lostCallbacks = 0L
        var msdf = 0L
        var canvas = 0L
        var maxEntries = 0
        val meshes = SampleRange()
        val atlas = SampleRange()
        val pss = SampleRange()
        val javaHeap = SampleRange()
        val nativeHeap = SampleRange()
    }

    private val sessions = ArrayDeque<Session>()
    private var current: Session? = null
    private var serial = 0L
    private var discarded = 0L
    val hasResults get() = sessions.isNotEmpty()

    fun start(scope: ProbeScope, mode: DimensionTextMode?, performance: Boolean, memory: Boolean, count: Int): Long {
        stop()
        if (!performance && !memory) return 0L
        val session = Session(++serial, scope, mode, now(), performance, memory, count)
        if (sessions.size >= 32) {
            sessions.removeFirst()
            discarded++
        }
        sessions.addLast(session)
        current = session
        return session.id
    }

    fun stop() {
        current?.ended = now()
        current = null
    }

    fun clear() {
        stop()
        sessions.clear()
        discarded = 0
    }

    private fun active(id: Long) = current?.takeIf { it.id == id }

    fun phase(id: Long, phase: ProbePhase, time: Long = now()) {
        val session = active(id) ?: return
        if (!session.performance || time < session.started || session.markers.last().phase == phase) return
        if (session.markers.size >= 256) session.markers.removeFirst()
        session.markers.addLast(Marker(time, phase))
    }

    fun draw(id: Long, mode: DimensionTextMode, phase: ProbePhase, start: Long, duration: Long,
             count: Int, hits: Int, canvasDraws: Int, entries: Int, meshBytes: Int, atlasBytes: Int) {
        val session = active(id) ?: return
        if (session.mode != mode || start < session.started) return
        session.lastCount = count
        session.maxCount = maxOf(session.maxCount, count)
        session.maxEntries = maxOf(session.maxEntries, entries)
        session.meshes.add(meshBytes.toLong())
        session.atlas.add(atlasBytes.toLong())
        if (!session.performance) return
        session.cpu.getValue(phase).add(duration)
        session.msdf += hits
        session.canvas += canvasDraws
    }

    fun listener(id: Long, available: Boolean) { active(id)?.listener = available }

    fun frame(id: Long, total: Long, deadline: Long, dropped: Int, vsync: Long) {
        val session = active(id) ?: return
        if (!session.performance || (vsync > 0 && vsync < session.started)) return
        session.lostCallbacks += dropped.coerceAtLeast(0)
        if (total <= 0) return
        session.windowAll.add(total, deadline)
        // Intended vsync is not presentation time. Associate with the last input
        // phase at that time; late callbacks older than the bounded history are UNKNOWN.
        val phase = if (vsync <= 0) ProbePhase.UNKNOWN else
            session.markers.lastOrNull { it.time <= vsync }?.phase ?: ProbePhase.UNKNOWN
        session.window.getValue(phase).add(total, deadline)
    }

    fun memory(id: Long, pssKb: Long, javaBytes: Long, nativeBytes: Long) {
        val session = active(id) ?: return
        if (!session.memory) return
        session.pss.add(pssKb)
        session.javaHeap.add(javaBytes)
        session.nativeHeap.add(nativeBytes)
    }

    fun export(): String = buildString {
        appendLine("CraftPlan editor performance aggregates v1")
        appendLine("discarded_old_sessions=$discarded max_retained_sessions=32")
        appendLine("CPU=onDraw elapsed; window=activity FrameMetrics, not presentation. Gesture attribution uses intended vsync and input phase; UNKNOWN when unavailable.")
        appendLine("Memory values are sampled estimates, not true peaks. PSS and heap figures overlap and must not be added. GPU memory=NA. Mesh charged bytes exclude temporary/native/GPU copies.")
        for (s in sessions) {
            appendLine("session=${s.id} scope=${s.scope.name} mode=${s.mode?.name ?: "NA"} performance=${s.performance} ram=${s.memory} duration_ms=${((s.ended ?: now()) - s.started).coerceAtLeast(0) / 1_000_000} count_initial=${s.initialCount} count_last=${s.lastCount} count_max=${s.maxCount}")
            if (s.performance) {
                appendLine("window listener=${s.listener ?: "NA"} lost_callbacks=${s.lostCallbacks} ${s.windowAll.report()}")
                for (p in ProbePhase.entries) {
                    appendLine("cpu_${p.name} ${s.cpu.getValue(p).report()}")
                    appendLine("window_${p.name} ${s.window.getValue(p).report()}")
                }
                appendLine("text_draws msdf=${s.msdf} canvas=${s.canvas}")
            }
            appendLine("cache_entries_max=${s.maxEntries} mesh_charged_bytes ${s.meshes.report()} atlas_bytes ${s.atlas.report()}")
            appendLine("pss_kb ${s.pss.report()}")
            appendLine("java_heap_bytes ${s.javaHeap.report()}")
            appendLine("native_heap_bytes ${s.nativeHeap.report()}")
        }
    }
}
