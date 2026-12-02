package cz.craftplan.app

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** The ViewModel supplies the identity of the open photo only when its bitmap is ready. */
internal data class EditorProbeContext(val photoId: PhotoId?, val dimensionCount: Int)

/** Coordinates the recorder and probe for one ViewModel without owning editor data or Android views. */
internal class EditorDiagnosticSession {
    val diagnostics = EditorDiagnostics()
    var diagnosticGripBounds: DiagnosticGripBounds? = null
    var diagnosticSharedGripBounds: DiagnosticGripBounds? = null
    var dimensionTextMode by mutableStateOf(DimensionTextMode.A)
        private set

    fun resetTextMode(photoOpen: Boolean) {
        dimensionTextMode = if (photoOpen && BuildConfig.ENABLE_STRESS_TOOLS && testMsdfEnabled) {
            DimensionTextMode.F
        } else {
            DimensionTextMode.A
        }
    }

    // M1 defaults to MSDF independently of diagnostic recording. Explicit test overrides persist.
    // The legacy synthetic mode menu remains a per-session override.
    var testMsdfEnabled by mutableStateOf(BuildConfig.DEFAULT_MSDF_ENABLED)
        private set

    // Independent, process-local test variant; signed M1 starts with the proposed range.
    var testExtendedMsdfRange by mutableStateOf(BuildConfig.DEFAULT_EXTENDED_MSDF_RANGE)
        private set
    val msdfTextRange get() = if (testExtendedMsdfRange) MsdfTextRange.EXTENDED else MsdfTextRange.LEGACY

    var testReducedZoom by mutableStateOf(BuildConfig.DEFAULT_REDUCED_EDITOR_ZOOM)
        private set
    val editorZoomLimit get() = if (testReducedZoom) EditorZoomLimit.REDUCED else EditorZoomLimit.LEGACY

    fun updateTestReducedZoom(enabled: Boolean, context: EditorProbeContext) {
        if (!BuildConfig.ENABLE_STRESS_TOOLS || testReducedZoom == enabled) return
        if (diagnosticsRecording) stopDiagnostics()
        testReducedZoom = enabled
        refreshTestProbeSession(context)
    }

    fun updateTestExtendedMsdfRange(enabled: Boolean, context: EditorProbeContext) {
        if (!BuildConfig.ENABLE_STRESS_TOOLS || testExtendedMsdfRange == enabled) return
        if (diagnosticsRecording) stopDiagnostics()
        testExtendedMsdfRange = enabled
        refreshTestProbeSession(context)
    }

    fun updateTestMsdfEnabled(enabled: Boolean, preferences: SharedPreferences?, context: EditorProbeContext) {
        if (!BuildConfig.ENABLE_STRESS_TOOLS) return
        if (diagnosticsRecording) stopDiagnostics()
        testMsdfEnabled = enabled
        preferences?.edit()?.putBoolean("test_msdf_enabled", enabled)?.apply()
        dimensionTextMode = if (enabled) DimensionTextMode.F else DimensionTextMode.A
        refreshTestProbeSession(context)
    }

    fun chooseDimensionTextMode(mode: DimensionTextMode, scenePhotoId: PhotoId, context: EditorProbeContext) {
        if (diagnosticsRecording) return
        val next = mode.forPhoto(scenePhotoId, BuildConfig.ENABLE_STRESS_TOOLS)
        if (dimensionTextMode == next) return
        dimensionTextMode = next
        refreshTestProbeSession(context)
    }

    var testPerformanceEnabled by mutableStateOf(false)
        private set
    var testRamEnabled by mutableStateOf(false)
        private set
    val testProbe = EditorPerformanceProbe()
    var testProbeSessionId by mutableStateOf(0L)
        private set
    var pendingPerformanceExport: String? = null
    private var testProbeForeground = false

    fun setTestProbeForeground(active: Boolean, context: EditorProbeContext) {
        if (!BuildConfig.ENABLE_STRESS_TOOLS || testProbeForeground == active) return
        testProbeForeground = active
        refreshTestProbeSession(context)
    }

    fun updateTestPerformanceEnabled(enabled: Boolean, preferences: SharedPreferences?, context: EditorProbeContext) {
        if (!BuildConfig.ENABLE_STRESS_TOOLS || testPerformanceEnabled == enabled) return
        testPerformanceEnabled = enabled
        preferences?.edit()?.putBoolean("test_performance_enabled", enabled)?.apply()
        refreshTestProbeSession(context)
    }

    fun updateTestRamEnabled(enabled: Boolean, preferences: SharedPreferences?, context: EditorProbeContext) {
        if (!BuildConfig.ENABLE_STRESS_TOOLS || testRamEnabled == enabled) return
        testRamEnabled = enabled
        preferences?.edit()?.putBoolean("test_ram_enabled", enabled)?.apply()
        refreshTestProbeSession(context)
    }

    fun clearTestProbeResults(context: EditorProbeContext) {
        testProbe.clear()
        refreshTestProbeSession(context)
    }

    fun refreshTestProbeSession(context: EditorProbeContext) {
        if (!BuildConfig.ENABLE_STRESS_TOOLS) return
        if (!testProbeForeground) {
            testProbe.stop()
            testProbeSessionId = 0L
            return
        }
        val owner = context.photoId
        val scope = when (owner) {
            null -> ProbeScope.CLOSED
            PhotoId.SYNTHETIC_WORKBENCH -> ProbeScope.SYNTHETIC
            else -> ProbeScope.PHOTO
        }
        testProbeSessionId = testProbe.start(scope, dimensionTextMode.takeIf { owner != null },
            testPerformanceEnabled && owner != null, testRamEnabled,
            if (owner == null) 0 else context.dimensionCount,
            msdfRange = msdfTextRange.takeIf { owner != null },
            zoomLimit = editorZoomLimit.takeIf { owner != null })
    }

    var diagnosticsEnabled by mutableStateOf(false)
        private set
    var diagnosticsRecording by mutableStateOf(false)
        private set
    var diagnosticsColdStartArmed by mutableStateOf(false)
        private set

    fun toggleColdStartDiagnostics(preferences: SharedPreferences?): Boolean {
        if (!BuildConfig.ENABLE_STRESS_TOOLS) return false
        val source = preferences ?: return false
        val next = !diagnosticsColdStartArmed
        // Persist before confirming the request: the user may force-stop immediately.
        if (!source.edit().putBoolean(COLD_START_DIAGNOSTICS_KEY, next).commit()) return false
        diagnosticsColdStartArmed = next
        return true
    }

    fun toggleDiagnostics() {
        if (diagnosticsEnabled) stopDiagnostics()
        diagnosticsEnabled = !diagnosticsEnabled
    }

    fun startDiagnostics() {
        if (!BuildConfig.ENABLE_STRESS_TOOLS || !diagnosticsEnabled || diagnosticsRecording) return
        lastDrawnObjects = null
        visibleDrawCandidates = null
        diagnostics.start()
        diagnosticsRecording = true
    }

    fun stopDiagnostics() {
        diagnostics.stop()
        diagnosticsRecording = false
    }

    fun resetDiagnostics() {
        stopDiagnostics()
        diagnostics.reset()
    }

    var pendingDiagnosticExport: String? = null
    var lastDrawnObjects: Int? = null
    var visibleDrawCandidates: Int? = null

    fun restorePreferences(source: SharedPreferences, context: EditorProbeContext) {
        if (BuildConfig.ENABLE_STRESS_TOOLS) {
            testMsdfEnabled = source.getBoolean("test_msdf_enabled", BuildConfig.DEFAULT_MSDF_ENABLED)
            testPerformanceEnabled = source.getBoolean("test_performance_enabled", false)
            testRamEnabled = source.getBoolean("test_ram_enabled", false)
            refreshTestProbeSession(context)
            diagnosticsColdStartArmed = source.getBoolean(COLD_START_DIAGNOSTICS_KEY, false)
            if (consumeColdStartDiagnosticRequest(diagnosticsColdStartArmed) {
                    source.edit().remove(COLD_START_DIAGNOSTICS_KEY).commit()
                }) {
                diagnosticsColdStartArmed = false
                diagnosticsEnabled = true
                startDiagnostics()
                diagnostics.coldStart()
            }
        }
    }
}
