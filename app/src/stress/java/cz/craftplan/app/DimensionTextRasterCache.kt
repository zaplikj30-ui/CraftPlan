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

    // Below 1x, reuse the 1x raster with filtered downsampling; no extra buckets.
    fun bucket(scale: Float): Int? =
        if (scale > 0f && scale <= 8f) buckets.firstOrNull { it >= scale } else null

    fun pixelBytes(width: Int, height: Int): Int? =
        if (width in 1..MAX_SIDE && height in 1..MAX_SIDE) {
            (width * height * 4).takeIf { it <= MAX_ENTRY_BYTES }
        } else null

    fun canAdmit(entries: Int, bytes: Int, allocation: Int): Boolean =
        entries < MAX_ENTRIES && allocation in 1..MAX_ENTRY_BYTES && allocation <= TOTAL_BYTES - bytes

    private val buckets = listOf(1, 2, 4, 8)
}

internal enum class RasterFallback {
    SOFTWARE_CANVAS, UNSUPPORTED_SCALE, SIZE_LIMIT, CACHE_BUDGET, FRAME_LIMIT,
    ALLOCATION_DISABLED, ALLOCATION_FAILED, ACTUAL_BUDGET
}

/** Session-owned aggregate diagnostics, no text or per-pop-up events. */
internal class DimensionRasterDetails {
    private val reasons = LongArray(RasterFallback.entries.size)
    private var calls = 0L
    private var invalidScales = 0L
    private var firstScale: Float? = null
    private var minScale = Float.POSITIVE_INFINITY
    private var maxScale = Float.NEGATIVE_INFINITY
    private var buckets = 0
    private var maxWidth = 0
    private var maxHeight = 0
    private var maxRequestedBytes = 0.0
    private var maxAllocatedBytes = 0

    fun observeScale(scale: Float, bucket: Int?) {
        calls++
        if (scale.isFinite()) {
            if (firstScale == null) firstScale = scale
            minScale = minOf(minScale, scale)
            maxScale = maxOf(maxScale, scale)
        } else invalidScales++
        if (bucket != null) buckets = buckets or bucket
    }

    fun observeRequest(width: Int, height: Int) {
        maxWidth = maxOf(maxWidth, width)
        maxHeight = maxOf(maxHeight, height)
        if (width > 0 && height > 0) {
            maxRequestedBytes = maxOf(maxRequestedBytes, width.toDouble() * height * 4.0)
        }
    }

    fun observeAllocation(bytes: Int) { maxAllocatedBytes = maxOf(maxAllocatedBytes, bytes) }

    fun reject(reason: RasterFallback) { reasons[reason.ordinal]++ }

    fun summary(): String? {
        if (calls == 0L) return null
        val first = firstScale
        val range = if (first == null) "first_scale=NA min_scale=NA max_scale=NA"
            else "first_scale=$first min_scale=$minScale max_scale=$maxScale"
        val used = listOf(1, 2, 4, 8).filter { (buckets and it) != 0 }.joinToString(",").ifEmpty { "NA" }
        return "dimension_text_raster_details calls=$calls $range invalid_scales=$invalidScales buckets=$used" +
            " max_width_px=$maxWidth max_height_px=$maxHeight max_requested_bytes=${maxRequestedBytes.toLong()}" +
            " max_allocated_bytes=$maxAllocatedBytes " +
            RasterFallback.entries.joinToString(" ") { "${it.name.lowercase()}=${reasons[it.ordinal]}" }
    }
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

    private var details: DimensionRasterDetails? = null

    fun beginFrame(details: DimensionRasterDetails? = null) {
        this.details = details
        attempts = 0
        hits = 0
        rasterizations = 0
        fallbacks = 0
    }

    /** The Paint's font, density and text metrics are fixed per owning editor View. */
    fun draw(canvas: Canvas, text: String, paint: Paint, fill: Int, outline: Int, strokeWidth: Float, scale: Float): Boolean {
        val bucket = DimensionTextRasterBudget.bucket(scale)
        details?.observeScale(scale, bucket)
        if (!canvas.isHardwareAccelerated) return fallback(RasterFallback.SOFTWARE_CANVAS)
        if (bucket == null) return fallback(RasterFallback.UNSUPPORTED_SCALE)
        val key = Key(text, fill, outline, strokeWidth, bucket)
        val cached = bitmaps[key]
        val entry = cached ?: rasterize(key, paint) ?: return fallback()
        canvas.drawBitmap(entry.bitmap, null, entry.bounds, bitmapPaint)
        if (cached != null) hits++
        return true
    }

    private fun fallback(reason: RasterFallback? = null): Boolean {
        if (reason != null) details?.reject(reason)
        fallbacks++
        return false
    }

    private fun reject(reason: RasterFallback): Entry? {
        details?.reject(reason)
        return null
    }

    private fun rasterize(key: Key, paint: Paint): Entry? {
        if (allocationFailed) return reject(RasterFallback.ALLOCATION_DISABLED)
        if (attempts >= DimensionTextRasterBudget.MAX_RASTERS_PER_DRAW) return reject(RasterFallback.FRAME_LIMIT)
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
        details?.observeRequest(width, height)
        val estimate = DimensionTextRasterBudget.pixelBytes(width, height) ?: return reject(RasterFallback.SIZE_LIMIT)
        if (!DimensionTextRasterBudget.canAdmit(entries, bytes, estimate)) return reject(RasterFallback.CACHE_BUDGET)

        attempts++
        val bitmap = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            allocationFailed = true
            return reject(RasterFallback.ALLOCATION_FAILED)
        } catch (_: IllegalArgumentException) {
            allocationFailed = true
            return reject(RasterFallback.ALLOCATION_FAILED)
        }
        val charged = bitmap.allocationByteCount
        details?.observeAllocation(charged)
        if (!DimensionTextRasterBudget.canAdmit(entries, bytes, charged)) {
            // The bitmap has never been submitted to the renderer.
            bitmap.recycle()
            return reject(RasterFallback.ACTUAL_BUDGET)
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
