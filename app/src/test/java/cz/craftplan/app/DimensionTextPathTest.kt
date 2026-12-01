package cz.craftplan.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DimensionTextPathTest {
    @Test
    fun supportedNumericRunsIncludeTheVariedFixture() {
        for (text in listOf("0", "120,4 mm", "1/3 in", "≈2.5 m", "1250 µm", "15 ft", "5 cm")) {
            assertTrue(text, supportsVectorDimensionText(text))
        }
        assertTrue(SyntheticDimensions.generate(PhotoId.SYNTHETIC_WORKBENCH, 500, varied = true)
            .all { supportsVectorDimensionText(checkNotNull(it.displayLabel())) })
    }

    @Test
    fun unsupportedRunsUseTheUnmodifiedTextPipeline() {
        for (text in listOf("", " ", "10 mm stěna", "12 mm\n", "rovnice 20", "٢٠ mm", "7🙂", "1".repeat(33))) {
            assertFalse(text, supportsVectorDimensionText(text))
        }
    }
}
