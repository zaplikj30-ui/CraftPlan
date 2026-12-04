@file:Suppress("UNUSED_PARAMETER")

package cz.craftplan.app

import android.graphics.Canvas
import android.graphics.Paint
import java.util.UUID

/** The release renderer uses only MSDF and its Canvas fallback. */
internal class ExperimentalDimensionTextRenderer(labelPaint: Paint, density: Float, invalidate: () -> Unit) {
    val atlasReady get() = false
    val atlasHits get() = 0

    fun resetAtlasCounters() = Unit
    fun clear() = Unit
    fun release() = Unit

    fun beginFrame(
        mode: DimensionTextMode, hardware: Boolean, recorder: EditorDiagnostics?,
        color: DimensionColor, labels: Map<UUID, DimensionLabel>,
    ) = Unit

    fun draw(
        mode: DimensionTextMode, canvas: Canvas, label: String, fill: Int, outline: Int, strokeWidth: Float,
        labelScale: Float, magnifierScale: Float,
    ): Boolean? = false

    fun recordFrame(mode: DimensionTextMode, recorder: EditorDiagnostics, duringGesture: Boolean) = Unit
}
