package cz.craftplan.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal interface DimensionLabelTexture {
    val size: Int
    val bytes: Int
    val buildNs: Long
    fun draw(canvas: Canvas, text: String, fill: Int, outline: Int, scale: Float): Boolean
}

/**
 * One immutable texture for the synthetic document's labels. Text shaping and
 * the stroke/fill composition run once on a worker, using the original Paint.
 */
internal class DimensionTextAtlas private constructor(
    private val page: Bitmap,
    private val entries: Map<String, Entry>,
    private val fill: Int,
    private val outline: Int,
    override val buildNs: Long,
) : DimensionLabelTexture {
    private class Entry(val source: Rect, val target: RectF)
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    override val size: Int get() = entries.size
    override val bytes: Int get() = page.allocationByteCount

    override fun draw(canvas: Canvas, text: String, fill: Int, outline: Int, scale: Float): Boolean {
        if (!canvas.isHardwareAccelerated || this.fill != fill || this.outline != outline ||
            !dimensionAtlasScaleSupported(scale)
        ) return false
        val entry = entries[text] ?: return false
        canvas.drawBitmap(page, entry.source, entry.target, imagePaint)
        return true
    }

    companion object {
        const val SIDE = 2048
        private const val GUTTER = 2
        private const val MAX_LABELS = 512

        suspend fun build(
            labels: Sequence<String>, paint: Paint, fill: Int, outline: Int, strokeWidth: Float,
        ): DimensionTextAtlas? {
            val started = System.nanoTime()
            val context = currentCoroutineContext()
            val entries = LinkedHashMap<String, Entry>()
            val ink = Rect()
            val metrics = paint.fontMetrics
            val padding = strokeWidth + 4f
            val top = floor((metrics.top - padding) * DIMENSION_ATLAS_SCALE).toInt()
            val bottom = ceil((metrics.bottom + padding) * DIMENSION_ATLAS_SCALE).toInt()
            val rows = DimensionAtlasRows(SIDE, GUTTER)
            paint.textAlign = Paint.Align.LEFT
            paint.style = Paint.Style.FILL
            for (label in labels) {
                context.ensureActive()
                if (entries.size == MAX_LABELS) break
                if (label.length !in 1..160 || label in entries) continue
                paint.getTextBounds(label, 0, label.length, ink)
                if (ink.isEmpty) continue
                val advance = paint.measureText(label)
                val left = floor((minOf(0f, ink.left.toFloat()) - advance / 2f - padding) * DIMENSION_ATLAS_SCALE).toInt()
                val right = ceil((maxOf(advance, ink.right.toFloat()) - advance / 2f + padding) * DIMENSION_ATLAS_SCALE).toInt()
                val labelTop = minOf(top, floor((ink.top - padding) * DIMENSION_ATLAS_SCALE).toInt())
                val labelBottom = maxOf(bottom, ceil((ink.bottom + padding) * DIMENSION_ATLAS_SCALE).toInt())
                val (x, y) = rows.allocate(right - left, labelBottom - labelTop) ?: continue
                val source = Rect(x, y, x + right - left, y + labelBottom - labelTop)
                val target = RectF(left / DIMENSION_ATLAS_SCALE, labelTop / DIMENSION_ATLAS_SCALE,
                    right / DIMENSION_ATLAS_SCALE, labelBottom / DIMENSION_ATLAS_SCALE)
                entries[label] = Entry(source, target)
            }
            if (entries.isEmpty()) return null
            val page = try {
                Bitmap.createBitmap(SIDE, rows.usedHeight, Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
            try {
                val raster = Canvas(page)
                paint.textAlign = Paint.Align.CENTER
                for ((label, entry) in entries) {
                    context.ensureActive()
                    raster.save()
                    raster.clipRect(entry.source)
                    raster.translate(entry.source.left - entry.target.left * DIMENSION_ATLAS_SCALE,
                        entry.source.top - entry.target.top * DIMENSION_ATLAS_SCALE)
                    raster.scale(DIMENSION_ATLAS_SCALE, DIMENSION_ATLAS_SCALE)
                    drawDimensionText(raster, label, paint, fill, outline, strokeWidth, DimensionTextMode.A)
                    raster.restore()
                }
                // HWUI may still reference a submitted page. Never mutate or recycle it after publication.
                context.ensureActive()
            } catch (error: kotlinx.coroutines.CancellationException) {
                page.recycle()
                throw error
            }
            return DimensionTextAtlas(page, entries, fill, outline, System.nanoTime() - started)
        }
    }
}

private const val DIMENSION_ATLAS_SCALE = 1.5f

internal fun dimensionAtlasScaleSupported(scale: Float): Boolean = scale in 0.30f..DIMENSION_ATLAS_SCALE

/** An unused row and column around each label prevent filtered sampling of neighbors. */
internal class DimensionAtlasRows(private val side: Int, private val gutter: Int) {
    private var x = gutter
    private var y = gutter
    private var rowHeight = 0
    var usedHeight = gutter
        private set

    fun allocate(width: Int, height: Int): Pair<Int, Int>? {
        if (width <= 0 || height <= 0 || width > side - 2 * gutter || height > side - 2 * gutter) return null
        val wraps = x + width + gutter > side
        val nextX = if (wraps) gutter else x
        val nextY = if (wraps) y + rowHeight + gutter else y
        if (nextY + height + gutter > side) return null
        x = nextX + width + gutter
        y = nextY
        rowHeight = if (wraps) height else maxOf(rowHeight, height)
        usedHeight = y + rowHeight + gutter
        return nextX to y
    }
}
