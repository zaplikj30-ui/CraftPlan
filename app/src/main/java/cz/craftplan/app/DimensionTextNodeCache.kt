package cz.craftplan.app

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RenderNode
import android.util.LruCache
import kotlin.math.ceil

/** Owns only the two glyph commands. The caller still positions and clips each label. */
internal class DimensionTextNodeCache {
    private data class Key(val text: String, val fill: Int, val outline: Int, val strokeWidth: Float)
    private data class Entry(val node: RenderNode, val chargedBytes: Int)

    var entries = 0
        private set

    private val nodes = object : LruCache<Key, Entry>(BYTE_LIMIT) {
        override fun sizeOf(key: Key, value: Entry): Int = value.chargedBytes

        override fun entryRemoved(evicted: Boolean, key: Key, oldValue: Entry, newValue: Entry?) {
            entries--
            // A recorded parent may still reference this node. HWUI releases it when done.
        }
    }

    private var attempts = 0
    var hits = 0
        private set
    var records = 0
        private set
    var fallbacks = 0
        private set
    val chargedBytes: Int get() = nodes.size()

    fun beginFrame() {
        attempts = 0
        hits = 0
        records = 0
        fallbacks = 0
    }

    fun clear() = nodes.evictAll()

    // Font and paint metrics are held fixed for the lifetime of the owning View.
    fun draw(canvas: Canvas, text: String, paint: Paint, fill: Int, outline: Int, strokeWidth: Float): Boolean {
        if (canvas.isHardwareAccelerated) {
            val key = Key(text, fill, outline, strokeWidth)
            try {
                var entry = nodes.get(key)
                val cached = entry != null && entry.node.hasDisplayList()
                if (!cached) {
                    if (entry != null) nodes.remove(key)
                    entry = if (attempts < RECORD_LIMIT) {
                        attempts++
                        record(key, paint)
                    } else null
                }
                if (entry != null) {
                    canvas.drawRenderNode(entry.node)
                    if (cached) hits++
                    return true
                }
            } catch (_: IllegalArgumentException) {
                nodes.remove(key)
            } catch (_: IllegalStateException) {
                nodes.remove(key)
            } catch (_: UnsupportedOperationException) {
                nodes.remove(key)
            }
        }
        fallbacks++
        return false
    }

    private fun record(key: Key, paint: Paint): Entry? {
        // Preserve the text origin exactly. Use a generous node bound for overhang and
        // fallback glyphs; clipping to the node itself is disabled.
        val padding = 2 * paint.textSize + key.strokeWidth
        val halfWidth = ceil(paint.measureText(key.text) / 2f + padding).toInt().coerceAtLeast(1)
        val halfHeight = ceil(padding).toInt().coerceAtLeast(1)
        val node = RenderNode("Dimension text")
        try {
            node.setPosition(-halfWidth, -halfHeight, halfWidth, halfHeight)
            node.setClipToBounds(false)
            val recording = node.beginRecording()
            try {
                recording.translate(halfWidth.toFloat(), halfHeight.toFloat())
                drawDimensionText(recording, key.text, paint, key.fill, key.outline, key.strokeWidth, DimensionTextMode.D)
            } finally {
                node.endRecording()
            }
            records++
            val bytes = node.computeApproximateMemoryUsage().coerceAtLeast(MIN_ENTRY_BYTES.toLong())
            if (bytes <= BYTE_LIMIT && node.hasDisplayList()) {
                return Entry(node, bytes.toInt()).also {
                    entries++
                    nodes.put(key, it)
                }
            }
        } catch (error: RuntimeException) {
            node.discardDisplayList()
            throw error
        }
        node.discardDisplayList()
        return null
    }

    private companion object {
        const val BYTE_LIMIT = 2 * 1024 * 1024
        const val MIN_ENTRY_BYTES = 4 * 1024 // Also bounds entry count to 512.
        const val RECORD_LIMIT = 16
    }
}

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
