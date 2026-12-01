package cz.craftplan.app

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.Typeface
import org.json.JSONObject

internal data class MsdfBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun isValid(): Boolean =
        left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() && left < right && top < bottom
}

internal data class MsdfGlyph(val advance: Float, val plane: MsdfBox?, val texture: MsdfBox?)
internal data class MsdfQuad(val plane: MsdfBox, val texture: MsdfBox)

/** The pinned subset has no kerning pairs or contextual substitutions. */
internal fun msdfGlyphQuads(label: String, glyphs: Map<Char, MsdfGlyph>): List<MsdfQuad>? {
    if (!supportsVectorDimensionText(label)) return null
    val run = label.map { glyphs[it] ?: return null }
    var cursor = -run.sumOf { it.advance.toDouble() }.toFloat() / 2f
    return buildList {
        for (glyph in run) {
            val plane = glyph.plane
            if (plane != null && glyph.texture != null) {
                add(MsdfQuad(plane.copy(left = plane.left + cursor, right = plane.right + cursor), glyph.texture))
            }
            cursor += glyph.advance
        }
    }
}

internal data class MsdfThresholds(val smoothing: Float, val outline: Float)

internal fun msdfThresholds(textPx: Float, effectivePx: Float, strokeWidth: Float): MsdfThresholds? {
    if (textPx <= 0f || effectivePx !in 12f..192f || strokeWidth <= 0f ||
        !textPx.isFinite() || !strokeWidth.isFinite()
    ) return null
    val units = 64f / 20f
    val edge = .5f * units / effectivePx
    val outline = .5f * strokeWidth * units / textPx
    // This atlas has a measured boundary median of at most 35/255.
    return if (edge + outline < .35f) MsdfThresholds(edge, outline) else null
}

/** Opt-in access to the immutable RGB atlas and its bundled reference font. */
internal class MsdfDimensionAtlas private constructor(
    private val bitmap: Bitmap,
    val typeface: Typeface,
    private val glyphs: Map<Char, MsdfGlyph>,
    val buildNs: Long,
) {
    private data class Mesh(val position: FloatArray, val texture: FloatArray)
    private val meshes = MsdfMeshCache<Mesh>()
    private val paint = Paint()
    private var shaderFailed = false
    private val shader by lazy {
        runCatching {
            RuntimeShader(MSDF_SHADER).apply {
                val source = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                source.setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                setInputBuffer("atlas", source)
            }
        }.getOrNull()
    }

    val entries: Int get() = meshes.size
    val meshChargedBytes: Int get() = meshes.bytes
    val atlasBytes: Int get() = bitmap.allocationByteCount
    val bytes: Int get() = atlasBytes + meshChargedBytes
    val needsAnotherFrame: Boolean get() = meshes.needsAnotherFrame

    fun beginFrame() = meshes.beginFrame()

    fun clearMeshes() = meshes.clear()

    fun supports(label: String): Boolean = supportsVectorDimensionText(label) && label.all(glyphs::containsKey)

    fun draw(canvas: Canvas, label: String, textPx: Float, effectivePx: Float, strokeWidth: Float,
             fill: Int, outline: Int): MsdfDrawOutcome {
        if (!canvas.isHardwareAccelerated) return MsdfDrawOutcome.NO_HARDWARE
        if (shaderFailed) return MsdfDrawOutcome.SHADER_DISABLED
        val thresholds = msdfThresholds(textPx, effectivePx, strokeWidth)
            ?: return msdfThresholdRejection(textPx, effectivePx, strokeWidth)
        val effect = shader ?: return MsdfDrawOutcome.SHADER_UNAVAILABLE
        return try {
            val mesh = meshes[label] ?: prepareMesh(label, textPx)
                ?: return meshes.lastRejection ?: MsdfDrawOutcome.MESH_BUILD_UNAVAILABLE
            effect.setFloatUniform("smoothing", thresholds.smoothing)
            effect.setFloatUniform("outlineWidth", thresholds.outline)
            effect.setColorUniform("fillColor", fill)
            effect.setColorUniform("outlineColor", outline)
            paint.shader = effect
            canvas.drawVertices(Canvas.VertexMode.TRIANGLES, mesh.position.size, mesh.position, 0,
                mesh.texture, 0, null, 0, null, 0, 0, paint)
            MsdfDrawOutcome.DRAWN
        } catch (_: RuntimeException) {
            shaderFailed = true
            clearMeshes()
            MsdfDrawOutcome.DRAW_RUNTIME_ERROR
        } catch (_: OutOfMemoryError) {
            shaderFailed = true
            clearMeshes()
            MsdfDrawOutcome.DRAW_OOM
        }
    }

    private fun prepareMesh(label: String, textPx: Float): Mesh? {
        // Two layers of six xy vertices per glyph, in separate position and texture arrays.
        val meshBytes = label.count { it != ' ' } * 2 * 12 * 2 * Float.SIZE_BYTES
        val weight = meshBytes + label.length * Char.SIZE_BYTES + 128 // arrays, entry, key and map overhead estimate
        return meshes.getOrCreate(label, weight) { buildMesh(label, textPx) }
    }

    private fun buildMesh(label: String, textPx: Float): Mesh? {
        val quads = msdfGlyphQuads(label, glyphs) ?: return null
        if (quads.isEmpty()) return null
        // Submit all outline triangles before all fill triangles. Otherwise an
        // adjacent glyph's outline could paint over its neighbor's fill.
        val layerSize = quads.size * 12
        val positions = FloatArray(layerSize * 2)
        val texture = FloatArray(positions.size)
        quads.forEachIndexed { index, quad ->
            val start = index * 12
            writeQuad(positions, start, quad.plane, textPx)
            writeQuad(positions, layerSize + start, quad.plane, textPx)
            writeQuad(texture, start, quad.texture, 1f)
            writeQuad(texture, layerSize + start, quad.texture, 1f)
            for (x in start until start + 12 step 2) texture[x] = -texture[x]
        }
        return Mesh(positions, texture)
    }

    companion object {
        fun load(assets: AssetManager): MsdfDimensionAtlas? = runCatching {
            val started = System.nanoTime()
            val json = assets.open("msdf/atlas.json").bufferedReader().use { JSONObject(it.readText()) }
            val metadata = json.getJSONObject("atlas")
            val width = metadata.getInt("width")
            val height = metadata.getInt("height")
            require(metadata.getString("type") == "msdf" && metadata.getString("yOrigin") == "top" &&
                metadata.getDouble("size") == 64.0 && metadata.getDouble("distanceRange") == 20.0 &&
                metadata.getDouble("distanceRangeMiddle") == 0.0 && width in 1..512 && height in 1..512 &&
                json.getJSONArray("kerning").length() == 0)
            val glyphs = buildMap {
                val items = json.getJSONArray("glyphs")
                require(items.length() in 1..64)
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    val value = item.getInt("unicode")
                    val advance = item.getDouble("advance").toFloat()
                    require(value in 32..65535 && value.toChar() !in this && advance in 0f..2f)
                    val plane = item.optJSONObject("planeBounds")?.box()
                    val texture = item.optJSONObject("atlasBounds")?.box()
                    if (value == 32) {
                        require(plane == null && texture == null)
                    } else {
                        require(plane?.isValid() == true && texture?.isValid() == true &&
                            texture.left >= 0f && texture.top >= 0f && texture.right <= width && texture.bottom <= height)
                    }
                    put(value.toChar(), MsdfGlyph(advance, plane, texture))
                }
            }
            val bitmap = assets.open("msdf/atlas.png").use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inScaled = false })
            } ?: error("MSDF atlas missing")
            require(bitmap.width == width && bitmap.height == height && !bitmap.hasAlpha())
            val font = Typeface.createFromAsset(assets, "msdf/NotoSans-Regular.ttf")
            MsdfDimensionAtlas(bitmap, font, glyphs, System.nanoTime() - started)
        }.getOrNull()

        private fun JSONObject.box(): MsdfBox = MsdfBox(getDouble("left").toFloat(), getDouble("top").toFloat(),
            getDouble("right").toFloat(), getDouble("bottom").toFloat())

        private fun writeQuad(dest: FloatArray, offset: Int, box: MsdfBox, scale: Float) {
            val left = box.left * scale
            val top = box.top * scale
            val right = box.right * scale
            val bottom = box.bottom * scale
            dest[offset] = left
            dest[offset + 1] = top
            dest[offset + 2] = right
            dest[offset + 3] = top
            dest[offset + 4] = right
            dest[offset + 5] = bottom
            dest[offset + 6] = left
            dest[offset + 7] = top
            dest[offset + 8] = right
            dest[offset + 9] = bottom
            dest[offset + 10] = left
            dest[offset + 11] = bottom
        }
    }
}

private const val MSDF_SHADER = """
uniform shader atlas;
uniform float smoothing;
uniform float outlineWidth;
layout(color) uniform half4 fillColor;
layout(color) uniform half4 outlineColor;
half4 main(float2 p) {
    bool outlineLayer = p.x < 0.0;
    float3 raw = float3(atlas.eval(float2(abs(p.x), p.y)).rgb);
    float d = max(min(raw.r, raw.g), min(max(raw.r, raw.g), raw.b)) - 0.5;
    float coverage = smoothstep(-smoothing, smoothing, d + (outlineLayer ? outlineWidth : 0.0));
    half4 color = outlineLayer ? outlineColor : fillColor;
    return half(coverage) * half4(color.rgb * color.a, color.a);
}
"""
