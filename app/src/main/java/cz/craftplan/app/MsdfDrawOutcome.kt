package cz.craftplan.app

/** Actual MSDF attempt result; no per-label allocation or recorded label content. */
internal enum class MsdfDrawOutcome {
    DRAWN, ATLAS_UNAVAILABLE, UNSUPPORTED_LABEL, NO_HARDWARE, SHADER_DISABLED,
    INVALID_SIZE, SIZE_BELOW, SIZE_ABOVE, OUTLINE_THRESHOLD, SHADER_UNAVAILABLE,
    MESH_TOO_LARGE, MESH_HOT_SET, MESH_COOLDOWN, MESH_FRAME_LIMIT,
    MESH_BUILD_UNAVAILABLE, DRAW_RUNTIME_ERROR, DRAW_OOM,
}

/** The extended upper bound is a test variant, not a proven quality guarantee. */
internal enum class MsdfTextRange(val maxPx: Float) { LEGACY(192f), EXTENDED(2048f) }

internal data class MsdfThresholds(val smoothing: Float, val outline: Float)

internal fun msdfThresholds(textPx: Float, effectivePx: Float, strokeWidth: Float,
                   range: MsdfTextRange = MsdfTextRange.LEGACY): MsdfThresholds? {
    if (textPx <= 0f || effectivePx !in 12f..range.maxPx || strokeWidth <= 0f ||
        !textPx.isFinite() || !strokeWidth.isFinite()
    ) return null
    val units = 64f / 20f
    val edge = .5f * units / effectivePx
    val outline = .5f * strokeWidth * units / textPx
    // This atlas has a measured boundary median of at most 35/255.
    return if (edge + outline < .35f) MsdfThresholds(edge, outline) else null
}

/** Only called after the existing threshold calculation rejected the attempt. */
internal fun msdfThresholdRejection(textPx: Float, effectivePx: Float, strokeWidth: Float,
                           range: MsdfTextRange = MsdfTextRange.LEGACY): MsdfDrawOutcome =
    when {
        !textPx.isFinite() || textPx <= 0f || !strokeWidth.isFinite() || strokeWidth <= 0f ||
            !effectivePx.isFinite() || effectivePx <= 0f -> MsdfDrawOutcome.INVALID_SIZE
        effectivePx < 12f -> MsdfDrawOutcome.SIZE_BELOW
        effectivePx > range.maxPx -> MsdfDrawOutcome.SIZE_ABOVE
        else -> MsdfDrawOutcome.OUTLINE_THRESHOLD
    }
