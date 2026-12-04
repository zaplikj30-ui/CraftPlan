package cz.craftplan.app

import androidx.compose.runtime.Composable
import kotlinx.coroutines.CoroutineScope

@Suppress("UNUSED_PARAMETER")
internal class EditorStressSession(scope: CoroutineScope, diagnostics: EditorDiagnostics) {
    val testOverlay: List<PhotoDimension> get() = emptyList()

    fun cancelStressGeneration() = Unit

    fun resetTestOverlay() = Unit
}

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun StressToolbarMenu(state: PhotoEditorState) = Unit

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun TestToolsSettings(state: PhotoEditorState) = Unit
