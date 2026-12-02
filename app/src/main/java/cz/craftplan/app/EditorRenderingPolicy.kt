package cz.craftplan.app

internal enum class DimensionTextMode(val drawOutline: Boolean, val drawFill: Boolean) {
    A(true, true),
    B(false, true),
    C(false, false),
    D(true, true),
    E(true, true),
    F(true, true),
    F_REFERENCE(true, true),
    G(true, true),
    H(true, true),
    I(true, true);

    val usesMsdfFont: Boolean get() = this == F || this == F_REFERENCE

    val usesAtlas: Boolean get() = this == H || this == I

    fun forPhoto(photoId: PhotoId, stressToolsEnabled: Boolean): DimensionTextMode = when {
        !stressToolsEnabled -> EditorRenderingDefaults.PRODUCTION.textMode
        photoId == PhotoId.SYNTHETIC_WORKBENCH || this == F -> this
        else -> A
    }
}

/** Editor defaults are a build choice independent of diagnostic capabilities. */
internal enum class EditorRenderingDefaults(
    val textMode: DimensionTextMode,
    val msdfRange: MsdfTextRange,
    val zoomLimit: EditorZoomLimit,
) {
    PRODUCTION(DimensionTextMode.F, MsdfTextRange.EXTENDED, EditorZoomLimit.REDUCED),
    LEGACY_QA(DimensionTextMode.A, MsdfTextRange.LEGACY, EditorZoomLimit.LEGACY);

    companion object {
        val configured: EditorRenderingDefaults =
            if (BuildConfig.USE_LEGACY_EDITOR_DEFAULTS) LEGACY_QA else PRODUCTION
    }
}
