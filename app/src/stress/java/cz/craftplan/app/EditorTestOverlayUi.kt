package cz.craftplan.app

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

internal fun configureEditorProbe(view: PhotoEditorView, state: PhotoEditorState) {
    view.testProbeSessionId = state.testProbeSessionId
    view.testProbe = state.testProbe.takeIf {
        BuildConfig.ENABLE_STRESS_TOOLS && state.testProbeSessionId != 0L
    }
}

internal fun configureEditorTestOverlay(view: PhotoEditorView, state: PhotoEditorState) {
    view.testOverlay = state.testOverlay
}

internal fun diagnosticDrawCounts(state: PhotoEditorState): (Int, Int) -> Unit = { drawn, visible ->
    state.lastDrawnObjects = drawn
    state.visibleDrawCandidates = visible
}

@Composable
internal fun EditorTestOverlayStatus(toolbarState: PhotoEditorState) {
    if (BuildConfig.ENABLE_STRESS_TOOLS && toolbarState.testOverlay.isNotEmpty()) {
        Text(stringResource(R.string.test_overlay_count, toolbarState.testOverlay.size),
            Modifier.background(MaterialTheme.colorScheme.errorContainer, MaterialTheme.shapes.small)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
internal fun SavedPhotoTestInfo(media: StoredPhoto) {
    // Temporary M1 comparison aid: use the verified stored raster, never the preview.
    if (BuildConfig.ENABLE_STRESS_TOOLS && media.id != PhotoId.SYNTHETIC_WORKBENCH) {
        val (width, height) = photoDimensions(media.width, media.height, media.storedOrientation)
        val quality = requireNotNull(PhotoQuality.fromStoredName(media.quality))
        Text(
            stringResource(R.string.photo_saved_file_info, stringResource(quality.label),
                width, height, Formatter.formatFileSize(LocalContext.current, media.size.toLong())),
            Modifier.background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.small)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
        )
    }
}
