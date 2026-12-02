package cz.craftplan.app

/** Reusable per-frame accumulator and bounded session totals. No document content or positions. */
internal class EditorRenderDetails {
    private val outcomes = LongArray(MsdfDrawOutcome.entries.size)
    private val sizes = LongArray(4)
    private var frames = 0L
    private var visibleSum = 0L
    private var visibleMax = 0
    private var mainLabels = 0L
    private var lensLabels = 0L
    private var uniformWrites = 0L
    private var sizeMin = Float.POSITIVE_INFINITY
    private var sizeMax = 0f
    private var scaleMin = Float.POSITIVE_INFINITY
    private var scaleMax = 0f

    fun beginFrame(scale: Float) {
        outcomes.fill(0L)
        sizes.fill(0L)
        frames = 1L
        visibleSum = 0L
        visibleMax = 0
        mainLabels = 0L
        lensLabels = 0L
        uniformWrites = 0L
        sizeMin = Float.POSITIVE_INFINITY
        sizeMax = 0f
        scaleMin = Float.POSITIVE_INFINITY
        scaleMax = 0f
        if (scale.isFinite() && scale > 0f) {
            scaleMin = scale
            scaleMax = scale
        }
    }

    fun label(effectivePx: Float, inMagnifier: Boolean) {
        if (inMagnifier) lensLabels++ else mainLabels++
        val bucket = when {
            !effectivePx.isFinite() || effectivePx <= 0f -> 3
            effectivePx < 12f -> 0
            effectivePx > 192f -> 2
            else -> 1
        }
        sizes[bucket]++
        if (bucket != 3) {
            sizeMin = minOf(sizeMin, effectivePx)
            sizeMax = maxOf(sizeMax, effectivePx)
        }
    }

    fun outcome(result: MsdfDrawOutcome) { outcomes[result.ordinal]++ }

    /** Main View only, existing culling result, not a count of non-occluded pixels. */
    fun finishFrame(visibleCommitted: Int, uniformWrites: Int = 0) {
        visibleSum = visibleCommitted.toLong()
        visibleMax = visibleCommitted
        this.uniformWrites = uniformWrites.toLong()
    }

    fun add(frame: EditorRenderDetails) {
        frames += frame.frames
        visibleSum += frame.visibleSum
        visibleMax = maxOf(visibleMax, frame.visibleMax)
        mainLabels += frame.mainLabels
        lensLabels += frame.lensLabels
        uniformWrites += frame.uniformWrites
        sizeMin = minOf(sizeMin, frame.sizeMin)
        sizeMax = maxOf(sizeMax, frame.sizeMax)
        scaleMin = minOf(scaleMin, frame.scaleMin)
        scaleMax = maxOf(scaleMax, frame.scaleMax)
        for (i in outcomes.indices) outcomes[i] += frame.outcomes[i]
        for (i in sizes.indices) sizes[i] += frame.sizes[i]
    }

    fun appendReport(out: StringBuilder, phase: String) {
        out.appendLine("render_detail_$phase frames=$frames visible_committed_mean=${if (frames > 0) visibleSum / frames.toDouble() else "NA"} visible_committed_max=${if (frames > 0) visibleMax else "NA"} main_labels=$mainLabels magnifier_labels=$lensLabels")
        out.appendLine("label_px_$phase min=${if (sizeMin.isFinite()) sizeMin else "NA"} max=${if (sizeMin.isFinite()) sizeMax else "NA"} below12=${sizes[0]} in12to192=${sizes[1]} above192=${sizes[2]} invalid=${sizes[3]} viewport_scale_min=${if (scaleMin.isFinite()) scaleMin else "NA"} viewport_scale_max=${if (scaleMin.isFinite()) scaleMax else "NA"}")
        out.appendLine("msdf_uniform_writes_$phase count=$uniformWrites")
        out.append("msdf_outcomes_$phase")
        for (result in MsdfDrawOutcome.entries) out.append(" ${result.name}=${outcomes[result.ordinal]}")
        out.appendLine()
    }
}
