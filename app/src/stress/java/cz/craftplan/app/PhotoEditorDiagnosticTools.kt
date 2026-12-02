package cz.craftplan.app

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val PhotoEditorState.testProbe get() = diagnosticSession.testProbe

internal val PhotoEditorState.testProbeSessionId get() = diagnosticSession.testProbeSessionId

internal val PhotoEditorState.testMsdfEnabled get() = diagnosticSession.testMsdfEnabled

internal val PhotoEditorState.testExtendedMsdfRange get() = diagnosticSession.testExtendedMsdfRange

internal val PhotoEditorState.testReducedZoom get() = diagnosticSession.testReducedZoom

internal val PhotoEditorState.testPerformanceEnabled get() = diagnosticSession.testPerformanceEnabled

internal val PhotoEditorState.testRamEnabled get() = diagnosticSession.testRamEnabled

internal val PhotoEditorState.diagnosticsColdStartArmed get() = diagnosticSession.diagnosticsColdStartArmed

internal var PhotoEditorState.pendingPerformanceExport: String?
        get() = diagnosticSession.pendingPerformanceExport
        set(value) { diagnosticSession.pendingPerformanceExport = value }

internal var PhotoEditorState.pendingDiagnosticExport: String?
        get() = diagnosticSession.pendingDiagnosticExport
        set(value) { diagnosticSession.pendingDiagnosticExport = value }

internal var PhotoEditorState.lastDrawnObjects: Int?
        get() = diagnosticSession.lastDrawnObjects
        set(value) { diagnosticSession.lastDrawnObjects = value }

internal var PhotoEditorState.visibleDrawCandidates: Int?
        get() = diagnosticSession.visibleDrawCandidates
        set(value) { diagnosticSession.visibleDrawCandidates = value }

internal fun PhotoEditorState.updateTestReducedZoom(enabled: Boolean) = diagnosticSession.updateTestReducedZoom(enabled, probeContext())

internal fun PhotoEditorState.updateTestExtendedMsdfRange(enabled: Boolean) = diagnosticSession.updateTestExtendedMsdfRange(enabled, probeContext())

internal fun PhotoEditorState.updateTestMsdfEnabled(enabled: Boolean) =
        diagnosticSession.updateTestMsdfEnabled(enabled, diagnosticPreferences, probeContext())

internal fun PhotoEditorState.chooseDimensionTextMode(mode: DimensionTextMode) =
        diagnosticSession.chooseDimensionTextMode(mode, scene.photoId, probeContext())

internal fun PhotoEditorState.updateTestPerformanceEnabled(enabled: Boolean) =
        diagnosticSession.updateTestPerformanceEnabled(enabled, diagnosticPreferences, probeContext())

internal fun PhotoEditorState.updateTestRamEnabled(enabled: Boolean) =
        diagnosticSession.updateTestRamEnabled(enabled, diagnosticPreferences, probeContext())

internal fun PhotoEditorState.clearTestProbeResults() = diagnosticSession.clearTestProbeResults(probeContext())

internal fun PhotoEditorState.toggleColdStartDiagnostics(): Boolean = diagnosticSession.toggleColdStartDiagnostics(diagnosticPreferences)

internal fun PhotoEditorState.toggleDiagnostics() = diagnosticSession.toggleDiagnostics()

internal fun PhotoEditorState.startDiagnostics() = diagnosticSession.startDiagnostics()

internal fun PhotoEditorState.resetDiagnostics() = diagnosticSession.resetDiagnostics()

internal fun PhotoEditorState.writeDiagnosticExport(resolver: ContentResolver, uri: Uri, data: String, finished: (Boolean) -> Unit) {
    viewModelScope.launch {
        val saved = withContext(Dispatchers.IO) {
            try {
                val output = resolver.openOutputStream(uri) ?: throw IOException("No output stream")
                output.bufferedWriter(Charsets.UTF_8).use { it.write(data) }
                true
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
        finished(saved)
    }
}
