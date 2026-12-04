package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Camera2ProbePlanTest {
    private val full = ProbeSize(4000, 3000)
    private val alsoFull = ProbeSize(4080, 3060)
    private val low = ProbeSize(1280, 720)
    private val preview43 = ProbeSize(1440, 1080)

    @Test fun keepsTheCurrentJpegAndIncludesOnlyFullResolutionCompatibleInputs() {
        assertEquals(
            Camera2ProbePlan(full, preview43, listOf(full, alsoFull)),
            camera2ProbePlan(full, listOf(full, alsoFull), listOf(low, preview43),
                listOf(alsoFull, full, low, full, ProbeSize(4320, 2430))),
        )
    }

    @Test fun neverSubstitutesASmallerOrDifferentJpeg() {
        assertNull(camera2ProbePlan(full, listOf(alsoFull, low), listOf(preview43), listOf(full)))
        assertNull(camera2ProbePlan(full, listOf(full), listOf(ProbeSize(2048, 1536)), listOf(full)))
        assertEquals(emptyList<ProbeSize>(),
            camera2ProbePlan(full, listOf(full), listOf(preview43), listOf(low))?.inputs)
    }

    @Test fun selectsLargestBoundedPreviewWithMatchingAspect() {
        assertEquals(preview43, camera2ProbePlan(full, listOf(full),
            listOf(ProbeSize(1920, 1080), ProbeSize(960, 720), preview43, full), listOf(full))?.preview)
    }
}
