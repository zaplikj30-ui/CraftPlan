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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val editorState by viewModels<PhotoEditorState>()
    private val systemCamera by lazy { SystemPhotoCamera(this, editorState) }
    private enum class BackupStartupState { CHECKING, READY, FAILED }
    private var backupStartupState by mutableStateOf(BackupStartupState.READY)
    private var backupStartupJob: Job? = null
    private var deferredCameraState: Bundle? = null
    private var workspaceWindowAdmitted = true

    private fun startBackupStartup() {
        if (backupStartupJob?.isActive == true) return
        backupStartupState = BackupStartupState.CHECKING
        backupStartupJob = lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(AppDocumentStorage.get(this@MainActivity).backupStartup).ensureReady()
                }
                systemCamera.restore(deferredCameraState)
                deferredCameraState = null
                backupStartupState = BackupStartupState.READY
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                backupStartupState = BackupStartupState.FAILED
            }
        }
    }
    // RAM-only: after Activity recreation do not automatically repeat an old destructive retake.
    private data class CameraPermissionRequest(val capture: SystemCameraRequest, val series: CameraSeriesSession?, val nodeId: String?)
    private var pendingCameraPermission: CameraPermissionRequest? = null
    private val systemCameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = pendingCameraPermission
        pendingCameraPermission = null
        if (granted && request != null) {
            lifecycleScope.launch {
                lifecycle.withResumed {
                    if (request.series !== editorState.cameraSeriesSession) return@withResumed
                    if (!launchSystemPhoto(request.capture, request.nodeId)) {
                        if (request.series != null) editorState.stopCameraSeries()
                        Toast.makeText(this@MainActivity, R.string.camera_permission_retry, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } else {
            if (request?.series != null && request.series === editorState.cameraSeriesSession) editorState.stopCameraSeries()
            Toast.makeText(this, if (granted) R.string.camera_permission_retry
                else R.string.camera_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestSystemPhoto() {
        val nodeId = editorState.organizationNodeId
        // Declaring CAMERA for CameraX also makes ACTION_IMAGE_CAPTURE require it.
        // Do not allocate an attempt or reject a retake before permission is granted.
        if (pendingCameraPermission != null) return
        val request = SystemCameraRequest(
            editorState.importPreview?.candidate.takeIf { editorState.ordinaryCameraReview },
            editorState.nextCaptureQuality(),
        )
        if (!matchesSystemPhotoRequest(request)) {
            editorState.stopCameraSeries()
            return
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            if (!launchSystemPhoto(request, nodeId)) editorState.stopCameraSeries()
        } else {
            pendingCameraPermission = CameraPermissionRequest(request, editorState.cameraSeriesSession, nodeId)
            try {
                systemCameraPermission.launch(Manifest.permission.CAMERA)
            } catch (_: Exception) {
                pendingCameraPermission = null
                editorState.stopCameraSeries()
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

    private fun launchSystemPhoto(request: SystemCameraRequest, nodeId: String?): Boolean {
        if (!matchesSystemPhotoRequest(request)) return false
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, R.string.camera_permission_denied, Toast.LENGTH_SHORT).show()
            return false
        }
        val mode = if (editorState.cameraSeriesType == PhotoCamera.PHONE || editorState.cameraPreviewEnabled)
            CameraResultMode.CRAFTPLAN_PREVIEW
            else CameraResultMode.DIRECT_AFTER_SUCCESS
        editorState.requestCapture(request.quality, nodeId) { id -> systemCamera.launch(id, mode) }
        return true
    }

    private fun requestBuiltInPhoto(continuingSeries: Boolean = false) {
        val request = SystemCameraRequest(
            editorState.importPreview?.candidate.takeIf { editorState.ordinaryCameraReview },
            editorState.nextCaptureQuality(),
        )
        if (!matchesSystemPhotoRequest(request)) {
            editorState.stopCameraSeries()
            return
        }
        if (editorState.ordinaryCameraReview &&
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            editorState.stopCameraSeries()
            Toast.makeText(this, R.string.camera_permission_denied, Toast.LENGTH_SHORT).show()
            return
        }
        val continuation = continuingSeries || request.expectedRetake != null
        editorState.requestCapture(request.quality, editorState.organizationNodeId) { id ->
            systemCamera.launch(id, builtIn = true, continuation = continuation)
        }
    }

    private fun startCameraSeries(camera: PhotoCamera) {
        if (pendingCameraPermission == null && editorState.startCameraSeries(camera, editorState.organizationNodeId)) requestSeriesCapture(camera)
    }

    private fun requestSeriesCapture(camera: PhotoCamera, continuing: Boolean = false) {
        if (camera == PhotoCamera.CRAFTPLAN) requestBuiltInPhoto(continuing) else requestSystemPhoto()
    }

    private fun stopWaitingForCamera() {
        editorState.stopCameraSeries()
        systemCamera.stopWaiting()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        workspaceWindowAdmitted = editorState.workspaceWindowAdmitted
        if (!workspaceWindowAdmitted) {
            setContent {
                val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
                CraftPlanWindowTheme(window, colors, darkCanvas = false) {
                    AlertDialog(
                        onDismissRequest = ::finish,
                        title = { Text(stringResource(R.string.backup_workspace_window_title)) },
                        text = { Text(stringResource(R.string.backup_workspace_window_body)) },
                        confirmButton = {
                            TextButton(onClick = ::finish) {
                                Text(stringResource(R.string.backup_workspace_window_close))
                            }
                        },
                    )
                }
            }
            return
        }
        // Consume a user-armed recording before setContent, once per new ViewModel.
        editorState.restorePreferences(getSharedPreferences("editor_preferences", MODE_PRIVATE))
        editorState.diagnosticGripBounds = null
        editorState.diagnosticSharedGripBounds = null
        if (backupStartupProtectionEnabled()) {
            deferredCameraState = savedInstanceState?.let { it.getBundle("backup.pendingCamera") ?: Bundle(it) }
            startBackupStartup()
        } else systemCamera.restore(savedInstanceState)
        savedInstanceState?.let {
            editorState.restoreOrganizationLocation(it.getBoolean("organization.browsing"), it.getString("organization.node"))
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                snapshotFlow { editorState.pendingSeriesCamera }.collect { camera ->
                    if (backupStartupState == BackupStartupState.READY &&
                        !editorState.portableBackup.recoveryBlocked && camera != null &&
                        pendingCameraPermission == null && !isFinishing && !isDestroyed &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && editorState.takeSeriesContinuation(camera)
                    ) requestSeriesCapture(camera, continuing = true)
                }
            }
        }
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            CraftPlanWindowTheme(window, colors, darkCanvas = editorState.photo != null) {
                val unresolved = editorState.portableBackup.recoveryBlocked
                val retrying = editorState.portableBackup.recoveryRetrying
                if (backupStartupState == BackupStartupState.READY && !unresolved) {
                    CraftPlan(
                        editorState, window, onCapture = ::requestSystemPhoto, onBuiltInCapture = { requestBuiltInPhoto() },
                        onCameraSeries = ::startCameraSeries, onStopCameraWait = ::stopWaitingForCamera,
                    )
                } else {
                    val failed = !retrying && (backupStartupState == BackupStartupState.FAILED || unresolved)
                    AlertDialog(
                        onDismissRequest = {},
                        title = { Text(stringResource(R.string.backup_startup_title)) },
                        text = { Text(stringResource(if (failed) R.string.backup_startup_failed
                            else R.string.backup_startup_checking)) },
                        confirmButton = {
                            if (failed) TextButton(onClick = {
                                if (unresolved) editorState.portableBackup.retryBlockedRecovery()
                                else startBackupStartup()
                            }) {
                                Text(stringResource(R.string.backup_startup_retry))
                            }
                        },
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!workspaceWindowAdmitted) return
        editorState.setTestProbeForeground(true)
        editorState.setProductDiagnosticsForeground(true)
    }

    override fun onResume() {
        super.onResume()
        if (!workspaceWindowAdmitted) return
        // A previously empty external output may receive bytes after an interruption.
        // Reclassify on foreground return, without deleting or continuously polling it.
        if (backupStartupState == BackupStartupState.READY && !editorState.portableBackup.recoveryBlocked &&
            editorState.photoListStatus == PhotoListStatus.READY &&
            editorState.importedPhotos.emptyCaptureOnly.isNotEmpty() &&
            editorState.cameraPreviewId == null && editorState.importCandidate == null
        ) editorState.refreshImports()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!workspaceWindowAdmitted) {
            super.onSaveInstanceState(outState)
            return
        }
        if (backupStartupState == BackupStartupState.READY) systemCamera.save(outState)
        else deferredCameraState?.let { outState.putBundle("backup.pendingCamera", it) }
        outState.putBoolean("organization.browsing", editorState.browsingCustomers)
        outState.putString("organization.node", editorState.organizationNodeId)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (!workspaceWindowAdmitted) {
            super.onDestroy()
            return
        }
        val pendingSeries = pendingCameraPermission?.series
        if (pendingSeries != null && pendingSeries === editorState.cameraSeriesSession) editorState.stopCameraSeries()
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
        if (!workspaceWindowAdmitted) {
            super.onStop()
            return
        }
        // Starting our camera naturally stops this Activity; that exact attempt can return.
        // Ordinary backgrounding while reviewing/saving must not queue a future camera launch.
        if (!isChangingConfigurations && editorState.captureInFlight == null && pendingCameraPermission == null) {
            editorState.stopCameraSeries()
        }
        editorState.setTestProbeForeground(false)
        editorState.setProductDiagnosticsForeground(false)
        // The explicitly launched document picker may cover the whole Activity.
        // Preserve only that bounded recording; ordinary backgrounding still stops it.
        if (!isChangingConfigurations &&
            !(editorState.photo == null && editorState.diagnostics.keepRecordingForImportPicker)
        ) editorState.stopDiagnostics()
        super.onStop()
    }
}
