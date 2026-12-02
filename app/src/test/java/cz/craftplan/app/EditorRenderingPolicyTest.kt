package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorRenderingPolicyTest {
    @Test
    fun productionDefaultsAreFExtendedAnd24xWithoutStressTools() {
        val defaults = EditorRenderingDefaults.PRODUCTION
        assertEquals(DimensionTextMode.F, defaults.textMode)
        assertEquals(MsdfTextRange.EXTENDED, defaults.msdfRange)
        assertEquals(24f, defaults.zoomLimit.maxRelative, 0f)
        val viewport = PhotoViewport(1000, 1000, defaults.zoomLimit)
        viewport.fit(500, 500)
        viewport.transform(250f, 250f, 250f, 250f, 100f)
        assertEquals(12f, viewport.scale, 0.0001f)
        val photo = PhotoId("5d4f8ad7-a760-47d1-a0cf-30cecb13a0c0")
        for (requested in DimensionTextMode.entries) {
            assertEquals(defaults.textMode, requested.forPhoto(photo, false))
            assertEquals(defaults.textMode, requested.forPhoto(PhotoId.SYNTHETIC_WORKBENCH, false))
        }
    }

    @Test
    fun buildVariantDefaultsReachSessionAndClosingRestoresInactiveMode() {
        val defaults = EditorRenderingDefaults.configured
        if (BuildConfig.BUILD_TYPE == "debug") {
            assertEquals(DimensionTextMode.A, defaults.textMode)
            assertEquals(MsdfTextRange.LEGACY, defaults.msdfRange)
            assertEquals(64f, defaults.zoomLimit.maxRelative, 0f)
            assertTrue(BuildConfig.ENABLE_STRESS_TOOLS)
        } else {
            assertEquals(EditorRenderingDefaults.PRODUCTION, defaults)
            if (BuildConfig.BUILD_TYPE == "release") assertFalse(BuildConfig.ENABLE_STRESS_TOOLS)
        }
        val session = EditorDiagnosticSession()
        session.resetTextMode(photoOpen = true)
        assertEquals(defaults.textMode, session.dimensionTextMode)
        assertEquals(defaults.msdfRange, session.msdfTextRange)
        assertEquals(defaults.zoomLimit, session.editorZoomLimit)

        val closed = EditorProbeContext(null, 0)
        session.updateTestMsdfEnabled(false, null, closed)
        session.updateTestExtendedMsdfRange(false, closed)
        session.updateTestReducedZoom(false, closed)
        if (!BuildConfig.ENABLE_STRESS_TOOLS) {
            assertEquals(defaults.textMode, session.dimensionTextMode)
            assertEquals(defaults.msdfRange, session.msdfTextRange)
            assertEquals(defaults.zoomLimit, session.editorZoomLimit)
        } else {
            session.updateTestMsdfEnabled(true, null, closed)
            session.updateTestExtendedMsdfRange(true, closed)
            session.updateTestReducedZoom(true, closed)
            assertEquals(DimensionTextMode.F, session.dimensionTextMode)
            assertEquals(MsdfTextRange.EXTENDED, session.msdfTextRange)
            assertEquals(EditorZoomLimit.REDUCED, session.editorZoomLimit)
        }

        session.resetTextMode(photoOpen = false)
        assertEquals(DimensionTextMode.A, session.dimensionTextMode)
    }
}
