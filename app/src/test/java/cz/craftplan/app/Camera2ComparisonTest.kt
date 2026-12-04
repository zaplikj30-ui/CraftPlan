package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class Camera2ComparisonTest {
    private val full = ProbeSize(4000, 3000)
    private val other = ProbeSize(4080, 3060)
    private val small = ProbeSize(1920, 1080)

    @Test fun neverSubstitutesAnotherPrivateSizeOrDowngradesYuv() {
        assertTrue(Camera2ComparisonMode.NORMAL.candidates(listOf(full, other)).isEmpty())
        assertEquals(listOf(full), Camera2ComparisonMode.PRIVATE_4000.candidates(listOf(other, small, full)))
        assertEquals(listOf(other), Camera2ComparisonMode.PRIVATE_4080.candidates(listOf(other, small, full)))
        assertTrue(Camera2ComparisonMode.PRIVATE_4000.candidates(listOf(other, small)).isEmpty())
        assertEquals(listOf(full, other), Camera2ComparisonMode.YUV.candidates(listOf(small, other, full, other)))
    }

    @Test fun captureProofCannotTurnControlIntoReprocessOrInventAnEarlierFrame() {
        val n = 1_000_000_000L
        val before = n - 40_000_000L
        assertTrue(camera2ComparisonProof(null, n + 1, n + 1, false, n, true).matched)
        assertFalse(camera2ComparisonProof(null, n + 1, n + 1, true, n, true).matched)
        assertFalse(camera2ComparisonProof(before, before, n, true, n, true).matched)
        assertFalse(camera2ComparisonProof(before, before, before, false, n, true).matched)
        assertFalse(camera2ComparisonProof(n + 1, n + 1, n + 1, true, n, true).prePress)
        assertFalse(camera2ComparisonProof(n - 151_000_000, n - 151_000_000, n - 151_000_000, true, n, true).prePress)
        assertNull(camera2ComparisonProof(before, before, before, true, n, false).sensorDeltaNs)
        assertTrue(camera2ComparisonProof(before, before, before, true, n, true).prePress)
    }
}
