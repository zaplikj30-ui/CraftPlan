package cz.craftplan.app

import org.junit.Test

class MsdfUniformStateTest {
    private class Sink {
        val calls = mutableListOf<String>()
        val floats = mutableMapOf<String, Float>()
        val colors = mutableMapOf<String, Int>()
        fun writeFloat(name: String, value: Float) { calls += name; floats[name] = value }
        fun writeColor(name: String, value: Int) { calls += name; colors[name] = value }
        fun update(state: MsdfUniformState, smoothing: Float = .02f, width: Float = .1f,
                   fill: Int = 0xFFFFFFFF.toInt(), outline: Int = 0xFF000000.toInt()): Int =
            state.update(smoothing, width, fill, outline, ::writeFloat, ::writeColor)
    }

    @Test
    fun firstDrawWritesAllAndRepeatedLabelsWriteNone() {
        val state = MsdfUniformState()
        val sink = Sink()
        check(sink.update(state) == 4)
        check(sink.calls == listOf("smoothing", "outlineWidth", "fillColor", "outlineColor"))
        sink.calls.clear()
        repeat(500) { check(sink.update(state) == 0) }
        check(sink.calls.isEmpty())
    }

    @Test
    fun zoomMagnifierAndStyleWriteOnlyChangedValues() {
        val state = MsdfUniformState()
        val sink = Sink()
        sink.update(state)
        sink.calls.clear()
        check(sink.update(state, smoothing = .01f) == 1)
        check(sink.calls == listOf("smoothing"))
        sink.calls.clear()
        check(sink.update(state, smoothing = .005f) == 1) // magnifier
        check(sink.update(state, smoothing = .01f) == 1) // back to main view
        check(sink.calls == listOf("smoothing", "smoothing"))
        sink.calls.clear()
        check(sink.update(state, smoothing = .01f, width = .12f, fill = 0xFF123456.toInt(), outline = 0xFFEEEEEE.toInt()) == 3)
        check(sink.calls == listOf("outlineWidth", "fillColor", "outlineColor"))
        check(sink.floats == mapOf("smoothing" to .01f, "outlineWidth" to .12f))
        check(sink.colors == mapOf("fillColor" to 0xFF123456.toInt(), "outlineColor" to 0xFFEEEEEE.toInt()))
    }

    @Test
    fun exactBitsAndInvalidationAreRespected() {
        val state = MsdfUniformState()
        val sink = Sink()
        sink.update(state, smoothing = 0f)
        check(sink.update(state, smoothing = -0f) == 1)
        check(sink.floats.getValue("smoothing").toRawBits() == (-0f).toRawBits())
        state.invalidate()
        check(sink.update(state, smoothing = -0f) == 4)
        check(sink.update(MsdfUniformState(), smoothing = -0f) == 4)
    }

    @Test
    fun failedPartialWriteRequiresFullReinitialization() {
        val state = MsdfUniformState()
        val sink = Sink()
        sink.update(state)
        val failure = runCatching {
            state.update(.03f, .15f, 1, 2, sink::writeFloat) { _, _ -> error("setter failed") }
        }
        check(failure.isFailure)
        sink.calls.clear()
        check(sink.update(state) == 4)
        check(sink.calls == listOf("smoothing", "outlineWidth", "fillColor", "outlineColor"))
    }
}
