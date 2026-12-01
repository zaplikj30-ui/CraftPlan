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

        fun add(ns: Long, deadline: Long = -1, includeZero: Boolean = false) {
            if (ns < 0 || (ns == 0L && !includeZero)) return
            count++
            total += ns
            max = maxOf(max, ns)
            if (deadline > 0) {
                deadlines++
                if (ns >= deadline) misses++
            }
        }

        fun durationReport() = "samples=$count mean_ms=${if (count > 0) total / count.toDouble() / 1e6 else "NA"}" +
            " max_ms=${if (count > 0) max / 1e6 else "NA"}"

        fun report() = durationReport() + " deadlines=$deadlines misses=${if (deadlines > 0) misses else "NA"}"
    }

    // Fixed-size aggregates, allocated once per session, not per callback.
    private class FrameStages {
        private val gpu = Timing()
        private val uiWait = Timing()
        private val input = Timing()
        private val animation = Timing()
        private val layout = Timing()
        private val draw = Timing()
        private val sync = Timing()
        private val command = Timing()
        private val swap = Timing()

        fun add(gpuNs: Long, uiWaitNs: Long, inputNs: Long, animationNs: Long, layoutNs: Long,
                drawNs: Long, syncNs: Long, commandNs: Long, swapNs: Long) {
            // Android reports -1 for unavailable metrics; zero is a valid duration.
            gpu.add(gpuNs, includeZero = true)
            uiWait.add(uiWaitNs, includeZero = true)
            input.add(inputNs, includeZero = true)
            animation.add(animationNs, includeZero = true)
            layout.add(layoutNs, includeZero = true)
            draw.add(drawNs, includeZero = true)
            sync.add(syncNs, includeZero = true)
            command.add(commandNs, includeZero = true)
            swap.add(swapNs, includeZero = true)
        }

        fun appendReport(out: StringBuilder, scope: String) {
            out.appendLine("gpu_$scope ${gpu.durationReport()}")
            out.appendLine("ui_wait_$scope ${uiWait.durationReport()}")
            out.appendLine("input_$scope ${input.durationReport()}")
            out.appendLine("animation_$scope ${animation.durationReport()}")
            out.appendLine("layout_$scope ${layout.durationReport()}")
            out.appendLine("display_list_draw_$scope ${draw.durationReport()}")
            out.appendLine("render_sync_$scope ${sync.durationReport()}")
            out.appendLine("command_issue_$scope ${command.durationReport()}")
            out.appendLine("swap_buffers_$scope ${swap.durationReport()}")
        }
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
        val msdfRange: MsdfTextRange?, val zoomLimit: EditorZoomLimit?,
    ) {
        var ended: Long? = null
        var lastCount = initialCount
        var maxCount = initialCount
        val markers = ArrayDeque<Marker>().apply { addLast(Marker(started, ProbePhase.IDLE)) }
        val cpu = ProbePhase.entries.associateWith { Timing() }
        val window = ProbePhase.entries.associateWith { Timing() }
        val windowAll = Timing()
        val stages = ProbePhase.entries.associateWith { FrameStages() }
        val stagesAll = FrameStages()
        val renderAll = if (performance) EditorRenderDetails() else null
        val renderByPhase = if (performance) ProbePhase.entries.associateWith { EditorRenderDetails() } else null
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
        val graphics = SampleRange()
    }

    private val sessions = ArrayDeque<Session>()
    private var current: Session? = null
    private var serial = 0L
    private var discarded = 0L
    val hasResults get() = sessions.isNotEmpty()

    fun start(scope: ProbeScope, mode: DimensionTextMode?, performance: Boolean, memory: Boolean, count: Int,
              msdfRange: MsdfTextRange? = null, zoomLimit: EditorZoomLimit? = null): Long {
        stop()
        if (!performance && !memory) return 0L
        val session = Session(++serial, scope, mode, now(), performance, memory, count, msdfRange, zoomLimit)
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

    fun renderDetailsEnabled(id: Long, mode: DimensionTextMode): Boolean =
        active(id)?.let { it.performance && it.mode == mode } == true

    fun draw(id: Long, mode: DimensionTextMode, phase: ProbePhase, start: Long, duration: Long,
             count: Int, hits: Int, canvasDraws: Int, entries: Int, meshBytes: Int, atlasBytes: Int,
             details: EditorRenderDetails? = null) {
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
        if (details != null) {
            session.renderAll?.add(details)
            session.renderByPhase?.getValue(phase)?.add(details)
        }
    }

    fun listener(id: Long, available: Boolean) { active(id)?.listener = available }

    fun frame(id: Long, total: Long, deadline: Long, dropped: Int, vsync: Long,
              gpuNs: Long = -1, uiWaitNs: Long = -1, inputNs: Long = -1, animationNs: Long = -1,
              layoutNs: Long = -1, drawNs: Long = -1, syncNs: Long = -1, commandNs: Long = -1,
              swapNs: Long = -1) {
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
        session.stagesAll.add(gpuNs, uiWaitNs, inputNs, animationNs, layoutNs, drawNs, syncNs, commandNs, swapNs)
        session.stages.getValue(phase).add(gpuNs, uiWaitNs, inputNs, animationNs, layoutNs, drawNs, syncNs, commandNs, swapNs)
    }

    fun memory(id: Long, pssKb: Long, javaBytes: Long, nativeBytes: Long, graphicsKb: Long = -1) {
        val session = active(id) ?: return
        if (!session.memory) return
        session.pss.add(pssKb)
        session.javaHeap.add(javaBytes)
        session.nativeHeap.add(nativeBytes)
        session.graphics.add(graphicsKb)
    }

    fun export(): String = buildString {
        appendLine("CraftPlan editor performance aggregates v5")
        appendLine("discarded_old_sessions=$discarded max_retained_sessions=32")
        appendLine("CPU=onDraw elapsed; window=activity FrameMetrics, not presentation. Gesture attribution uses intended vsync and input phase; UNKNOWN when unavailable.")
        appendLine("Frame stages are Android FrameMetrics durations, may overlap, and must not be added. GPU duration is per activity frame, not GPU utilization or isolated shader time; -1 is unavailable, zero is reported as zero.")
        appendLine("Memory values are sampled estimates, not true peaks. PSS, heap and graphics figures may overlap and must not be added. PSS source=Debug.MemoryInfo.totalPss (Debug.getPss fallback). graphics_reported_kb=Android summary.graphics, potentially incomplete or zero on some devices; not dedicated VRAM or total GPU memory. Mesh charged bytes exclude temporary/native/GPU copies.")
        appendLine("Render details: per onDraw input phase, not FrameMetrics presentation; visible_committed counts main-view objects passing existing culling, not actual unoccluded pixels. Label candidates and MSDF outcomes include magnifier redraws; label_px is effective text size, not glyph bounds. Outcomes only for F, one per attempted text label; no content or coordinates. The 192 px histogram boundary remains fixed for comparison; SIZE_ABOVE uses the configured msdf_max_px.")
        appendLine("MSDF uniform writes: actual setter calls in completed uniform-update batches, including any later failed draw; partial failed updates excluded. Not native allocation counts.")
        for (s in sessions) {
            appendLine("session=${s.id} scope=${s.scope.name} mode=${s.mode?.name ?: "NA"} performance=${s.performance} ram=${s.memory} duration_ms=${((s.ended ?: now()) - s.started).coerceAtLeast(0) / 1_000_000} count_initial=${s.initialCount} count_last=${s.lastCount} count_max=${s.maxCount} msdf_max_px=${s.msdfRange?.maxPx ?: "NA"} zoom_limit=${s.zoomLimit?.maxRelative ?: "NA"}")
            if (s.performance) {
                appendLine("window listener=${s.listener ?: "NA"} lost_callbacks=${s.lostCallbacks} ${s.windowAll.report()}")
                s.stagesAll.appendReport(this, "ALL")
                for (p in ProbePhase.entries) {
                    appendLine("cpu_${p.name} ${s.cpu.getValue(p).report()}")
                    appendLine("window_${p.name} ${s.window.getValue(p).report()}")
                    s.stages.getValue(p).appendReport(this, p.name)
                }
                appendLine("text_draws msdf=${s.msdf} canvas=${s.canvas}")
                s.renderAll?.appendReport(this, "ALL")
                for (p in ProbePhase.entries) s.renderByPhase?.getValue(p)?.appendReport(this, p.name)
            }
            appendLine("cache_entries_max=${s.maxEntries} mesh_charged_bytes ${s.meshes.report()} atlas_bytes ${s.atlas.report()}")
            appendLine("pss_kb ${s.pss.report()}")
            appendLine("java_heap_bytes ${s.javaHeap.report()}")
            appendLine("native_heap_bytes ${s.nativeHeap.report()}")
            appendLine("graphics_reported_kb ${s.graphics.report()}")
        }
    }
}
