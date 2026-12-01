package cz.craftplan.app

import android.content.ActivityNotFoundException
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun EditorPerformanceProbeEffects(state: PhotoEditorState, window: Window) {
    if (!BuildConfig.ENABLE_STRESS_TOOLS) return
    val id = state.testProbeSessionId
    if (id == 0L) return
    val probe = state.testProbe
    if (state.testPerformanceEnabled && state.photo != null) {
        DisposableEffect(window, id) {
            val listener = Window.OnFrameMetricsAvailableListener { _, frame, dropped ->
                probe.frame(id, frame.getMetric(FrameMetrics.TOTAL_DURATION), frame.getMetric(FrameMetrics.DEADLINE),
                    dropped, frame.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                    gpuNs = frame.getMetric(FrameMetrics.GPU_DURATION),
                    uiWaitNs = frame.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION),
                    inputNs = frame.getMetric(FrameMetrics.INPUT_HANDLING_DURATION),
                    animationNs = frame.getMetric(FrameMetrics.ANIMATION_DURATION),
                    layoutNs = frame.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
                    drawNs = frame.getMetric(FrameMetrics.DRAW_DURATION),
                    syncNs = frame.getMetric(FrameMetrics.SYNC_DURATION),
                    commandNs = frame.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION),
                    swapNs = frame.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION))
            }
            val registered = try {
                window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
                true
            } catch (_: IllegalStateException) { false }
            catch (_: IllegalArgumentException) { false }
            probe.listener(id, registered)
            onDispose { if (registered) window.removeOnFrameMetricsAvailableListener(listener) }
        }
    }
    if (state.testRamEnabled) {
        LaunchedEffect(id) {
            while (true) {
                val sample = withContext(Dispatchers.Default) {
                    val runtime = Runtime.getRuntime()
                    // One detailed process sample off the UI thread, not per frame.
                    val info = runCatching { Debug.MemoryInfo().also { Debug.getMemoryInfo(it) } }.getOrNull()
                    val pss = info?.totalPss?.toLong()?.takeIf { it > 0 }
                        ?: runCatching { Debug.getPss().toLong() }.getOrNull()?.takeIf { it > 0 } ?: -1L
                    val graphics = runCatching { info?.getMemoryStat("summary.graphics")?.toLongOrNull() }
                        .getOrNull()?.takeIf { it >= 0 } ?: -1L
                    val native = runCatching { Debug.getNativeHeapAllocatedSize() }.getOrNull() ?: -1L
                    longArrayOf(pss, runtime.totalMemory() - runtime.freeMemory(), native, graphics)
                }
                probe.memory(id, sample[0], sample[1], sample[2], sample[3])
                delay(2_000)
            }
        }
    }
}

@Composable
internal fun rememberPerformanceProbeExport(state: PhotoEditorState): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val data = state.pendingPerformanceExport
        state.pendingPerformanceExport = null
        if (uri != null && data != null) {
            val app = context.applicationContext
            state.writeDiagnosticExport(app.contentResolver, uri, data) { saved ->
                android.widget.Toast.makeText(app,
                    if (saved) R.string.diagnostic_export_done else R.string.diagnostic_export_error,
                    android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    return {
        state.pendingPerformanceExport = "build=${BuildConfig.M1_BUILD_NUMBER} device=${Build.MANUFACTURER} ${Build.MODEL} android_api=${Build.VERSION.SDK_INT}\n" +
            state.testProbe.export()
        try {
            launcher.launch("craftplan-performance.txt")
        } catch (_: ActivityNotFoundException) {
            state.pendingPerformanceExport = null
            android.widget.Toast.makeText(context, R.string.diagnostic_export_error, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
