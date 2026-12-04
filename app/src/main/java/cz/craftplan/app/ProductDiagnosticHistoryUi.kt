package cz.craftplan.app

import android.content.Intent
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed interface DiagnosticConfirm {
    data class Save(val capture: ProductDiagnosticCapture) : DiagnosticConfirm
    data class Delete(val ids: Set<UUID>) : DiagnosticConfirm
    data class Share(val text: String) : DiagnosticConfirm
}

@Composable
internal fun ProductDiagnosticHistoryDialog(state: PhotoEditorState, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val history = remember(context.applicationContext) {
        lazy {
            ProductDiagnosticHistory(
                File(context.applicationContext.noBackupFilesDir, "editor-diagnostics"),
                syncDirectory = ::syncPrivateDirectory,
            )
        }
    }
    val scope = rememberCoroutineScope()
    var reports by remember { mutableStateOf<List<ProductDiagnosticReport>?>(null) }
    var selected by remember { mutableStateOf(emptySet<UUID>()) }
    var confirmation by remember { mutableStateOf<DiagnosticConfirm?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }

    fun perform(operation: () -> List<ProductDiagnosticReport>) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { operation() }
                reports = result
                selected = selected.intersect(result.map { it.id }.toSet())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ProductDiagnosticHistory.Full) {
                error = R.string.product_diagnostics_full
            } catch (_: Exception) {
                error = R.string.product_diagnostics_io_error
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(history) { perform { history.value.list() } }
    val rows = reports.orEmpty()
    val atLimit = rows.size >= ProductDiagnosticHistory.LIMIT
    val active = state.productDiagnosticsRecording
    val chosen = rows.filter { it.id in selected }
    val strings = context.resources
    val date = remember(context) { DateFormat.getDateFormat(context) }
    val time = remember(context) { DateFormat.getTimeFormat(context) }
    fun dateTime(millis: Long): String = Date(millis).let { "${date.format(it)} ${time.format(it)}" }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.product_diagnostics_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(when {
                    state.productDiagnosticsFaulted -> R.string.product_diagnostics_fault
                    active -> R.string.product_diagnostics_recording
                    state.productDiagnosticsEnabled -> R.string.product_diagnostics_waiting
                    else -> R.string.product_diagnostics_off
                }))
                if (active) TextButton(enabled = !busy && reports != null && !atLimit,
                    onClick = {
                        state.captureProductDiagnostics()?.let { confirmation = DiagnosticConfirm.Save(it) }
                    }) { Text(stringResource(R.string.product_diagnostics_save)) }
                if (atLimit) Text(stringResource(R.string.product_diagnostics_full))
                error?.let { Text(stringResource(it)) }
                if (reports == null && !busy) TextButton(onClick = { perform { history.value.list() } }) {
                    Text(stringResource(R.string.product_diagnostics_reload))
                }
                if (reports != null && rows.isEmpty()) Text(stringResource(R.string.product_diagnostics_empty))
                if (rows.isNotEmpty()) {
                    TextButton(enabled = !busy, onClick = {
                        selected = if (selected.size == rows.size) emptySet() else rows.map { it.id }.toSet()
                    }) { Text(stringResource(if (selected.size == rows.size)
                        R.string.product_diagnostics_clear_selection else R.string.product_diagnostics_select_all)) }
                    rows.forEach { report ->
                        val checked = report.id in selected
                        Row(
                            Modifier.fillMaxWidth().toggleable(checked, enabled = !busy, role = Role.Checkbox) {
                                selected = if (it) selected + report.id else selected - report.id
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked, onCheckedChange = null)
                            Text(stringResource(R.string.product_diagnostics_entry,
                                dateTime(report.savedAtMillis), report.capture.samples.size, report.capture.dropped))
                        }
                    }
                    TextButton(enabled = !busy && chosen.isNotEmpty(), onClick = {
                        val preview = chosen.joinToString("\n\n") { report ->
                            strings.getString(
                                R.string.product_diagnostics_entry, dateTime(report.savedAtMillis),
                                report.capture.samples.size, report.capture.dropped,
                            ) + "\n" + report.capture.samples.joinToString("\n") { sample ->
                                val label = when (sample.event) {
                                    ProductEditorDiagnosticBuffer.Event.FRAME_LATE_PAN ->
                                        strings.getString(R.string.product_diagnostics_late_pan)
                                    ProductEditorDiagnosticBuffer.Event.FRAME_LATE_ZOOM ->
                                        strings.getString(R.string.product_diagnostics_late_zoom)
                                    ProductEditorDiagnosticBuffer.Event.FRAME_LATE_DURING_SAVE ->
                                        strings.getString(R.string.product_diagnostics_late_save)
                                    else -> sample.event.name
                                }
                                val timing = sample.frameTiming
                                val details = when {
                                    timing != null -> strings.getString(
                                        R.string.product_diagnostics_frame_timing,
                                        timing.durationNanos / 1_000_000.0,
                                        timing.deadlineNanos / 1_000_000.0,
                                        timing.overrunNanos / 1_000_000.0,
                                    )
                                    sample.event.isLateFrame ->
                                        strings.getString(R.string.product_diagnostics_legacy_timing)
                                    else -> ""
                                }
                                strings.getString(
                                    R.string.product_diagnostics_event_line,
                                    sample.elapsedNanos / 1_000_000_000.0, label, details,
                                )
                            } + if (report.capture.samples.any { it.event.isLateFrame }) {
                                "\n" + strings.getString(R.string.product_diagnostics_sample_note)
                            } else ""
                        }
                        confirmation = DiagnosticConfirm.Share(preview)
                    }) { Text(stringResource(R.string.product_diagnostics_preview)) }
                    TextButton(enabled = !busy && chosen.isNotEmpty(), onClick = {
                        confirmation = DiagnosticConfirm.Delete(chosen.map { it.id }.toSet())
                    }) { Text(stringResource(R.string.product_diagnostics_delete_selected)) }
                    TextButton(enabled = !busy, onClick = {
                        confirmation = DiagnosticConfirm.Delete(rows.map { it.id }.toSet())
                    }) { Text(stringResource(R.string.product_diagnostics_delete_all)) }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.dimension_move_done)) }
        },
    )
    confirmation?.let { action ->
        val title = when (action) {
            is DiagnosticConfirm.Save -> R.string.product_diagnostics_confirm_save
            is DiagnosticConfirm.Delete -> R.string.product_diagnostics_confirm_delete
            is DiagnosticConfirm.Share -> R.string.product_diagnostics_preview
        }
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(stringResource(title)) },
            text = {
                when (action) {
                    is DiagnosticConfirm.Save -> Text(stringResource(R.string.product_diagnostics_save_description))
                    is DiagnosticConfirm.Delete -> Text(stringResource(R.string.product_diagnostics_delete_description,
                        action.ids.size))
                    is DiagnosticConfirm.Share -> Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(action.text)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmation = null
                    when (action) {
                        is DiagnosticConfirm.Save -> perform { history.value.save(action.capture) }
                        is DiagnosticConfirm.Delete -> perform { history.value.delete(action.ids) }
                        is DiagnosticConfirm.Share -> {
                            try {
                                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, action.text)
                                }, null))
                            } catch (_: RuntimeException) {
                                error = R.string.product_diagnostics_share_error
                            }
                        }
                    }
                }) { Text(stringResource(when (action) {
                    is DiagnosticConfirm.Save -> R.string.product_diagnostics_save
                    is DiagnosticConfirm.Delete -> R.string.product_diagnostics_delete_confirm
                    is DiagnosticConfirm.Share -> R.string.product_diagnostics_share
                })) }
            },
            dismissButton = {
                TextButton(onClick = { confirmation = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
