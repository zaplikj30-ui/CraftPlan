package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class FastCameraPolicyTest {
    @Test fun onlyExplicitlyEnabledRearOneTimesWithoutFlashOrTorch() {
        assertTrue(fastCameraEligible(true, true, true, 1f, true, false))
        assertFalse(fastCameraEligible(false, true, true, 1f, true, false))
        assertFalse(fastCameraEligible(true, false, true, 1f, true, false))
        assertFalse(fastCameraEligible(true, true, false, 1f, true, false))
        assertFalse(fastCameraEligible(true, true, true, .6f, true, false))
        assertFalse(fastCameraEligible(true, true, true, 1f, false, false))
        assertFalse(fastCameraEligible(true, true, true, 1f, true, true))
        assertFalse(fastCameraEligible(true, true, true, Float.NaN, true, false))
    }

    @Test fun frameRequiresFocusExposureAndAbsoluteTimestampBeforePress() {
        val press = 1_000_000_000L
        fun eligible(ts: Long?, af: Boolean = true, ae: Boolean = true, real: Boolean = true) =
            fastCameraFrameEligible(ts, press, af, ae, real)
        assertTrue(eligible(press - 100_000_000L))
        assertTrue(eligible(press - 150_000_000L))
        assertFalse(eligible(press - 150_000_001L))
        assertFalse(eligible(press + 1))
        assertFalse(eligible(null))
        assertFalse(eligible(press, af = false))
        assertFalse(eligible(press, ae = false))
        assertFalse(eligible(press, real = false))
    }

    @Test fun queuedCompletionCanBeCancelledEvenBeforeWorkerStartsWithoutFinishingAnotherClaim() {
        val slot = FastCameraCompletion<Any>()
        val first = Any()
        val next = Any()
        assertTrue(slot.claim(first))
        assertFalse(slot.claim(next))
        assertSame(first, slot.cancelPending())
        assertFalse(slot.finish(first))
        assertTrue(slot.claim(next))
        assertFalse(slot.finish(first))
        assertTrue(slot.finish(next))
        assertNull(slot.cancelPending())
    }
}
