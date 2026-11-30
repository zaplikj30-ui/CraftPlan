package cz.craftplan.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import kotlin.math.ceil
import kotlin.math.floor

internal object DimensionTextRasterBudget {
    const val TOTAL_BYTES = 8 * 1024 * 1024
    const val MAX_ENTRY_BYTES = 512 * 1024
    const val MAX_ENTRIES = 1024
    const val MAX_SIDE = 2048
    const val MAX_RASTERS_PER_DRAW = 4

    fun bucket(scale: Float): Int? =
        if (scale in 0.5f..8f) buckets.firstOrNull { it >= scale } else null

    fun pixelBytes(width: Int, height: Int): Int? =
        if (width in 1..MAX_SIDE && height in 1..MAX_SIDE) {
            (width * height * 4).takeIf { it <= MAX_ENTRY_BYTES }
        } else null

    fun canAdmit(entries: Int, bytes: Int, allocation: Int): Boolean =
        entries < MAX_ENTRIES && allocation in 1..MAX_ENTRY_BYTES && allocation <= TOTAL_BYTES - bytes

    private val buckets = listOf(1, 2, 4, 8)
}

/** One bitmap per text, style and resolution. A full cache stops admitting entries until reset. */
internal class DimensionTextRasterCache {
    private data class Key(val text: String, val fill: Int, val outline: Int, val strokeWidth: Float, val bucket: Int)
    private data class Entry(val bitmap: Bitmap, val bounds: RectF)

    private val bitmaps = HashMap<Key, Entry>()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var attempts = 0
    private var allocationFailed = false
    var hits = 0
        private set
    var rasterizations = 0
        private set
    var fallbacks = 0
        private set
    var bytes = 0
        private set
    val entries: Int get() = bitmaps.size

    fun beginFrame() {
        attempts = 0
        hits = 0
        rasterizations = 0
        fallbacks = 0
    }

    /** The Paint's font, density and text metrics are fixed per owning editor View. */
    fun draw(canvas: Canvas, text: String, paint: Paint, fill: Int, outline: Int, strokeWidth: Float, scale: Float): Boolean {
        val bucket = DimensionTextRasterBudget.bucket(scale)
        if (!canvas.isHardwareAccelerated || bucket == null) return fallback()
        val key = Key(text, fill, outline, strokeWidth, bucket)
        val cached = bitmaps[key]
        val entry = cached ?: rasterize(key, paint) ?: return fallback()
        canvas.drawBitmap(entry.bitmap, null, entry.bounds, bitmapPaint)
        if (cached != null) hits++
        return true
    }

    private fun fallback(): Boolean {
        fallbacks++
        return false
    }

    private fun rasterize(key: Key, paint: Paint): Entry? {
        if (allocationFailed || attempts >= DimensionTextRasterBudget.MAX_RASTERS_PER_DRAW) return null
        // Cover stroke overhang and fallback fonts. Round out on the raster pixel grid
        // so replay preserves the same local origin and baseline used by Canvas text.
        val strokePadding = key.strokeWidth + 2f
        val metrics = paint.fontMetrics
        val padding = paint.textSize + strokePadding
        val halfWidth = ceil((paint.measureText(key.text) / 2f + padding) * key.bucket).toInt()
        val top = floor((metrics.top - padding) * key.bucket).toInt()
        val bottom = ceil((metrics.bottom + padding) * key.bucket).toInt()
        val width = 2 * halfWidth
        val height = bottom - top
        val estimate = DimensionTextRasterBudget.pixelBytes(width, height) ?: return null
        if (!DimensionTextRasterBudget.canAdmit(entries, bytes, estimate)) return null

        attempts++
        val bitmap = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            allocationFailed = true
            return null
        } catch (_: IllegalArgumentException) {
            allocationFailed = true
            return null
        }
        val charged = bitmap.allocationByteCount
        if (!DimensionTextRasterBudget.canAdmit(entries, bytes, charged)) {
            // The bitmap has never been submitted to the renderer.
            bitmap.recycle()
            return null
        }
        val bounds = RectF(-halfWidth.toFloat() / key.bucket, top.toFloat() / key.bucket,
            halfWidth.toFloat() / key.bucket, bottom.toFloat() / key.bucket)
        val raster = Canvas(bitmap)
        raster.translate(halfWidth.toFloat(), -top.toFloat())
        raster.scale(key.bucket.toFloat(), key.bucket.toFloat())
        drawDimensionText(raster, key.text, paint, key.fill, key.outline, key.strokeWidth, DimensionTextMode.E)
        rasterizations++
        bytes += charged
        return Entry(bitmap, bounds).also { bitmaps[key] = it }
    }
}
