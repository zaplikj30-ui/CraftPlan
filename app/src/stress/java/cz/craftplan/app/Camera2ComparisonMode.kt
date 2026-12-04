package cz.craftplan.app

internal const val MAX_COMPARISON_FRAME_AGE_NS = 150_000_000L

internal enum class Camera2ComparisonMode {
    NORMAL, PRIVATE_4000, PRIVATE_4080, YUV;

    fun candidates(advertised: List<ProbeSize>): List<ProbeSize> = when (this) {
        NORMAL -> emptyList()
        PRIVATE_4000 -> advertised.filter { it == ProbeSize(4000, 3000) }.distinct()
        PRIVATE_4080 -> advertised.filter { it == ProbeSize(4080, 3060) }.distinct()
        YUV -> advertised.filter { it.width >= 4000 && it.height >= 3000 && it.sameAspect(ProbeSize(4000, 3000)) }
            .distinct().sortedBy { it.area }.take(2)
    }
}

internal data class Camera2ComparisonProof(val matched: Boolean, val sensorDeltaNs: Long?, val prePress: Boolean)

internal fun camera2ComparisonProof(
    sourceNs: Long?, resultNs: Long?, jpegNs: Long, reprocessed: Boolean, pressNs: Long, realtime: Boolean,
): Camera2ComparisonProof {
    val matched = if (sourceNs == null) {
        !reprocessed && resultNs != null && resultNs > 0 && resultNs == jpegNs
    } else {
        reprocessed && sourceNs > 0 && resultNs == sourceNs && jpegNs == sourceNs
    }
    val delta = if (realtime && matched) resultNs?.minus(pressNs) else null
    return Camera2ComparisonProof(matched, delta,
        sourceNs != null && delta != null && delta in -MAX_COMPARISON_FRAME_AGE_NS..0)
}
