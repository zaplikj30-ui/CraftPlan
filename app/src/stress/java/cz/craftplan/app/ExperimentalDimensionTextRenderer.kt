package cz.craftplan.app

import android.graphics.Canvas
import android.graphics.Paint
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Caches and asynchronous atlases for the development-only text modes. */
internal class ExperimentalDimensionTextRenderer(
    private val labelPaint: Paint, private val density: Float, private val invalidate: () -> Unit,
) {
    private var dimensionTextCache: DimensionTextNodeCache? = null
    private var dimensionTextCacheSession: Any? = null
    private var dimensionTextRasterCache: DimensionTextRasterCache? = null
    private var dimensionTextPathCache: DimensionTextPathCache? = null
    private var dimensionTextAtlas: DimensionLabelTexture? = null
    private var atlasJob: Job? = null
    private var atlasLabels: Map<UUID, DimensionLabel>? = null
    private var atlasColor: DimensionColor? = null
    val atlasReady get() = dimensionTextAtlas != null
    var atlasHits = 0
        private set
    private var atlasFallbacks = 0

    fun resetAtlasCounters() {
        atlasHits = 0
        atlasFallbacks = 0
    }

    fun clear() {
        dimensionTextCache?.clear()
        dimensionTextCache = null
        // HWUI may still hold references in a submitted display list. Never recycle drawn bitmaps.
        dimensionTextRasterCache = null
        dimensionTextPathCache = null
        atlasJob?.cancel()
        atlasLabels = null
        atlasColor = null
        dimensionTextAtlas = null
        dimensionTextCacheSession = null
    }

    fun release() {
        atlasJob = null // The View has already called clear() on permanent release.
    }

    fun beginFrame(
        mode: DimensionTextMode, hardware: Boolean, recorder: EditorDiagnostics?,
        color: DimensionColor, labels: Map<UUID, DimensionLabel>,
    ) {
        if (mode == DimensionTextMode.D || mode == DimensionTextMode.E ||
            mode == DimensionTextMode.G
        ) {
            val session = recorder?.recordingIdentity
            if (session != null && session !== dimensionTextCacheSession) {
                // Start each measured run with an empty application cache.
                clear()
                dimensionTextCacheSession = session
            }
            if (mode == DimensionTextMode.D) {
                val cache = dimensionTextCache ?: DimensionTextNodeCache().also { dimensionTextCache = it }
                cache.beginFrame()
            } else if (mode == DimensionTextMode.E) {
                val cache = dimensionTextRasterCache ?: DimensionTextRasterCache().also { dimensionTextRasterCache = it }
                cache.beginFrame(recorder?.rasterDetailsForRecording())
            } else {
                val cache = dimensionTextPathCache ?: DimensionTextPathCache().also { dimensionTextPathCache = it }
                cache.beginFrame()
            }
        }
        if (mode.usesAtlas) {
            if (hardware) prepareDimensionTextAtlas(mode, color, labels)
            resetAtlasCounters()
        }
    }

    fun draw(
        mode: DimensionTextMode, canvas: Canvas, label: String, fill: Int, outline: Int, strokeWidth: Float,
        labelScale: Float, magnifierScale: Float,
    ): Boolean? = when (mode) {
        DimensionTextMode.D -> dimensionTextCache?.draw(canvas, label, labelPaint, fill, outline, strokeWidth)
        DimensionTextMode.E -> dimensionTextRasterCache?.draw(canvas, label, labelPaint, fill, outline,
            strokeWidth, labelScale * magnifierScale)
        DimensionTextMode.G -> dimensionTextPathCache?.draw(canvas, label, labelPaint, fill, outline,
            strokeWidth, labelPaint.textSize * labelScale * magnifierScale)
        DimensionTextMode.H, DimensionTextMode.I -> {
            val drawn = dimensionTextAtlas?.draw(canvas, label, fill, outline,
                labelScale * magnifierScale) == true
            if (drawn) atlasHits++ else atlasFallbacks++
            drawn
        }
        else -> false
    }

    fun recordFrame(mode: DimensionTextMode, recorder: EditorDiagnostics, duringGesture: Boolean) {
        dimensionTextCache?.let { cache ->
            recorder.dimensionTextCacheFrame(cache.entries, cache.chargedBytes, cache.hits, cache.records, cache.fallbacks)
        }
        dimensionTextRasterCache?.let { cache ->
            recorder.dimensionTextCacheFrame(cache.entries, cache.bytes, cache.hits, cache.rasterizations, cache.fallbacks)
        }
        dimensionTextPathCache?.let { cache ->
            recorder.dimensionVectorFrame(cache.entries, cache.hits, cache.builds, cache.fallbacks, duringGesture)
        }
        if (mode.usesAtlas) {
            val atlas = dimensionTextAtlas
            recorder.dimensionAtlasFrame(atlas?.size ?: 0, atlas?.bytes ?: 0, atlas?.buildNs ?: 0L,
                atlasHits, atlasFallbacks, duringGesture)
        }
    }

    private fun prepareDimensionTextAtlas(
        mode: DimensionTextMode, color: DimensionColor, current: Map<UUID, DimensionLabel>,
    ) {
        if (atlasLabels === current && atlasColor == color) return
        val previous = atlasJob
        previous?.cancel()
        dimensionTextAtlas = null
        atlasLabels = current
        atlasColor = color
        if (current.isEmpty()) return
        val font = Paint(labelPaint)
        atlasJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            previous?.join()
            dimensionTextAtlas = withContext(Dispatchers.Default) {
                val text = current.values.asSequence().mapNotNull { it.text }
                if (mode == DimensionTextMode.I) {
                    DimensionGlyphAtlas.build(text, font, color.argb, color.contrastArgb, 2f * density)
                } else {
                    DimensionTextAtlas.build(text, font, color.argb, color.contrastArgb, 2f * density)
                }
            }
            invalidate()
        }
    }
}
