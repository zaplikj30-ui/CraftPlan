package cz.craftplan.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle

internal class CameraOutputProvider : FileProvider()

private const val CameraGrant = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

private fun cameraUri(context: Context, id: PhotoId): Uri = FileProvider.getUriForFile(
    context, "${context.packageName}.camera-output", CameraCaptureStore.outputFile(context.filesDir, id),
)

internal fun revokeCameraOutput(context: Context, id: PhotoId) =
    context.revokeUriPermission(cameraUri(context, id), CameraGrant)

private class TakeFullPhoto : ActivityResultContracts.TakePicture() {
    override fun createIntent(context: Context, input: Uri): Intent = super.createIntent(context, input).apply {
        clipData = ClipData.newRawUri("CraftPlan", input)
        addFlags(CameraGrant)
    }
}

internal const val BUILT_IN_CAPTURE_ID = "cz.craftplan.app.capture_id"
internal const val BUILT_IN_CAPTURE_CONTINUATION = "cz.craftplan.app.capture_continuation"
internal const val BUILT_IN_CAPTURE_ZOOM = "cz.craftplan.app.capture_zoom"
// CANCELED also covers a destroyed Activity or a failed writer; only this code proves no writer started.
internal const val BUILT_IN_UNUSED = android.app.Activity.RESULT_FIRST_USER
internal const val BUILT_IN_WRITE_FAILED = android.app.Activity.RESULT_FIRST_USER + 1

private data class CameraCaptureResult(val code: Int, val zoom: Float?)

private class TakePhoto(
    private val builtIn: Boolean,
    private val continuation: Boolean,
    private val zoom: Float?,
) : ActivityResultContract<PhotoId, CameraCaptureResult>() {
    override fun createIntent(context: Context, input: PhotoId): Intent =
        if (builtIn) Intent(context, CameraPreviewActivity::class.java)
            .putExtra(BUILT_IN_CAPTURE_ID, input.name)
            .putExtra(BUILT_IN_CAPTURE_CONTINUATION, continuation)
            .apply { if (zoom != null) putExtra(BUILT_IN_CAPTURE_ZOOM, zoom) }
        else TakeFullPhoto().createIntent(context, cameraUri(context, input))

    override fun parseResult(resultCode: Int, intent: Intent?): CameraCaptureResult = CameraCaptureResult(
        resultCode,
        if (builtIn && resultCode == android.app.Activity.RESULT_OK)
            validBuiltInZoom(intent?.getFloatExtra(BUILT_IN_CAPTURE_ZOOM, Float.NaN))
        else null,
    )
}

/** Result keys belong to an attempt, so a late result can never be attached to a different photo. */
internal class SystemPhotoCamera(
    private val activity: ComponentActivity,
    private val state: PhotoEditorState,
) {
    private var active: PhotoId? = null
    private var launcher: ActivityResultLauncher<PhotoId>? = null
    private var mode = CameraResultMode.CRAFTPLAN_PREVIEW
    private var builtIn = false
    private val zoomContinuation = BuiltInZoomContinuation()

    fun restore(saved: Bundle?) {
        zoomContinuation.record(builtIn = true, successful = true, ratio = saved?.getFloat(SavedZoom, Float.NaN))
        val name = saved?.getString(SavedAttempt) ?: run {
            state.updateCaptureInFlight(null)
            return
        }
        val id = try {
            PhotoId(name).takeUnless { it == PhotoId.SYNTHETIC_WORKBENCH }
        } catch (_: IllegalArgumentException) {
            null
        }
        val restoredMode = if (saved.getBoolean(SavedDirectMode)) CameraResultMode.DIRECT_AFTER_SUCCESS
            else CameraResultMode.CRAFTPLAN_PREVIEW
        if (id == null) state.updateCaptureInFlight(null) else register(id, restoredMode, saved.getBoolean(SavedBuiltIn))
    }

    fun save(out: Bundle) {
        out.putString(SavedAttempt, active?.name)
        out.putBoolean(SavedDirectMode, mode == CameraResultMode.DIRECT_AFTER_SUCCESS)
        out.putBoolean(SavedBuiltIn, builtIn)
        zoomContinuation.ratio?.let { out.putFloat(SavedZoom, it) }
    }

    fun launch(
        id: PhotoId, resultMode: CameraResultMode = CameraResultMode.CRAFTPLAN_PREVIEW,
        builtIn: Boolean = false, continuation: Boolean = false,
    ) {
        val zoom = zoomContinuation.take(builtIn, continuation)
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            state.cameraLaunchFailed(id, "CAMERA_CAPTURE / LAUNCH_INTERRUPTED", writerNeverStarted = true)
            return
        }
        try {
            abandon()
            register(id, resultMode, builtIn, continuation, zoom)
            checkNotNull(launcher).launch(id)
        } catch (error: Exception) {
            if (active == id) {
                unregister()
                state.updateCaptureInFlight(null)
            }
            state.cameraLaunchFailed(id, cameraLaunchFailureCode(error))
        }
    }

    fun stopWaiting() {
        zoomContinuation.clear()
        try {
            abandon()
        } catch (error: Exception) {
            state.reportCameraError(error)
        }
    }

    private fun abandon() {
        active?.let { revokeCameraOutput(activity, it) }
        unregister()
        state.updateCaptureInFlight(null)
    }

    private fun register(
        id: PhotoId, resultMode: CameraResultMode, builtIn: Boolean, continuation: Boolean = false,
        zoom: Float? = null,
    ) {
        active = id
        val confirmationMode = if (builtIn) CameraResultMode.CRAFTPLAN_PREVIEW else resultMode
        mode = confirmationMode
        this.builtIn = builtIn
        state.updateCaptureInFlight(id)
        // Use the attempt key also when the Activity is recreated over the system camera.
        val registered = activity.activityResultRegistry.register(
            "take-photo-${id.name}", TakePhoto(builtIn, continuation, zoom),
        ) { result ->
            if (active == id) {
                val code = result.code
                zoomContinuation.record(builtIn, code == android.app.Activity.RESULT_OK, result.zoom)
                unregister()
                state.updateCaptureInFlight(null)
                if (!builtIn || code == android.app.Activity.RESULT_OK || code == BUILT_IN_UNUSED) {
                    state.cameraResult(id, code == android.app.Activity.RESULT_OK, confirmationMode, builtIn,
                        writerNeverStarted = builtIn && code == BUILT_IN_UNUSED)
                } else {
                    state.interruptedBuiltInCapture(code == BUILT_IN_WRITE_FAILED)
                }
            }
        }
        // A pending result can be delivered synchronously by register().
        if (active == id) launcher = registered else registered.unregister()
    }

    fun unregister() {
        active = null
        launcher?.unregister()
        launcher = null
    }

    private companion object {
        const val SavedAttempt = "craftplan.system_camera_attempt"
        const val SavedBuiltIn = "craftplan.built_in_camera"
        const val SavedZoom = "craftplan.built_in_camera_zoom"
        const val SavedDirectMode = "craftplan.system_camera_direct"
    }
}

internal fun cameraLaunchFailureCode(error: Exception): String = if (error is ActivityNotFoundException) {
    "CAMERA_CAPTURE / CAMERA_UNAVAILABLE"
} else storageFailureCode(error, StoragePhase.CAMERA_CAPTURE)
