@file:Suppress("UNUSED_PARAMETER")

package cz.craftplan.app

import android.content.SharedPreferences

internal class EditorDiagnosticSession {
    val diagnostics = EditorDiagnostics()
    var diagnosticGripBounds: DiagnosticGripBounds?
        get() = null
        set(value) {}
    var diagnosticSharedGripBounds: DiagnosticGripBounds?
        get() = null
        set(value) {}
    var dimensionTextMode = DimensionTextMode.A
        private set
    val msdfTextRange get() = EditorRenderingDefaults.configured.msdfRange
    val editorZoomLimit get() = EditorRenderingDefaults.configured.zoomLimit
    val diagnosticsEnabled get() = false
    val diagnosticsRecording get() = false

    fun resetTextMode(photoOpen: Boolean) {
        dimensionTextMode = if (photoOpen) EditorRenderingDefaults.configured.textMode else DimensionTextMode.A
    }

    fun refreshTestProbeSession(context: EditorProbeContext) = Unit
    fun setTestProbeForeground(active: Boolean, context: EditorProbeContext) = Unit
    fun stopDiagnostics() = Unit
    fun restorePreferences(source: SharedPreferences, context: EditorProbeContext) = Unit
}
