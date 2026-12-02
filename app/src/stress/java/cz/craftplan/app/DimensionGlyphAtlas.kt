package cz.craftplan.app

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.fonts.Font
import android.graphics.text.TextRunShaper
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * One immutable texture of shared glyphs, used only by the synthetic editor.
 * A label's mesh emits its outline glyphs first and fill glyphs second, in
 * document order, at the same shaped baseline and advance as Canvas text.
 */
internal class DimensionGlyphAtlas private constructor(
    private val page: Bitmap,
    private val runs: Map<String, Run>,
    private val fill: Int,
    private val outline: Int,
    override val buildNs: Long,
) : DimensionLabelTexture {
    private data class Glyph(val font: Font, val id: Int)
    private data class Positioned(val glyph: Glyph, val x: Float, val y: Float)
    private data class Tile(val source: Rect, val target: RectF)
    private data class Mesh(val position: FloatArray, val uv: FloatArray, val indices: ShortArray)
    private data class Run(val small: Mesh?, val large: Mesh?)
    private val shaderPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        shader = BitmapShader(page, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
        }
    }

    override val size: Int get() = runs.size
    override val bytes: Int get() = page.allocationByteCount

    override fun draw(canvas: Canvas, text: String, fill: Int, outline: Int, scale: Float): Boolean {
        if (!canvas.isHardwareAccelerated || this.fill != fill || this.outline != outline ||
            !dimensionAtlasScaleSupported(scale)
        ) return false
        val run = runs[text] ?: return false
        val mesh = (if (scale <= SMALL_SCALE) run.small else run.large) ?: return false
        canvas.drawVertices(Canvas.VertexMode.TRIANGLES, mesh.position.size, mesh.position, 0,
            mesh.uv, 0, null, 0, mesh.indices, 0, mesh.indices.size, shaderPaint)
        return true
    }

    companion object {
        private const val SIDE = 1024
        private const val MAX_RUNS = 512
        private const val MAX_GLYPHS = 128
        private const val SMALL_SCALE = .75f
        private const val LARGE_SCALE = 1.5f

        suspend fun build(
            labels: Sequence<String>, paint: Paint, fill: Int, outline: Int, strokeWidth: Float,
        ): DimensionGlyphAtlas? {
            val started = System.nanoTime()
            val context = currentCoroutineContext()
            val rows = DimensionAtlasRows(SIDE, 2)
            val bounds = LinkedHashMap<Glyph, RectF>()
            val shaped = LinkedHashMap<String, List<Positioned>>()
            val ink = RectF()
            paint.textAlign = Paint.Align.LEFT
            paint.style = Paint.Style.FILL
            for (label in labels) {
                context.ensureActive()
                if (shaped.size >= MAX_RUNS) break
                if (!supportsVectorDimensionText(label) || label in shaped) continue
                val result = TextRunShaper.shapeTextRun(label, 0, label.length, 0, label.length, 0f, 0f, false, paint)
                val count = result.glyphCount()
                if (count !in 1..32 || result.getAdvance() <= 0f) continue
                val line = ArrayList<Positioned>(count)
                for (i in 0 until count) {
                    val glyph = Glyph(result.getFont(i), result.getGlyphId(i))
                    if (glyph.id == 0) {
                        line.clear()
                        break
                    }
                    val cached = bounds[glyph]
                    if (cached == null) {
                        if (bounds.size >= MAX_GLYPHS) {
                            line.clear()
                            break
                        }
                        glyph.font.getGlyphBounds(glyph.id, paint, ink)
                        bounds[glyph] = RectF(ink)
                        if (ink.isEmpty) continue
                    } else if (cached.isEmpty) continue
                    line += Positioned(glyph, result.getGlyphX(i) - result.getAdvance() / 2f, result.getGlyphY(i))
                }
                if (line.isNotEmpty()) shaped[label] = line
            }
            val padding = strokeWidth + 3f
            val tiles = mutableMapOf<Triple<Glyph, Float, Boolean>, Tile>()
            for ((glyph, box) in bounds) {
                context.ensureActive()
                if (box.isEmpty) continue
                for (scale in listOf(SMALL_SCALE, LARGE_SCALE)) {
                    val left = floor((box.left - padding) * scale).toInt()
                    val top = floor((box.top - padding) * scale).toInt()
                    val right = ceil((box.right + padding) * scale).toInt()
                    val bottom = ceil((box.bottom + padding) * scale).toInt()
                    for (stroked in listOf(true, false)) {
                        val (x, y) = rows.allocate(right - left, bottom - top) ?: continue
                        tiles[Triple(glyph, scale, stroked)] = Tile(
                            Rect(x, y, x + right - left, y + bottom - top),
                            RectF(left / scale, top / scale, right / scale, bottom / scale),
                        )
                    }
                }
            }
            val runs = LinkedHashMap<String, Run>()
            for ((label, run) in shaped) {
                context.ensureActive()
                val small = mesh(run, SMALL_SCALE, tiles)
                val large = mesh(run, LARGE_SCALE, tiles)
                if (small != null || large != null) runs[label] = Run(small, large)
            }
            if (runs.isEmpty()) return null
            val page = try {
                Bitmap.createBitmap(SIDE, rows.usedHeight, Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
            try {
                val raster = Canvas(page)
                val origin = FloatArray(2)
                val ids = IntArray(1)
                for ((key, tile) in tiles) {
                    context.ensureActive()
                    val (glyph, scale, stroked) = key
                    raster.save()
                    raster.clipRect(tile.source)
                    raster.translate(tile.source.left - tile.target.left * scale,
                        tile.source.top - tile.target.top * scale)
                    raster.scale(scale, scale)
                    paint.style = if (stroked) Paint.Style.STROKE else Paint.Style.FILL
                    paint.color = if (stroked) outline else fill
                    paint.strokeJoin = Paint.Join.ROUND
                    paint.strokeWidth = strokeWidth
                    ids[0] = glyph.id
                    raster.drawGlyphs(ids, 0, origin, 0, 1, glyph.font, paint)
                    raster.restore()
                }
                context.ensureActive()
            } catch (error: kotlinx.coroutines.CancellationException) {
                page.recycle()
                throw error
            }
            return DimensionGlyphAtlas(page, runs, fill, outline, System.nanoTime() - started)
        }

        private fun mesh(run: List<Positioned>, scale: Float, tiles: Map<Triple<Glyph, Float, Boolean>, Tile>): Mesh? {
            val quads = run.size * 2
            val positions = FloatArray(quads * 8)
            val uv = FloatArray(quads * 8)
            val indices = ShortArray(quads * 6)
            var quad = 0
            for (stroked in listOf(true, false)) for ((glyph, x, y) in run) {
                val tile = tiles[Triple(glyph, scale, stroked)] ?: return null
                val target = tile.target
                val source = tile.source
                setQuad(positions, quad, target.left + x, target.top + y, target.right + x, target.bottom + y)
                setQuad(uv, quad, source.left.toFloat(), source.top.toFloat(), source.right.toFloat(), source.bottom.toFloat())
                val first = quad * 4
                val i = quad * 6
                indices[i] = first.toShort()
                indices[i + 1] = (first + 1).toShort()
                indices[i + 2] = (first + 2).toShort()
                indices[i + 3] = first.toShort()
                indices[i + 4] = (first + 2).toShort()
                indices[i + 5] = (first + 3).toShort()
                quad++
            }
            return Mesh(positions, uv, indices)
        }

        private fun setQuad(array: FloatArray, index: Int, left: Float, top: Float, right: Float, bottom: Float) {
            val i = index * 8
            array[i] = left
            array[i + 1] = top
            array[i + 2] = right
            array[i + 3] = top
            array[i + 4] = right
            array[i + 5] = bottom
            array[i + 6] = left
            array[i + 7] = bottom
        }
    }
}
