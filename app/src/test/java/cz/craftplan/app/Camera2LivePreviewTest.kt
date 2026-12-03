package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Test

class Camera2LivePreviewTest {
    private val preview = ProbeSize(1440, 1080)

    @Test fun portraitFitsWholeUprightPreviewWithoutSquashing() {
        val transform = camera2LivePreviewTransform(preview, ProbeSize(900, 600), 90, 0)
        assertEquals(0f, transform.degrees, 0f)
        assertEquals(450f, 900 * transform.scaleX, 0.001f)
        assertEquals(600f, 600 * transform.scaleY, 0.001f)
    }

    @Test fun quarterTurnUsesTheWholeFourByThreeImage() {
        for (rotation in listOf(90, 270)) {
            val transform = camera2LivePreviewTransform(preview, ProbeSize(1600, 900), 90, rotation)
            assertEquals(-rotation.toFloat(), transform.degrees, 0f)
            assertEquals(1200f, 900 * transform.scaleY, 0.001f)
            assertEquals(900f, 1600 * transform.scaleX, 0.001f)
        }
    }

    @Test fun usesActualBufferAspectEvenWhenDifferentFromJpeg() {
        val transform = camera2LivePreviewTransform(ProbeSize(1920, 1080), ProbeSize(1600, 1200), 0, 180)
        assertEquals(-180f, transform.degrees, 0f)
        assertEquals(1600f, 1600 * transform.scaleX, 0.001f)
        assertEquals(900f, 1200 * transform.scaleY, 0.001f)
    }
}
