package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class BuiltInZoomContinuationTest {
    @Test fun carriesZoomOnlyAcrossExplicitBuiltInContinuation() {
        val zoom = BuiltInZoomContinuation()
        zoom.record(builtIn = true, successful = true, ratio = 5f)
        assertEquals(5f, zoom.take(builtIn = true, continuing = true)!!, 0f)
        assertNull(zoom.take(builtIn = true, continuing = true))
        zoom.record(builtIn = true, successful = true, ratio = 2f)
        assertEquals(2f, zoom.take(builtIn = true, continuing = true)!!, 0f)
        zoom.record(builtIn = true, successful = true, ratio = 0.6f)
        assertNull(zoom.take(builtIn = true, continuing = false))
        assertNull(zoom.take(builtIn = true, continuing = true))
    }

    @Test fun systemCaptureFailureAndStopCannotLeakZoomIntoNextAttempt() {
        val zoom = BuiltInZoomContinuation()
        zoom.record(true, true, 5f)
        assertNull(zoom.take(builtIn = false, continuing = true))
        assertNull(zoom.take(builtIn = true, continuing = true))
        zoom.record(true, true, 5f)
        zoom.record(true, false, 5f)
        assertNull(zoom.take(builtIn = true, continuing = true))
        zoom.record(false, true, 5f)
        assertNull(zoom.take(builtIn = true, continuing = true))
        zoom.record(true, true, 5f)
        zoom.clear()
        assertNull(zoom.take(builtIn = true, continuing = true))
    }

    @Test fun ratiosAreValidatedAndClampedAgainstTheOpenedCamera() {
        val zoom = BuiltInZoomContinuation()
        for (invalid in listOf(null, 0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            zoom.record(true, true, invalid)
            assertNull(zoom.take(true, true))
        }
        assertEquals(3f, carriedCameraZoom(5f, 0.6f, 3f)!!, 0f)
        assertEquals(1f, carriedCameraZoom(0.6f, 1f, 10f)!!, 0f)
        assertEquals(2.4f, carriedCameraZoom(2.4f, 0.6f, 10f)!!, 0f)
        assertNull(carriedCameraZoom(2f, Float.NaN, 10f))
        assertNull(carriedCameraZoom(2f, 10f, 1f))
    }
}
