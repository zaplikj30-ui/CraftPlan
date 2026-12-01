package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class MsdfDimensionAtlasTest {
    private val plane = MsdfBox(0f, -.75f, .5f, .25f)
    private val texture = MsdfBox(1f, 2f, 20f, 24f)
    private val glyphs = mapOf(
        '1' to MsdfGlyph(.5f, plane, texture),
        '2' to MsdfGlyph(.5f, plane, texture),
        ' ' to MsdfGlyph(.25f, null, null),
        'm' to MsdfGlyph(.75f, plane, texture),
    )

    @Test
    fun glyphRunCentersAdvanceAndKeepsSpaceAndBaseline() {
        val run = checkNotNull(msdfGlyphQuads("12 m", glyphs))
        assertEquals(3, run.size)
        assertEquals(listOf(-1f, -.5f, .25f), run.map { it.plane.left })
        assertTrue(run.all { it.plane.top == -.75f && it.texture == texture })
    }

    @Test
    fun unsupportedLabelFallsBackAsAWhole() {
        for (text in listOf("13", "12 mm room", "≈12", "12\u00a0m", "1".repeat(33))) {
            assertNull(msdfGlyphQuads(text, glyphs))
        }
    }

    @Test
    fun outlineStaysInEmUnitsAndSmoothingUsesScreenSize() {
        val normal = checkNotNull(msdfThresholds(30f, 20f, 4f))
        val zoom = checkNotNull(msdfThresholds(30f, 40f, 4f))
        assertEquals(normal.outline, zoom.outline)
        assertEquals(normal.smoothing / 2f, zoom.smoothing)
        assertNull(msdfThresholds(30f, 11f, 4f))
        assertNull(msdfThresholds(30f, 193f, 4f))
        assertNull(msdfThresholds(12f, 12f, 10f))
        assertNull(msdfThresholds(Float.NaN, 20f, 4f))
    }

    @Test
    fun rejectedThresholdsHaveDistinctDiagnosticReasons() {
        for ((size, expected) in listOf(
            11f to MsdfDrawOutcome.SIZE_BELOW, 193f to MsdfDrawOutcome.SIZE_ABOVE,
            Float.NaN to MsdfDrawOutcome.INVALID_SIZE,
        )) {
            assertNull(msdfThresholds(30f, size, 4f))
            assertEquals(expected, msdfThresholdRejection(30f, size, 4f))
        }
        assertNull(msdfThresholds(12f, 12f, 10f))
        assertEquals(MsdfDrawOutcome.OUTLINE_THRESHOLD, msdfThresholdRejection(12f, 12f, 10f))
        assertNotNull(msdfThresholds(30f, 12f, 2f))
        assertNotNull(msdfThresholds(30f, 192f, 2f))
    }

    @Test
    fun extendedRangeKeepsOriginalThresholdsAndRejectsAboveItsOwnLimit() {
        val extended = MsdfTextRange.EXTENDED
        for (size in listOf(12f, 20f, 192f)) {
            assertEquals(msdfThresholds(30f, size, 2f),
                msdfThresholds(30f, size, 2f, extended))
        }
        for (size in listOf(193f, 907.2f, 1814.4f, 2048f)) {
            assertNull(msdfThresholds(30f, size, 2f))
            val result = checkNotNull(msdfThresholds(30f, size, 2f, extended))
            assertEquals(1.6f / size, result.smoothing, 0.000001f)
        }
        for (size in listOf(2048.01f, 2419.2f, Float.POSITIVE_INFINITY, Float.NaN)) {
            assertNull(msdfThresholds(30f, size, 2f, extended))
        }
        assertEquals(MsdfDrawOutcome.SIZE_ABOVE,
            msdfThresholdRejection(30f, 2048.01f, 2f, extended))
        assertEquals(MsdfDrawOutcome.OUTLINE_THRESHOLD,
            msdfThresholdRejection(12f, 2048f, 10f, extended))
        assertNull(msdfThresholds(12f, 2048f, 10f, extended))
        assertNull(msdfThresholds(30f, 11f, 2f, extended))
    }

    @Test
    fun onlyMsdfCanBeOptedInOnOrdinaryPhotosAndOnlyInTestBuilds() {
        for (mode in listOf(DimensionTextMode.F, DimensionTextMode.F_REFERENCE)) {
            assertTrue(mode.usesMsdfFont)
            assertEquals(mode, mode.forPhoto(PhotoId.SYNTHETIC_WORKBENCH, true))
            assertEquals(DimensionTextMode.A, mode.forPhoto(PhotoId.SYNTHETIC_WORKBENCH, false))
            val ordinary = PhotoId("5d4f8ad7-a760-47d1-a0cf-30cecb13a0c0")
            assertEquals(DimensionTextMode.A, mode.forPhoto(ordinary, false))
            assertEquals(if (mode == DimensionTextMode.F) mode else DimensionTextMode.A, mode.forPhoto(ordinary, true))
        }
    }
}
