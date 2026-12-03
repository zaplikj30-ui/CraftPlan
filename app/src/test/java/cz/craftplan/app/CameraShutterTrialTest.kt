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

class BufferedShutterTrialTest {
    @Test fun bufferedModeRequiresAnOptedInSupportedLensAndNoLightOverride() {
        val buffered = CameraShutterTrial.BUFFERED
        assertEquals(CameraShutterTrial.OFF, buffered.allowed(debug = false))
        assertEquals(CameraShutterTrial.BASELINE, buffered.effective(false, true, false))
        assertEquals(CameraShutterTrial.BASELINE, buffered.effective(true, false, false))
        assertEquals(CameraShutterTrial.BASELINE, buffered.effective(true, true, true))
        assertEquals(buffered, buffered.effective(true, true, false))
        assertEquals(100, buffered.jpegQualityOverride)
        assertEquals(CameraShutterTrial.LATENCY, CameraShutterTrial.LATENCY.effective(false, false, true))
    }

    @Test fun canVerifyBufferedFrameWithoutPretendingClockIsComparable() {
        val probe = BufferedCaptureProbe()
        probe.recordReprocess(50L, true) // Outside the capture window.
        probe.begin(100L)
        assertEquals(BufferedCaptureEvidence(false, null), probe.finish())
        probe.begin(200L)
        probe.recordReprocess(185L, true)
        probe.recordReprocess(199L, true) // Preserve the first completed reprocess.
        assertEquals(BufferedCaptureEvidence(true, -15L), probe.finish())
        probe.begin(300L)
        probe.recordReprocess(20L, false)
        assertEquals(BufferedCaptureEvidence(true, null), probe.finish())
    }
}

class BufferedInputSizesTest {
    @Test fun nonemptyIndividualListsDoNotGuaranteeUsableLogicalCameraInput() {
        val full = 4000 to 3000
        val wide = 3840 to 2160
        assertEquals(false, hasCommonBufferedInputSize(listOf(setOf(full), setOf(wide))))
        assertEquals(false, hasCommonBufferedInputSize(listOf(setOf(full), emptySet())))
        assertEquals(false, hasCommonBufferedInputSize<Pair<Int, Int>>(emptyList()))
    }

    @Test fun exactlyOneSharedSizeIsEnoughEvenWhenOtherSizesDiffer() {
        val full = 4000 to 3000
        val medium = 1920 to 1080
        assertEquals(true, hasCommonBufferedInputSize(listOf(setOf(full), setOf(medium, full), setOf(full))))
        assertEquals(true, hasCommonBufferedInputSize(listOf(setOf(medium))))
    }
}
