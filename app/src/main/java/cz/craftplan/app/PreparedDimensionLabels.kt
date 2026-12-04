package cz.craftplan.app

import android.text.TextPaint
import android.text.TextUtils
import java.util.UUID

internal data class DimensionLabel(
    val text: String?,
    val geometry: DimensionLabelGeometry,
    val usesMsdfFont: Boolean = false,
)

/** Prepares view-independent label measurements. Screen placement still depends on the live viewport. */
internal class PreparedDimensionLabels(private val density: Float, private val labelPaint: TextPaint) {
    private val noteWhitespace = Regex("\\s+")
    private val labelHeight = labelPaint.descent() - labelPaint.ascent()
    private val emptyAbove = DimensionLabel(null, dimensionLabelGeometry(density, null, labelHeight, false, false))
    private val emptyInline = emptyAbove.copy(geometry = emptyAbove.geometry.centeredOnLine())

    var committed: Map<UUID, DimensionLabel> = emptyMap()
        private set
    var overlay: Map<UUID, DimensionLabel> = emptyMap()
        private set
    // Atlas jobs consume immutable map snapshots and compare their identities before rebuilding.
    var rendered: Map<UUID, DimensionLabel> = emptyMap()
        private set

    fun empty(inline: Boolean): DimensionLabel = if (inline) emptyInline else emptyAbove

    /** A null list leaves that layer's prepared values intact. */
    fun update(
        committed: List<PhotoDimension>?,
        overlay: List<PhotoDimension>?,
        width: Int,
        showNotes: Boolean,
        inline: (PhotoDimension) -> Boolean,
        msdfFont: (String) -> TextPaint?,
    ) {
        fun prepare(dimensions: List<PhotoDimension>): Map<UUID, DimensionLabel> =
            dimensions.associate { it.id to prepare(it, width, showNotes, inline(it), msdfFont) }

        if (committed != null) this.committed = prepare(committed)
        if (overlay != null) this.overlay = prepare(overlay)
        rendered = if (this.overlay.isEmpty()) this.committed else this.committed + this.overlay
    }

    fun clear() {
        committed = emptyMap()
        overlay = emptyMap()
        rendered = emptyMap()
    }

    private fun prepare(
        dimension: PhotoDimension,
        width: Int,
        showNotes: Boolean,
        inline: Boolean,
        msdfFont: (String) -> TextPaint?,
    ): DimensionLabel {
        val base = dimension.displayLabel()
        val note = dimension.visibleNote(showNotes)?.trim()?.replace(noteWhitespace, " ")
        val limit = minOf(280f * density, width * 0.65f)
        val baseWidth = base?.let(labelPaint::measureText) ?: 0f
        val noteLimit = limit - baseWidth - if (base == null) 18f * density else labelPaint.measureText(" ")
        val displayNote = if (note != null && noteLimit > 0f) {
            TextUtils.ellipsize(note, labelPaint, noteLimit, TextUtils.TruncateAt.END).toString().ifEmpty { null }
        } else null
        val text = listOfNotNull(base, displayNote).joinToString(" ").ifEmpty { null }
        val besideRuler = base == null && displayNote != null
        val notebook = dimension.note.isNotBlank() && displayNote == null
        val alternatePaint = text?.let(msdfFont)
        val textPaint = alternatePaint ?: labelPaint
        val textWidth = text?.let(textPaint::measureText)
        val height = if (alternatePaint != null) textPaint.descent() - textPaint.ascent() else labelHeight
        val geometry = dimensionLabelGeometry(density, textWidth, height, besideRuler, notebook)
        return DimensionLabel(text, if (inline) geometry.centeredOnLine() else geometry, alternatePaint != null)
    }
}
