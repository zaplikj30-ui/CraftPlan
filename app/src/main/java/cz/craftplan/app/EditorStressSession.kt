package cz.craftplan.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns stress generation jobs and transient fixtures for one editor ViewModel. */
internal class EditorStressSession(
    private val scope: CoroutineScope,
    private val diagnostics: EditorDiagnostics,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    var stressBusy by mutableStateOf(false)
        private set
    var stressGenerationMs by mutableStateOf<Double?>(null)
        private set
    private var stressJob: Job? = null

    fun generateStressBatch(
        photoId: PhotoId, count: Int, varied: Boolean,
        currentScene: () -> DimensionScene, applyDimensionChange: (DimensionScene) -> Boolean,
    ) {
        if (!BuildConfig.ENABLE_STRESS_TOOLS || photoId != PhotoId.SYNTHETIC_WORKBENCH || currentScene().photoId != photoId ||
            count !in SyntheticDimensions.counts || stressBusy
        ) return
        stressBusy = true
        diagnostics.action(DiagnosticAction.GENERATE, DiagnosticResult.START, detail = count)
        stressJob = scope.launch {
            try {
                val (batch, elapsed) = withContext(workerDispatcher) {
                    val start = System.nanoTime()
                    val dimensions = SyntheticDimensions.generate(photoId, count, varied)
                    dimensions to (System.nanoTime() - start) / 1_000_000.0
                }
                stressGenerationMs = elapsed
                // Use the current scene: manual edits made while the worker ran must survive.
                applyDimensionChange(currentScene().replaceSynthetic(batch))
                diagnostics.action(DiagnosticAction.GENERATE, DiagnosticResult.APPLIED, detail = elapsed * 1_000_000)
            } catch (canceled: CancellationException) {
                diagnostics.action(DiagnosticAction.GENERATE, DiagnosticResult.CANCELED)
                throw canceled
            } finally {
                stressBusy = false
            }
        }
    }

    fun clearStressBatch(photoId: PhotoId, scene: DimensionScene, applyDimensionChange: (DimensionScene) -> Boolean) {
        if (!BuildConfig.ENABLE_STRESS_TOOLS || photoId != PhotoId.SYNTHETIC_WORKBENCH || scene.photoId != photoId || stressBusy) return
        stressGenerationMs = null
        applyDimensionChange(scene.replaceSynthetic(emptyList()))
        diagnostics.action(DiagnosticAction.CLEAR_BATCH, DiagnosticResult.APPLIED)
    }

    fun cancelStressGeneration() { stressJob?.cancel() }

    // Test fixtures intentionally never enter scene, history, autosave or editor callbacks.
    var testOverlay by mutableStateOf<List<PhotoDimension>>(emptyList())
        private set
    var testOverlayBusy by mutableStateOf(false)
        private set
    var testOverlayFailed by mutableStateOf(false)
        private set
    private var testOverlayJob: Job? = null
    private var testOverlayEpoch = 0L

    fun generateTestOverlay(
        count: Int, currentOwner: () -> PhotoId?, isMemoryLow: () -> Boolean, refreshProbe: () -> Unit,
    ) {
        if (!BuildConfig.ENABLE_STRESS_TOOLS) return
        val owner = currentOwner() ?: return
        if (count !in 1..SyntheticDimensions.MAX_TRANSIENT_COUNT || testOverlayBusy) return
        val epoch = ++testOverlayEpoch
        testOverlayBusy = true
        testOverlayFailed = false
        testOverlayJob = scope.launch {
            try {
                val batch = withContext(workerDispatcher) {
                    val context = currentCoroutineContext()
                    // Refuse a new stress allocation under reported system memory pressure.
                    if (isMemoryLow()) null else SyntheticDimensions.generateTransient(owner, count) { context.ensureActive() }
                }
                if (epoch == testOverlayEpoch && currentOwner() == owner) {
                    if (batch == null) testOverlayFailed = true
                    else {
                        testOverlay = batch
                        refreshProbe()
                    }
                }
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (_: RuntimeException) {
                if (epoch == testOverlayEpoch) testOverlayFailed = true
            } catch (_: OutOfMemoryError) {
                if (epoch == testOverlayEpoch) testOverlayFailed = true
            } finally {
                if (epoch == testOverlayEpoch) {
                    testOverlayBusy = false
                    testOverlayJob = null
                }
            }
        }
    }

    fun clearTestOverlay(refreshProbe: () -> Unit) {
        val hadOverlay = testOverlay.isNotEmpty()
        resetTestOverlay()
        if (hadOverlay) refreshProbe()
    }

    fun resetTestOverlay() {
        testOverlayEpoch++
        testOverlayJob?.cancel()
        testOverlayJob = null
        testOverlayBusy = false
        testOverlayFailed = false
        testOverlay = emptyList()
    }
}
