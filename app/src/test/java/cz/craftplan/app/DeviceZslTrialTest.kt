package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class DeviceZslTrialTest {
    @Test fun comparesThreeVariantsWithoutChangingQuality() {
        val variants = listOf(CameraShutterTrial.DEVICE_DEFAULT, CameraShutterTrial.DEVICE_OFF, CameraShutterTrial.DEVICE_ON)
        assertEquals(listOf(null, false, true), variants.map { it.deviceZslRequest })
        variants.forEach {
            assertTrue(it.isDeviceZslTrial)
            assertEquals(100, it.jpegQualityOverride)
            assertEquals(CameraShutterTrial.OFF, it.allowed(false))
            assertEquals(it, it.effective(false, true, false, deviceZslSupported = true))
            assertEquals(CameraShutterTrial.BASELINE, it.effective(false, false, false, deviceZslSupported = true))
            assertEquals(CameraShutterTrial.BASELINE, it.effective(false, true, true, deviceZslSupported = true))
            assertEquals(CameraShutterTrial.BASELINE, it.effective(false, true, false))
        }
        assertFalse(CameraShutterTrial.LATENCY.isDeviceZslTrial)
    }

    @Test fun deviceFrameEvidenceRetainsActualRequestAndOnlyComparableSensorTime() {
        val probe = DeviceZslCaptureProbe()
        probe.record(true, true, false, 90, true)
        probe.begin(100)
        probe.record(null, null, false, 500, true, stillCapture = false)
        probe.record(true, false, false, 81, true)
        probe.record(false, false, true, 99, true)
        assertEquals(DeviceZslEvidence(true, false, false, -19), probe.finish())
        assertNull(probe.finish())
        probe.begin(200)
        probe.record(false, null, false, 171, false)
        assertEquals(DeviceZslEvidence(false, null, false, null), probe.finish())
    }
}
