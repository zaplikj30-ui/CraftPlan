package cz.craftplan.app

import android.graphics.Canvas
import android.graphics.Paint

internal fun drawDimensionText(
    canvas: Canvas, text: String, paint: Paint, fill: Int, outline: Int, strokeWidth: Float, mode: DimensionTextMode,
) {
    if (mode.drawOutline) {
        paint.color = outline
        paint.style = Paint.Style.STROKE
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = strokeWidth
        canvas.drawText(text, 0f, 0f, paint)
    }
    if (mode.drawFill) {
        paint.style = Paint.Style.FILL
        paint.color = fill
        canvas.drawText(text, 0f, 0f, paint)
    }
}

// One simple LTR run, using the original Paint's shaping, alignment and baseline.
// Any prefix, suffix or note outside this subset falls back as a whole.
private val VECTOR_NUMERIC_LABEL = Regex("""≈?[0-9]+(?:[.,/][0-9]+)?(?: (?:µm|mm|cm|m|in|ft))?""")

internal fun supportsVectorDimensionText(text: String): Boolean =
    text.length in 1..32 && VECTOR_NUMERIC_LABEL.matches(text)
