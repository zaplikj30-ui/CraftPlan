package cz.craftplan.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun StressToolbarMenu(state: PhotoEditorState) {
    var open by remember { mutableStateOf(false) }
    var varied by remember { mutableStateOf(false) }
    val photoId = PhotoId.SYNTHETIC_WORKBENCH
    val total = state.scene.dimensions.size
    val export = rememberDiagnosticExport(state)
    Box {
        TextButton(onClick = { open = true }) {
            Text(stringResource(R.string.stress_toolbar, total))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.widthIn(max = 310.dp)) {
            DiagnosticActions(state, export) { open = false }
            for (mode in DimensionTextMode.entries) {
                val label = when (mode) {
                    DimensionTextMode.A -> R.string.diagnostic_dimension_text_a
                    DimensionTextMode.B -> R.string.diagnostic_dimension_text_b
                    DimensionTextMode.C -> R.string.diagnostic_dimension_text_c
                    DimensionTextMode.D -> R.string.diagnostic_dimension_text_d
                    DimensionTextMode.E -> R.string.diagnostic_dimension_text_e
                    DimensionTextMode.F -> R.string.diagnostic_dimension_text_f
                    DimensionTextMode.F_REFERENCE -> R.string.diagnostic_dimension_text_f_reference
                    DimensionTextMode.G -> R.string.diagnostic_dimension_text_g
                    DimensionTextMode.H -> R.string.diagnostic_dimension_text_h
                    DimensionTextMode.I -> R.string.diagnostic_dimension_text_i
                }
                DropdownMenuItem(
                    text = { Text(stringResource(label)) },
                    leadingIcon = { if (state.dimensionTextMode == mode) Text("✓") },
                    enabled = !state.diagnosticsRecording,
                    onClick = { state.chooseDimensionTextMode(mode); open = false },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(if (varied) R.string.stress_profile_varied else R.string.stress_profile_reference)) },
                enabled = !state.stressBusy && !state.diagnosticsRecording,
                onClick = { varied = !varied },
            )
            for (count in SyntheticDimensions.counts) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.stress_generate, count)) },
                    enabled = !state.stressBusy,
                    onClick = { state.generateStressBatch(photoId, count, varied) },
                )
            }
            val generated = state.scene.dimensions.count(DimensionIdentity::isPersistentSynthetic)
            DropdownMenuItem(
                text = { Text(stringResource(R.string.stress_clear)) },
                enabled = !state.stressBusy && generated > 0,
                onClick = { state.clearStressBatch(photoId) },
            )
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                Text(stringResource(R.string.stress_counts, total, generated))
                if (state.stressBusy) Text(stringResource(R.string.stress_working))
                state.stressGenerationMs?.let { Text(stringResource(R.string.stress_generation_ms, it)) }
                if (state.diagnostics.hasSession) {
                    val snapshot = state.diagnostics.metrics.snapshot()
                    if (snapshot.draws > 0) Text(stringResource(R.string.stress_draw, snapshot.maxDrawMs, snapshot.draws))
                    if (snapshot.hits > 0) Text(stringResource(R.string.stress_hit, snapshot.maxHitMs, snapshot.hits))
                }
            }
        }
    }
}
