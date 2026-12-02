package cz.craftplan.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val editorState by viewModels<PhotoEditorState>()
    private val systemCamera by lazy { SystemPhotoCamera(this, editorState) }
    // RAM-only: after Activity recreation do not automatically repeat an old destructive retake.
    private var pendingCameraPermission: SystemCameraRequest? = null
    private val systemCameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = pendingCameraPermission
        pendingCameraPermission = null
        if (granted && request != null) {
            lifecycleScope.launch {
                lifecycle.withResumed {
                    if (!launchSystemPhoto(request)) {
                        Toast.makeText(this@MainActivity, R.string.camera_permission_retry, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } else {
            Toast.makeText(this, if (granted) R.string.camera_permission_retry
                else R.string.camera_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestSystemPhoto() {
        // Declaring CAMERA for CameraX also makes ACTION_IMAGE_CAPTURE require it.
        // Do not allocate an attempt or reject a retake before permission is granted.
        if (pendingCameraPermission != null) return
        val request = SystemCameraRequest(
            editorState.importPreview?.candidate.takeIf { editorState.ordinaryCameraReview },
            editorState.nextCaptureQuality(),
        )
        if (!matchesSystemPhotoRequest(request)) return
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchSystemPhoto(request)
        } else {
            pendingCameraPermission = request
            try {
                systemCameraPermission.launch(Manifest.permission.CAMERA)
            } catch (_: Exception) {
                pendingCameraPermission = null
                Toast.makeText(this, R.string.camera_permission_denied, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun matchesSystemPhotoRequest(request: SystemCameraRequest): Boolean =
        !isFinishing && !isDestroyed && editorState.captureInFlight == null &&
            !editorState.importBusy && !editorState.openingPhoto && editorState.photo == null &&
            request.matches(
                editorState.cameraPreviewId, editorState.importCandidate, editorState.importPreview?.candidate,
                editorState.ordinaryCameraReview, editorState.retryingPhotoConfirmation,
            )

    private fun launchSystemPhoto(request: SystemCameraRequest): Boolean {
        if (!matchesSystemPhotoRequest(request)) return false
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, R.string.camera_permission_denied, Toast.LENGTH_SHORT).show()
            return false
        }
        val mode = if (editorState.cameraPreviewEnabled) CameraResultMode.CRAFTPLAN_PREVIEW
            else CameraResultMode.DIRECT_AFTER_SUCCESS
        editorState.requestCapture(request.quality) { id -> systemCamera.launch(id, mode) }
        return true
    }

    private fun requestBuiltInPhoto() {
        val request = SystemCameraRequest(
            editorState.importPreview?.candidate.takeIf { editorState.ordinaryCameraReview },
            editorState.nextCaptureQuality(),
        )
        if (!matchesSystemPhotoRequest(request)) return
        if (editorState.ordinaryCameraReview &&
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, R.string.camera_permission_denied, Toast.LENGTH_SHORT).show()
            return
        }
        editorState.requestCapture(request.quality) { id -> systemCamera.launch(id, builtIn = true) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Consume a user-armed recording before setContent, once per new ViewModel.
        editorState.restorePreferences(getSharedPreferences("editor_preferences", MODE_PRIVATE))
        editorState.diagnosticGripBounds = null
        editorState.diagnosticSharedGripBounds = null
        systemCamera.restore(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                CraftPlan(
                    editorState, window, onCapture = ::requestSystemPhoto, onBuiltInCapture = ::requestBuiltInPhoto,
                    onStopCameraWait = systemCamera::stopWaiting,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        editorState.setTestProbeForeground(true)
    }

    override fun onResume() {
        super.onResume()
        // A previously empty external output may receive bytes after an interruption.
        // Reclassify on foreground return, without deleting or continuously polling it.
        if (editorState.photoListStatus == PhotoListStatus.READY &&
            editorState.importedPhotos.emptyCaptureOnly.isNotEmpty() &&
            editorState.cameraPreviewId == null && editorState.importCandidate == null
        ) editorState.refreshImports()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        systemCamera.save(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        systemCamera.unregister()
        super.onDestroy()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Observe only; the normal Android/Compose dispatch and return value stay untouched.
        if (BuildConfig.ENABLE_STRESS_TOOLS && editorState.diagnostics.recording) {
            val kind = when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> DiagnosticTouch.DOWN
                MotionEvent.ACTION_UP -> DiagnosticTouch.UP
                MotionEvent.ACTION_POINTER_DOWN -> DiagnosticTouch.POINTER_DOWN
                MotionEvent.ACTION_POINTER_UP -> DiagnosticTouch.POINTER_UP
                MotionEvent.ACTION_CANCEL -> DiagnosticTouch.CANCEL
                else -> null
            }
            val index = event.actionIndex
            if (kind != null && index in 0 until event.pointerCount) {
                val input = when (event.getToolType(index)) {
                    MotionEvent.TOOL_TYPE_FINGER -> EditorPointerKind.FINGER
                    MotionEvent.TOOL_TYPE_STYLUS -> EditorPointerKind.STYLUS
                    MotionEvent.TOOL_TYPE_ERASER -> EditorPointerKind.ERASER
                    MotionEvent.TOOL_TYPE_MOUSE -> EditorPointerKind.MOUSE
                    else -> EditorPointerKind.OTHER
                }
                editorState.diagnostics.toolbarWindowTouch(
                    kind, input, event.getX(index), event.getY(index), event.pointerCount,
                    event.flags and MotionEvent.FLAG_CANCELED != 0, editorState.diagnosticGripBounds,
                    (if (editorState.toolbarExpanded) 1 else 0) + (if (editorState.toolbarExtraExpanded) 2 else 0),
                    editorState.diagnosticSharedGripBounds,
                )
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onStop() {
        editorState.setTestProbeForeground(false)
        // The explicitly launched document picker may cover the whole Activity.
        // Preserve only that bounded recording; ordinary backgrounding still stops it.
        if (!isChangingConfigurations &&
            !(editorState.photo == null && editorState.diagnostics.keepRecordingForImportPicker)
        ) editorState.stopDiagnostics()
        super.onStop()
    }
}
