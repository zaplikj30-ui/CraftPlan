package cz.craftplan.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FastCameraZoomTest {
    @Test fun unsupportedRatiosAreRejectedRatherThanClamped() {
        assertTrue(fastCameraZoomSupported(.6f, .6f, 10f))
        assertTrue(fastCameraZoomSupported(10f, .6f, 10f))
        assertFalse(fastCameraZoomSupported(.59f, .6f, 10f))
        assertFalse(fastCameraZoomSupported(10.01f, .6f, 10f))
        assertFalse(fastCameraZoomSupported(2f, null, null))
        assertFalse(fastCameraZoomSupported(Float.NaN, .6f, 10f))
        assertFalse(fastCameraZoomSupported(1f, 0f, 10f))
    }

    @Test fun oldGenerationCannotConfirmEvenAfterReturningToSameRatio() {
        val zoom = FastCameraZoomProof(generation = 3, ratio = 1f, issuedAtNs = 100)
        assertFalse(zoom.accepts(generation = 1, sensorNs = 150, reported = 1f))
        assertFalse(zoom.accepts(generation = 2, sensorNs = 150, reported = 1f))
        assertTrue(zoom.accepts(generation = 3, sensorNs = 150, reported = 1f))
    }

    @Test fun reportedRatioAndPostRequestSensorTimeAreRequired() {
        val zoom = FastCameraZoomProof(generation = 5, ratio = 3f, issuedAtNs = 1_000)
        assertFalse(zoom.accepts(5, 999, 3f))
        assertFalse(zoom.accepts(5, 1_001, null))
        assertFalse(zoom.accepts(5, 1_001, Float.NaN))
        assertFalse(zoom.accepts(5, 1_001, 1f))
        assertFalse(zoom.accepts(5, 1_001, 3.01f))
        assertTrue(zoom.accepts(5, 1_001, 3f))
        assertTrue(zoom.accepts(5, 1_001, Math.nextUp(3f)))
    }

    @Test fun opticalSwitchInvalidatesPreviousLensEpochEvenWhenReturningToSameLens() {
        val route = FastCameraPhysicalRoute()
        assertTrue(route.matches(110, null)) // Devices without this metadata can still prove ratio.
        route.observe(100, "wide")
        assertTrue(route.matches(110, "wide"))
        route.observe(120, "tele")
        assertFalse(route.matches(110, "wide"))
        assertTrue(route.matches(120, "tele"))
        route.observe(119, "wide") // Out-of-order callback.
        route.observe(121, null) // Absent metadata must not erase a known physical lens.
        assertFalse(route.matches(121, "wide"))
        assertFalse(route.matches(121, null))
        assertTrue(route.matches(120, "tele"))
        route.observe(130, "wide")
        assertFalse(route.matches(110, "wide"))
        assertTrue(route.matches(130, "wide"))
    }

    @Test fun readinessRequiresAnExactFreshMetadataPairAndDoesNotConsumeIt() {
        val frames = PrivateTrialFrames<String, String>(4) {}
        frames.offerImage(100, "image", 160)
        frames.offerResult(101, "wrong timestamp", 160)
        assertFalse(frames.hasFreshPairAt(170, 70, true))
        frames.offerResult(100, "matches", 160)
        assertFalse(frames.hasFreshPairAt(171, 70, true))
        assertFalse(frames.hasFreshPairAt(170, 70, true) { _, result -> result == "wrong generation" })
        assertTrue(frames.hasFreshPairAt(170, 70, true))
        assertTrue(frames.takeAt(170, 70, true)?.image == "image")
    }
}
