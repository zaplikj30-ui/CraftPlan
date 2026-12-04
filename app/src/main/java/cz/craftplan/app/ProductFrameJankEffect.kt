package cz.craftplan.app

import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember

@Composable
internal fun rememberProductFrameJankSampler(
    state: PhotoEditorState, window: Window, active: Boolean,
): ProductFrameJankSampler? {
    if (!active) return null
    val sampler = remember(window) { ProductFrameJankSampler(System.nanoTime()) }
    val saving = state.saveStatus == DocumentSaveStatus.SAVING
    SideEffect { sampler.markSaving(saving, System.nanoTime()) }
    DisposableEffect(window, sampler) {
        val subscription = observeProductLateFrames(window, sampler,
            isRecording = { state.productDiagnosticsRecording },
            onLateFrame = state::recordProductLateFrame)
        onDispose { subscription?.close() }
    }
    return sampler
}

/** Android owns the clock and frame deadline; installation has no effect on editor state. */
internal fun observeProductLateFrames(
    window: Window,
    sampler: ProductFrameJankSampler,
    isRecording: () -> Boolean,
    onLateFrame: (ProductEditorDiagnosticBuffer.Event, Long, ProductEditorDiagnosticBuffer.FrameTiming) -> Unit,
): AutoCloseable? {
    var attached = true
    val listener = Window.OnFrameMetricsAvailableListener { _, data, _ ->
        if (attached && isRecording()) {
            val duration = data.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline = data.getMetric(FrameMetrics.DEADLINE)
            if (deadline > 0 && duration > deadline) {
                val vsync = data.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
                val event = sampler.onFrame(vsync, duration, deadline,
                    data.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1L)
                if (event != null) {
                        onLateFrame(event, vsync, ProductEditorDiagnosticBuffer.FrameTiming(duration, deadline))
                    }
            }
        }
    }
    try {
        window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
    } catch (_: IllegalStateException) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    }
    return AutoCloseable {
        if (attached) {
            attached = false
            try { window.removeOnFrameMetricsAvailableListener(listener) }
            catch (_: IllegalStateException) { }
            catch (_: IllegalArgumentException) { }
        }
    }
}
