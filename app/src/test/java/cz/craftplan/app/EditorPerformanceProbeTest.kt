package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class EditorPerformanceProbeTest {
    @Test
    fun separatesModeAndRejectsLateSamples() {
        var clock = 1_000_000L
        val probe = EditorPerformanceProbe { clock }
        val a = probe.start(ProbeScope.PHOTO, DimensionTextMode.A, true, true, 20)
        clock += 100
        probe.phase(a, ProbePhase.PAN)
        probe.frame(a, 20_000_000, 10_000_000, 2, clock)
        probe.draw(a, DimensionTextMode.A, ProbePhase.PAN, clock, 4_000_000, 20, 0, 20, 0, 0, 0)
        probe.memory(a, 1000, 100, 200)
        clock += 100
        val f = probe.start(ProbeScope.PHOTO, DimensionTextMode.F, true, true, 20)
        probe.memory(a, 999999, 999999, 999999)
        probe.frame(f, 80_000_000, 10_000_000, 0, clock - 1)
        probe.phase(f, ProbePhase.ZOOM)
        probe.frame(f, 5_000_000, 10_000_000, 0, clock)
        probe.draw(f, DimensionTextMode.F, ProbePhase.ZOOM, clock, 2_000_000, 20, 18, 2, 20, 800, 300)
        val report = probe.export()
        assertTrue(report.contains("scope=PHOTO mode=A"))
        assertTrue(report.contains("scope=PHOTO mode=F"))
        assertTrue(report.contains("window_PAN samples=1 mean_ms=20.0 max_ms=20.0 deadlines=1 misses=1"))
        assertTrue(report.contains("window_ZOOM samples=1 mean_ms=5.0 max_ms=5.0 deadlines=1 misses=0"))
        assertTrue(report.contains("text_draws msdf=18 canvas=2"))
        assertFalse(report.contains("999999"))
        assertFalse(report.contains("80.0"))
    }

    @Test
    fun gpuAndStagesSeparateGesturesAndMissingFromZero() {
        var clock = 1_000_000L
        val probe = EditorPerformanceProbe { clock }
        val id = probe.start(ProbeScope.PHOTO, DimensionTextMode.F, true, true, 200)
        clock++
        probe.phase(id, ProbePhase.PAN)
        probe.frame(id, 20_000_000, 10_000_000, 0, clock,
            gpuNs = 8_000_000, uiWaitNs = 0, drawNs = 4_000_000, commandNs = 1_000_000)
        probe.frame(id, 10_000_000, 10_000_000, 0, clock,
            gpuNs = 0, uiWaitNs = -1, drawNs = -1)
        clock++
        probe.phase(id, ProbePhase.ZOOM)
        probe.frame(id, 15_000_000, 10_000_000, 0, clock, gpuNs = 3_000_000, syncNs = 2_000_000)
        probe.frame(id, 15_000_000, 10_000_000, 0, clock, gpuNs = -1)
        probe.memory(id, 1000, 100, 200, graphicsKb = -1)
        probe.memory(id, 1001, 101, 201, graphicsKb = 0)
        probe.memory(id, 1002, 102, 202, graphicsKb = 400)
        val report = probe.export()
        assertTrue(report.contains("gpu_PAN samples=2 mean_ms=4.0 max_ms=8.0"))
        assertTrue(report.contains("gpu_ZOOM samples=1 mean_ms=3.0 max_ms=3.0"))
        assertTrue(report.contains("gpu_ALL samples=3"))
        assertTrue(report.contains("gpu_IDLE samples=0 mean_ms=NA max_ms=NA"))
        assertTrue(report.contains("ui_wait_PAN samples=1 mean_ms=0.0 max_ms=0.0"))
        assertTrue(report.contains("display_list_draw_PAN samples=1 mean_ms=4.0 max_ms=4.0"))
        assertTrue(report.contains("render_sync_ZOOM samples=1 mean_ms=2.0 max_ms=2.0"))
        assertTrue(report.contains("graphics_reported_kb samples=2 first=0 last=400 sampled_max=400"))
    }

    @Test
    fun ignoresStaleGpuSamplesAndKeepsMemoryOnlySessionsSeparate() {
        var clock = 100L
        val probe = EditorPerformanceProbe { clock }
        val a = probe.start(ProbeScope.PHOTO, DimensionTextMode.A, true, true, 20)
        clock++
        val f = probe.start(ProbeScope.PHOTO, DimensionTextMode.F, true, true, 20)
        probe.frame(a, 100, 100, 0, clock, gpuNs = 999_000_000)
        probe.frame(f, 100, 100, 0, clock - 1, gpuNs = 999_000_000)
        probe.memory(a, 1, 1, 1, graphicsKb = 999999)
        probe.memory(f, 1, 1, 1)
        val report = probe.export()
        assertFalse(report.contains("999.0"))
        assertFalse(report.contains("999999"))
        assertTrue(report.contains("graphics_reported_kb NA"))
        val closed = probe.start(ProbeScope.CLOSED, null, false, true, 0)
        probe.frame(closed, 100, 100, 0, clock, gpuNs = 999_000_000)
        probe.memory(closed, 10, 20, 30, graphicsKb = 40)
        val closedReport = probe.export().substringAfter("scope=CLOSED")
        assertFalse(closedReport.contains("gpu_ALL"))
        assertTrue(closedReport.contains("graphics_reported_kb samples=1 first=40 last=40 sampled_max=40"))
    }

    @Test
    fun separatesRenderDetailsByGestureAndIgnoresStaleOrRamOnlyFrames() {
        var clock = 100L
        val probe = EditorPerformanceProbe { clock }
        val id = probe.start(ProbeScope.PHOTO, DimensionTextMode.F, true, true, 505)
        assertTrue(probe.renderDetailsEnabled(id, DimensionTextMode.F))
        assertFalse(probe.renderDetailsEnabled(id, DimensionTextMode.A))
        val frame = EditorRenderDetails()
        frame.beginFrame(2f)
        frame.label(12f, false)
        frame.outcome(MsdfDrawOutcome.DRAWN)
        frame.label(193f, true)
        frame.outcome(MsdfDrawOutcome.SIZE_ABOVE)
        frame.finishFrame(100, uniformWrites = 4)
        probe.draw(id, DimensionTextMode.F, ProbePhase.ZOOM, clock, 10, 505, 1, 1, 1, 100, 200, frame)
        frame.beginFrame(1f)
        frame.label(11f, false)
        frame.outcome(MsdfDrawOutcome.SIZE_BELOW)
        frame.label(Float.NaN, false)
        frame.outcome(MsdfDrawOutcome.INVALID_SIZE)
        frame.label(192f, false)
        frame.outcome(MsdfDrawOutcome.MESH_FRAME_LIMIT)
        frame.finishFrame(50)
        probe.draw(id, DimensionTextMode.F, ProbePhase.PAN, clock, 10, 505, 0, 3, 1, 100, 200, frame)
        clock++
        val ram = probe.start(ProbeScope.PHOTO, DimensionTextMode.F, false, true, 505)
        assertFalse(probe.renderDetailsEnabled(id, DimensionTextMode.F))
        assertFalse(probe.renderDetailsEnabled(ram, DimensionTextMode.F))
        probe.draw(id, DimensionTextMode.F, ProbePhase.PAN, clock, 10, 505, 0, 3, 1, 100, 200, frame)
        probe.draw(ram, DimensionTextMode.F, ProbePhase.PAN, clock, 10, 505, 0, 3, 1, 100, 200, frame)
        val report = probe.export()
        assertTrue(report.contains("render_detail_ALL frames=2 visible_committed_mean=75.0 visible_committed_max=100 main_labels=4 magnifier_labels=1"))
        assertTrue(report.contains("label_px_ALL min=11.0 max=193.0 below12=1 in12to192=2 above192=1 invalid=1 viewport_scale_min=1.0 viewport_scale_max=2.0"))
        assertTrue(report.contains("label_px_ZOOM min=12.0 max=193.0 below12=0 in12to192=1 above192=1 invalid=0"))
        assertTrue(report.contains("render_detail_PAN frames=1 visible_committed_mean=50.0"))
        assertTrue(report.contains("msdf_uniform_writes_ALL count=4\n"))
        assertTrue(report.contains("msdf_uniform_writes_ZOOM count=4\n"))
        assertTrue(report.contains("msdf_uniform_writes_PAN count=0\n"))
        assertTrue(report.lineSequence().single { it.startsWith("msdf_outcomes_ZOOM ") }.contains("SIZE_ABOVE=1"))
        assertTrue(report.lineSequence().single { it.startsWith("msdf_outcomes_PAN ") }.contains("SIZE_ABOVE=0"))
        assertTrue(report.lineSequence().single { it.startsWith("msdf_outcomes_PAN ") }.contains("MESH_FRAME_LIMIT=1"))
        assertFalse(report.substringAfter("session=$ram ").contains("render_detail_"))
    }

    @Test
    fun recordsIndependentMsdfRangePerSession() {
        val probe = EditorPerformanceProbe { 100L }
        probe.start(ProbeScope.PHOTO, DimensionTextMode.F, true, true, 505, MsdfTextRange.LEGACY)
        probe.start(ProbeScope.PHOTO, DimensionTextMode.F, true, true, 505, MsdfTextRange.EXTENDED)
        val lines = probe.export().lineSequence().filter { it.startsWith("session=") }.toList()
        assertTrue(lines[0].contains("msdf_max_px=192.0"))
        assertTrue(lines[1].contains("msdf_max_px=2048.0"))
    }

    @Test
    fun recordsZoomCapIndependentlyOfMsdfRange() {
        val probe = EditorPerformanceProbe { 100L }
        probe.start(ProbeScope.PHOTO, DimensionTextMode.F, true, true, 505,
            MsdfTextRange.EXTENDED, EditorZoomLimit.LEGACY)
        probe.start(ProbeScope.PHOTO, DimensionTextMode.F, true, true, 505,
            MsdfTextRange.EXTENDED, EditorZoomLimit.REDUCED)
        probe.start(ProbeScope.CLOSED, null, false, true, 0)
        val lines = probe.export().lineSequence().filter { it.startsWith("session=") }.toList()
        assertTrue(lines[0].contains("msdf_max_px=2048.0 zoom_limit=64.0"))
        assertTrue(lines[1].contains("msdf_max_px=2048.0 zoom_limit=24.0"))
        assertTrue(lines[2].contains("msdf_max_px=NA zoom_limit=NA"))
    }

    @Test
    fun boundsHistoryAndCanClearWhileMemoryEnabled() {
        var time = 1L
        val probe = EditorPerformanceProbe { time++ }
        repeat(40) {
            val id = probe.start(ProbeScope.CLOSED, null, false, true, 0)
            probe.memory(id, 100, 200, 300)
        }
        assertTrue(probe.export().contains("discarded_old_sessions=8"))
        assertEquals(32, probe.export().lineSequence().count { it.startsWith("session=") })
        probe.clear()
        assertFalse(probe.hasResults)
        assertEquals(0, probe.export().lineSequence().count { it.startsWith("session=") })
    }
}
