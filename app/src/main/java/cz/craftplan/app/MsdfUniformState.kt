package cz.craftplan.app

/** Last values written to one privately owned RuntimeShader. No quantization or per-label cache. */
internal class MsdfUniformState {
    private var valid = false
    private var smoothingBits = 0
    private var outlineWidthBits = 0
    private var fillColor = 0
    private var outlineColor = 0

    fun invalidate() { valid = false }

    inline fun update(smoothing: Float, outlineWidth: Float, fill: Int, outline: Int,
                      setFloat: (String, Float) -> Unit, setColor: (String, Int) -> Unit): Int {
        val wasValid = valid
        // A setter can fail partway through. Never trust a partially written state.
        valid = false
        val nextSmoothing = smoothing.toRawBits()
        val nextOutlineWidth = outlineWidth.toRawBits()
        var writes = 0
        if (!wasValid || smoothingBits != nextSmoothing) {
            setFloat("smoothing", smoothing)
            writes++
        }
        if (!wasValid || outlineWidthBits != nextOutlineWidth) {
            setFloat("outlineWidth", outlineWidth)
            writes++
        }
        if (!wasValid || fillColor != fill) {
            setColor("fillColor", fill)
            writes++
        }
        if (!wasValid || outlineColor != outline) {
            setColor("outlineColor", outline)
            writes++
        }
        smoothingBits = nextSmoothing
        outlineWidthBits = nextOutlineWidth
        fillColor = fill
        outlineColor = outline
        valid = true
        return writes
    }
}
