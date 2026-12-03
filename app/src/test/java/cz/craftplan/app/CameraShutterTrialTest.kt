package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraShutterTrialTest {
    @Test fun releaseAndDisabledAlwaysKeepOriginalCameraMode() {
        assertEquals(CameraShutterTrial.OFF, CameraShutterTrial.LATENCY.allowed(debug = false))
        assertEquals(CameraShutterTrial.OFF, CameraShutterTrial.BASELINE.allowed(debug = false))
        assertEquals(CameraShutterTrial.LATENCY, CameraShutterTrial.LATENCY.allowed(debug = true))
        assertNull(CameraShutterTrial.OFF.jpegQualityOverride)
        assertNull(CameraShutterTrial.BASELINE.jpegQualityOverride)
        assertEquals(100, CameraShutterTrial.LATENCY.jpegQualityOverride)
    }

    @Test fun distinguishesPreparationStartAndJpegDelivery() {
        val capture = CameraShutterTiming(1_000)
        capture.submitted(1_010)
        capture.exposureStarted(1_070)
        capture.exposureStarted(1_080) // Never replace the first reported start.
        assertEquals(
            CameraShutterIntervals(10, 60, 130, 200),
            capture.completed(1_200),
        )
    }

    @Test fun aMissingOrInvalidCallbackDoesNotInventExposureTiming() {
        val capture = CameraShutterTiming(1_000)
        capture.exposureStarted(1_001) // Cannot have started before submission.
        capture.submitted(1_010)
        capture.exposureStarted(1_009)
        assertEquals(CameraShutterIntervals(10, null, null, 200), capture.completed(1_200))
        assertEquals(CameraShutterIntervals(null, null, null, 3), CameraShutterTiming(10).completed(13))
    }
}
