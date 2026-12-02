package cz.craftplan.app

import android.app.ActivityManager
import android.app.Application

internal val PhotoEditorState.stressBusy get() = stressSession.stressBusy
internal val PhotoEditorState.stressGenerationMs get() = stressSession.stressGenerationMs
internal val PhotoEditorState.testOverlayBusy get() = stressSession.testOverlayBusy
internal val PhotoEditorState.testOverlayFailed get() = stressSession.testOverlayFailed

internal fun PhotoEditorState.generateStressBatch(photoId: PhotoId, count: Int, varied: Boolean = false) =
    stressSession.generateStressBatch(photoId, count, varied, { scene }, ::applyDimensionChange)

internal fun PhotoEditorState.clearStressBatch(photoId: PhotoId) =
    stressSession.clearStressBatch(photoId, scene, ::applyDimensionChange)

internal fun PhotoEditorState.generateTestOverlay(count: Int) =
    stressSession.generateTestOverlay(count, { overlayOwner() }, { isOverlayMemoryLow() }, ::refreshTestProbeSession)

internal fun PhotoEditorState.clearTestOverlay() = stressSession.clearTestOverlay(::refreshTestProbeSession)

private fun PhotoEditorState.overlayOwner(): PhotoId? = currentPhoto?.id?.takeIf { photo != null && scene.photoId == it }

private fun PhotoEditorState.isOverlayMemoryLow(): Boolean {
    val memory = ActivityManager.MemoryInfo()
    getApplication<Application>().getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
    return memory.lowMemory
}
