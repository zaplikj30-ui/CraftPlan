@file:Suppress("UNUSED_PARAMETER")

package cz.craftplan.app

/** No probe is attached to a production editor. */
internal class EditorPerformanceProbe {
    fun phase(id: Long, phase: ProbePhase, time: Long = 0L) = Unit

    fun renderDetailsEnabled(id: Long, mode: DimensionTextMode) = false

    fun draw(id: Long, mode: DimensionTextMode, phase: ProbePhase, start: Long, duration: Long,
             count: Int, hits: Int, canvasDraws: Int, entries: Int, meshBytes: Int, atlasBytes: Int,
             details: EditorRenderDetails? = null) = Unit
}

internal class EditorRenderDetails {
    fun beginFrame(scale: Float) = Unit

    fun finishFrame(visibleCommitted: Int, uniformWrites: Int = 0) = Unit

    fun label(effectivePx: Float, inMagnifier: Boolean) = Unit

    fun outcome(result: MsdfDrawOutcome) = Unit
}
