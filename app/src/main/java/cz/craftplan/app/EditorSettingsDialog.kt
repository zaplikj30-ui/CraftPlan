package cz.craftplan.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

// Keep the editor mounted while settings are open. Only app preferences change.
@Composable
internal fun EditorSettingsDialog(
    state: PhotoEditorState, onOpenBackup: (() -> Unit)? = null,
    backupLabel: Int = R.string.backup_settings,
    onOpenPhotoSettings: (() -> Unit)? = null, onDismiss: () -> Unit,
) {
    var diagnosticHistoryOpen by rememberSaveable { mutableStateOf(false) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.editor_settings), style = MaterialTheme.typography.headlineSmall)
                        TextButton(onClick = onDismiss) { Text(stringResource(R.string.dimension_move_done)) }
                    }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        if (onOpenPhotoSettings != null) {
                            TextButton(onClick = onOpenPhotoSettings) {
                                Text(stringResource(R.string.organization_photo_settings))
                            }
                        }
                        if (onOpenBackup != null) {
                            TextButton(onClick = onOpenBackup) { Text(stringResource(backupLabel)) }
                        }
                        Text(
                            stringResource(R.string.editor_status_bar_settings),
                            modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.titleSmall,
                        )
                        EditorStatusBarControls(
                            hidePortrait = state.statusBarSettings.hidden(portrait = true),
                            hideLandscape = state.statusBarSettings.hidden(portrait = false),
                            onHiddenChange = state::setStatusBarHidden,
                        )
                        Row(
                            Modifier.fillMaxWidth().toggleable(
                                value = state.productDiagnosticsEnabled,
                                role = Role.Switch,
                                onValueChange = state::updateProductDiagnosticsEnabled,
                            ).padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.product_diagnostics_title),
                                    style = MaterialTheme.typography.bodyLarge)
                                Text(stringResource(if (state.productDiagnosticsFaulted)
                                    R.string.product_diagnostics_fault else R.string.product_diagnostics_detail),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                            Switch(checked = state.productDiagnosticsEnabled, onCheckedChange = null)
                        }
                        TextButton(onClick = { diagnosticHistoryOpen = true }) {
                            Text(stringResource(R.string.product_diagnostics_history))
                        }
                        Text(stringResource(R.string.camera_settings_section),
                            Modifier.padding(top = 16.dp, bottom = 8.dp),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.titleSmall)
                        CameraPreviewSetting(state)
                        if (onOpenPhotoSettings == null) {
                            Text(stringResource(R.string.photo_settings_section),
                                Modifier.padding(top = 16.dp, bottom = 8.dp),
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.titleSmall)
                            Column(
                                modifier = Modifier.semantics { testTagsAsResourceId = BuildConfig.ENABLE_STRESS_TOOLS },
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                for (forCamera in listOf(true, false)) {
                                    val label = stringResource(if (forCamera) R.string.photo_quality_camera_default
                                        else R.string.photo_quality_import_default)
                                    val current = if (forCamera) state.photoQualityPreferences.camera
                                        else state.photoQualityPreferences.imported
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                        PhotoQualityPicker(current, enabled = true,
                                            select = { state.setDefaultPhotoQuality(forCamera, it) }, label = label,
                                            buttonTestTag = if (!BuildConfig.ENABLE_STRESS_TOOLS) null
                                                else if (forCamera) "settings_camera_quality" else "settings_import_quality",
                                        )
                                    }
                                }
                            }
                        }
                        Text(stringResource(R.string.editor_settings_help_section),
                            Modifier.padding(top = 16.dp, bottom = 8.dp),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.titleSmall)
                        Row(
                            Modifier.fillMaxWidth().toggleable(
                                value = state.toolbarHintsEnabled,
                                role = Role.Switch,
                                onValueChange = state::updateToolbarHintsEnabled,
                            ).padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.editor_settings_toolbar_hints),
                                    style = MaterialTheme.typography.bodyLarge)
                                Text(stringResource(R.string.editor_settings_toolbar_hints_detail),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                            Switch(checked = state.toolbarHintsEnabled, onCheckedChange = null)
                        }
                        if (BuildConfig.ENABLE_STRESS_TOOLS) TestToolsSettings(state)
                        Text(
                            stringResource(R.string.editor_settings_toolbar_section),
                            Modifier.padding(top = 16.dp, bottom = 8.dp),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.titleSmall,
                        )
                        TextButton(
                            enabled = state.toolbarLayout != ToolbarLayout.Default,
                            onClick = state::resetToolbarLayout,
                        ) {
                            Text(stringResource(R.string.editor_settings_toolbar_reset))
                        }
                        Text(
                            stringResource(R.string.about_app),
                            Modifier.padding(top = 16.dp, bottom = 8.dp),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.titleSmall,
                        )
                        InstalledVersionText(Modifier.padding(bottom = 16.dp))
                    }
                }
            }
        }
    }
    if (diagnosticHistoryOpen) {
        ProductDiagnosticHistoryDialog(state) { diagnosticHistoryOpen = false }
    }
}

@Composable
internal fun InstalledVersionText(modifier: Modifier = Modifier) {
    val number = BuildConfig.M1_BUILD_NUMBER
    val label = if (number > 0) {
        stringResource(R.string.installed_version, BuildConfig.VERSION_NAME, number)
    } else {
        stringResource(R.string.installed_local_version, BuildConfig.VERSION_NAME)
    }
    Text(label, modifier = modifier, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun EditorStatusBarControls(
    hidePortrait: Boolean,
    hideLandscape: Boolean,
    onHiddenChange: (portrait: Boolean, hidden: Boolean) -> Unit,
) {
    Text(
        stringResource(R.string.editor_status_bar_explanation),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
    for (portrait in listOf(true, false)) {
        val visible = !(if (portrait) hidePortrait else hideLandscape)
        Row(
            Modifier.fillMaxWidth().toggleable(
                value = visible,
                role = Role.Switch,
                onValueChange = { onHiddenChange(portrait, !it) },
            ).padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(if (portrait) R.string.editor_status_bar_portrait else R.string.editor_status_bar_landscape),
                Modifier.weight(1f),
            )
            Switch(checked = visible, onCheckedChange = null)
        }
    }
}
