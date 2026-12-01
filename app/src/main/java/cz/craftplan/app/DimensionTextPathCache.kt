package cz.craftplan.app

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path

/** A bounded experiment for numeric runs. Notes and other scripts retain Canvas.drawText. */
internal class DimensionTextPathCache {
    private val paths = HashMap<String, Path>()
    private val glyphSupport = HashMap<Char, Boolean>()

    private var frameBuilds = 0
    var hits = 0
        private set
    var builds = 0
        private set
    var fallbacks = 0
        private set
    val entries: Int get() = paths.size

    fun beginFrame() {
        frameBuilds = 0
        hits = 0
        builds = 0
        fallbacks = 0
    }

    /** The View owns the font metrics. Paint style and colors are applied at replay. */
    fun draw(canvas: Canvas, text: String, paint: Paint, fill: Int, outline: Int, strokeWidth: Float, pixelSize: Float): Boolean {
        if (canvas.isHardwareAccelerated && pixelSize.isFinite() && pixelSize >= MIN_TEXT_PX) {
            val cached = paths[text]
            val path = cached ?: build(text, paint)
            if (path != null) {
                paint.color = outline
                paint.style = Paint.Style.STROKE
                paint.strokeJoin = Paint.Join.ROUND
                paint.strokeWidth = strokeWidth
                canvas.drawPath(path, paint)
                paint.style = Paint.Style.FILL
                paint.color = fill
                canvas.drawPath(path, paint)
                if (cached != null) hits++
                return true
            }
        }
        fallbacks++
        return false
    }

    private fun build(text: String, paint: Paint): Path? {
        if (paths.size >= MAX_PATHS || frameBuilds >= MAX_BUILDS_PER_FRAME || !supportsVectorDimensionText(text)) return null
        if (text.any { it != ' ' && !glyphSupport.getOrPut(it) { paint.hasGlyph(it.toString()) } }) return null
        frameBuilds++
        val path = Path()
        paint.getTextPath(text, 0, text.length, 0f, 0f, path)
        if (path.isEmpty) return null
        paths[text] = path
        builds++
        return path
    }

    private companion object {
        const val MAX_PATHS = 512
        const val MAX_BUILDS_PER_FRAME = 8
        const val MIN_TEXT_PX = 12f
    }
}

// One simple LTR run, using the original Paint's shaping, alignment and baseline.
// Any prefix, suffix or note outside this subset falls back as a whole.
private val VECTOR_NUMERIC_LABEL = Regex("""≈?[0-9]+(?:[.,/][0-9]+)?(?: (?:µm|mm|cm|m|in|ft))?""")

internal fun supportsVectorDimensionText(text: String): Boolean =
    text.length in 1..32 && VECTOR_NUMERIC_LABEL.matches(text)
