@file:Suppress("UNUSED_PARAMETER")

package cz.craftplan.app

import android.view.Window
import androidx.compose.runtime.Composable

@Composable
internal fun DiagnosticsRecordingEffects(state: PhotoEditorState, window: Window) = Unit

@Composable
internal fun EditorPerformanceProbeEffects(state: PhotoEditorState, window: Window) = Unit

@Composable
internal fun DiagnosticsOverlay(state: PhotoEditorState) = Unit

@Composable
internal fun HomeDiagnosticMenu(state: PhotoEditorState) = Unit

@Composable
internal fun KeypadWindowDiagnostics(diagnostics: EditorDiagnostics?) = Unit

internal fun configureEditorProbe(view: PhotoEditorView, state: PhotoEditorState) = Unit

internal fun configureEditorTestOverlay(view: PhotoEditorView, state: PhotoEditorState) = Unit

internal fun diagnosticDrawCounts(state: PhotoEditorState): (Int, Int) -> Unit = { _, _ -> }

@Composable
internal fun EditorTestOverlayStatus(state: PhotoEditorState) = Unit

@Composable
internal fun SavedPhotoTestInfo(media: StoredPhoto) = Unit
