package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingShutterPositionTest {
    private val start = FloatingShutterPosition.normalized(.5f, .5f)

    @Test fun tapCapturesExactlyOnce() {
        val g = FloatingShutterGesture(start, 8f, 100f, 200f)
        g.move(2f, 2f)
        assertEquals(FloatingShutterAction.CAPTURE, g.finish(true))
        assertEquals(FloatingShutterAction.NONE, g.finish(true))
    }

    @Test fun movingBackToStartStillNeverCaptures() {
        val g = FloatingShutterGesture(start, 8f, 100f, 200f)
        g.move(20f, 0f)
        g.move(-20f, 0f)
        assertTrue(g.dragged)
        assertEquals(.5f, g.position.x, .0001f)
        assertEquals(FloatingShutterAction.MOVE, g.finish(true))
    }

    @Test fun cancelledAndLongPressDoNotCapture() {
        val g = FloatingShutterGesture(start, 8f, 100f, 200f)
        g.cancel()
        assertEquals(FloatingShutterAction.NONE, g.finish(true))
        val h = FloatingShutterGesture(start, 8f, 100f, 200f)
        assertEquals(FloatingShutterAction.NONE, h.finish(false))
    }

    @Test fun positionRemainsInsideWindowAndHandlesNoTravel() {
        assertEquals(FloatingShutterPosition.normalized(1f, 0f), start.move(200f, -300f, 100f, 200f))
        assertEquals(start, start.move(200f, -300f, 0f, 0f))
        assertEquals(FloatingShutterPosition.normalized(.18f, .72f),
            FloatingShutterPosition.normalized(Float.NaN, Float.POSITIVE_INFINITY))
    }
}
