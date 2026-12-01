package cz.craftplan.app

/** Actual MSDF attempt result; no per-label allocation or recorded label content. */
internal enum class MsdfDrawOutcome {
    DRAWN, ATLAS_UNAVAILABLE, UNSUPPORTED_LABEL, NO_HARDWARE, SHADER_DISABLED,
    INVALID_SIZE, SIZE_BELOW, SIZE_ABOVE, OUTLINE_THRESHOLD, SHADER_UNAVAILABLE,
    MESH_TOO_LARGE, MESH_HOT_SET, MESH_COOLDOWN, MESH_FRAME_LIMIT,
    MESH_BUILD_UNAVAILABLE, DRAW_RUNTIME_ERROR, DRAW_OOM,
}

/** Only called after the existing threshold calculation rejected the attempt. */
internal fun msdfThresholdRejection(textPx: Float, effectivePx: Float, strokeWidth: Float): MsdfDrawOutcome =
    when {
        !textPx.isFinite() || textPx <= 0f || !strokeWidth.isFinite() || strokeWidth <= 0f ||
            !effectivePx.isFinite() || effectivePx <= 0f -> MsdfDrawOutcome.INVALID_SIZE
        effectivePx < 12f -> MsdfDrawOutcome.SIZE_BELOW
        effectivePx > 192f -> MsdfDrawOutcome.SIZE_ABOVE
        else -> MsdfDrawOutcome.OUTLINE_THRESHOLD
    }
