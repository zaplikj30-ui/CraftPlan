package cz.craftplan.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun TestToolsSettings(state: PhotoEditorState) {
    if (!BuildConfig.ENABLE_STRESS_TOOLS) return
    Text(stringResource(R.string.test_tools_section), Modifier.padding(top = 16.dp, bottom = 8.dp),
        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
    TestToolSwitch(stringResource(R.string.editor_settings_msdf),
        stringResource(R.string.editor_settings_msdf_detail), state.testMsdfEnabled, state::updateTestMsdfEnabled)
    TestToolSwitch(stringResource(R.string.test_msdf_extended_title),
        stringResource(R.string.test_msdf_extended_detail), state.testExtendedMsdfRange, state::updateTestExtendedMsdfRange)
    TestToolSwitch(stringResource(R.string.test_reduced_zoom_title),
        stringResource(R.string.test_reduced_zoom_detail), state.testReducedZoom, state::updateTestReducedZoom)
    TestToolSwitch(stringResource(R.string.test_performance_title),
        stringResource(R.string.test_performance_detail), state.testPerformanceEnabled, state::updateTestPerformanceEnabled)
    TestToolSwitch(stringResource(R.string.test_ram_title),
        stringResource(R.string.test_ram_detail), state.testRamEnabled, state::updateTestRamEnabled)
    val export = rememberPerformanceProbeExport(state)
    TextButton(onClick = export) { Text(stringResource(R.string.test_performance_export)) }
    TextButton(onClick = state::clearTestProbeResults) { Text(stringResource(R.string.test_performance_clear)) }
    NativeProfileSettings()
    if (state.currentPhoto == null) return
    Text(stringResource(R.string.test_overlay_help), style = MaterialTheme.typography.bodyMedium)
    Text(stringResource(R.string.test_overlay_count, state.testOverlay.size))
    for (row in SyntheticDimensions.transientCounts.chunked(3)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            for (count in row) {
                TextButton(enabled = !state.testOverlayBusy, onClick = { state.generateTestOverlay(count) }) {
                    Text(count.toString())
                }
            }
        }
    }
    var input by remember { mutableStateOf("200") }
    val count = input.toIntOrNull()?.takeIf { it in 1..SyntheticDimensions.MAX_TRANSIENT_COUNT }
    OutlinedTextField(value = input, onValueChange = { input = it.take(5) },
        modifier = Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(stringResource(R.string.test_overlay_custom)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        isError = count == null)
    TextButton(enabled = !state.testOverlayBusy && count != null,
        onClick = { count?.let(state::generateTestOverlay) }) {
        Text(stringResource(R.string.test_overlay_generate))
    }
    if (state.testOverlayBusy) Text(stringResource(R.string.stress_working))
    if (state.testOverlayFailed) Text(stringResource(R.string.test_overlay_failed), color = MaterialTheme.colorScheme.error)
    TextButton(enabled = state.testOverlayBusy || state.testOverlay.isNotEmpty(), onClick = state::clearTestOverlay) {
        Text(stringResource(R.string.test_overlay_clear))
    }
}

@Composable
internal fun TestToolSwitch(title: String, detail: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Switch, onValueChange = change)
        .padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}
