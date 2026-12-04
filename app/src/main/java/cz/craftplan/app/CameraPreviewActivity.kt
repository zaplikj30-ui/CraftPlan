package cz.craftplan.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.camera2.interop.camera2Interop
import androidx.camera.camera2.interop.cameraCharacteristics
import androidx.camera.camera2.interop.cameraId
import androidx.camera.core.Camera
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.TorchState
import androidx.camera.core.ZoomState
import androidx.camera.core.CameraControl
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import java.util.concurrent.Executor
import kotlin.math.roundToInt
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * CameraX writes only the private output reserved by the caller.
 * The editor owns verification, review and confirmation.
 */
class CameraPreviewActivity : ComponentActivity() {
    private val captureSession by viewModels<BuiltInCaptureSession>()
    private val shutter get() = captureSession.shutter
    private var writing by mutableStateOf(false)
    private lateinit var attempt: PhotoId
    private var initialFastRoute: FastCameraReopenRoute? = null
    private var initialZoom: Float? = null
    private var permitted by mutableStateOf(false)
    private var captureQuality by mutableStateOf<PhotoQuality?>(null)
    private var qualityWriting by mutableStateOf(false)
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        permitted = hasCameraPermission()
        updateSystemBars()
    }

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(BUILT_IN_CAPTURE_ID)?.let { runCatching { PhotoId(it) }.getOrNull() }
        if (id == null || id == PhotoId.SYNTHETIC_WORKBENCH ||
            shutter.started || savedInstanceState?.getBoolean("capture_started") == true
        ) {
            finish()
            return
        }
        attempt = id
        permitted = hasCameraPermission()
        val nowMs = SystemClock.elapsedRealtime()
        val continuing = intent.getBooleanExtra(BUILT_IN_CAPTURE_CONTINUATION, false)
        initialZoom = if (continuing)
            validBuiltInZoom(intent.getFloatExtra(BUILT_IN_CAPTURE_ZOOM, Float.NaN))?.takeUnless { it == 1f }
        else null
        val fastEnabled = permitted && BuildConfig.ENABLE_STRESS_TOOLS && FastCameraTestSelection.enabled &&
            CameraShutterTrialSession.current == CameraShutterTrial.OFF
        val freshLaunch = savedInstanceState == null
        initialFastRoute = fastCameraReopenCache.take(
            freshLaunch && continuing, fastEnabled && initialZoom == null, nowMs,
        ) ?: if (freshLaunch && initialZoom == null) fastCameraOpenCache.get(fastEnabled, nowMs) else null
        loadCaptureQuality()
        enableEdgeToEdge()
        setContent {
            CraftPlanWindowTheme(window, darkColorScheme()) {
                BackHandler { if (!writing) closeCamera() }
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    if (permitted) {
                        LivePreview(
                            Modifier.fillMaxSize()
                                .windowInsetsPadding(WindowInsets.displayCutout)
                                .windowInsetsPadding(WindowInsets.captionBar),
                        )
                    } else {
                        Column(
                            Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(
                                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Text(stringResource(R.string.camera_permission_denied), color = Color.White)
                                Button(onClick = { permission.launch(Manifest.permission.CAMERA) }) {
                                    Text(stringResource(R.string.camera_x_permission))
                                }
                            }
                            Button(onClick = ::closeCamera, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.camera_x_close))
                            }
                        }
                    }
                }
            }
        }
        if (!permitted && savedInstanceState == null) permission.launch(Manifest.permission.CAMERA)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("capture_started", shutter.started)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (shutter.started) shutter.interrupt()
        super.onDestroy()
    }

    private fun closeCamera() {
        if (writing) return
        if (!shutter.started) setResult(BUILT_IN_UNUSED)
        finish()
    }

    private fun loadCaptureQuality(next: PhotoQuality? = null) {
        if (writing || qualityWriting) return
        qualityWriting = true
        lifecycleScope.launch {
            try {
                captureQuality = withContext(Dispatchers.IO) {
                    val imports = AppDocumentStorage.get(applicationContext).imports
                    if (next != null) imports.updateCaptureQuality(attempt, next)
                    imports.captureQuality(attempt)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // If the write acknowledgement was lost, re-read the durable choice.
                // If even that cannot be verified, keep the shutter disabled.
                captureQuality = try {
                    withContext(Dispatchers.IO) { AppDocumentStorage.get(applicationContext).imports.captureQuality(attempt) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                Toast.makeText(this@CameraPreviewActivity, R.string.photo_quality_capture_failed, Toast.LENGTH_SHORT).show()
            } finally {
                qualityWriting = false
            }
        }
    }

    private fun takePhoto(
        capture: ImageCapture, mirrored: Boolean, trial: CameraShutterTrial, buffered: BufferedCaptureProbe?,
        deviceZsl: DeviceZslCaptureProbe?, zoom: Float?,
    ) {
        val pressed = if (trial != CameraShutterTrial.OFF) SystemClock.elapsedRealtimeNanos() else null
        val timing = pressed?.let(::CameraShutterTiming)
        val flash = if (timing != null) capture.flashMode else null
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing ||
            isDestroyed || captureQuality == null || qualityWriting || !hasCameraPermission() || !shutter.begin()
        ) return
        writing = true
        val lease = BuiltInCaptureWrites.claim(attempt)
        fun deliver(code: Int) {
            val completedNs = timing?.let { SystemClock.elapsedRealtimeNanos() }
            val reprocess = buffered?.finish()
            val deviceEvidence = deviceZsl?.finish()
            lease?.close()
            if (!shutter.complete() || isDestroyed || isFinishing) return
            if (timing != null && completedNs != null) {
                val sample = timing.completed(completedNs)
                Log.i(CAMERA_SHUTTER_TRIAL_TAG,
                    "capture mode=$trial rear=${!mirrored} flash=$flash jpegReady=${code == RESULT_OK}" +
                        " prepareNs=${sample.preparationNs} requestToExposureStartNs=${sample.requestToExposureStartNs}" +
                        " exposureStartToResultNs=${sample.exposureStartToResultNs} pressToResultNs=${sample.totalNs}" +
                        (reprocess?.let {
                            " reprocess=${if (it.confirmed) "confirmed" else "unconfirmed"}" +
                                " sensorMinusPressNs=${it.sensorMinusPressNs}"
                        } ?: "") +
                        (if (deviceZsl == null) "" else
                            " requestZsl=${deviceEvidence?.requestZsl} resultZsl=${deviceEvidence?.resultZsl}" +
                                " deviceReprocess=${deviceEvidence?.reprocess} deviceSensorMinusPressNs=${deviceEvidence?.sensorMinusPressNs}"))
            }
            finishCaptureResult(code, zoom)
        }
        try {
            checkNotNull(lease)
            val target = CameraCaptureStore.unusedOutputFile(filesDir, attempt)
            val metadata = ImageCapture.Metadata().apply { isReversedHorizontal = mirrored }
            val output = ImageCapture.OutputFileOptions.Builder(target).setMetadata(metadata).build()
            if (pressed != null) {
                buffered?.begin(pressed)
                deviceZsl?.begin(pressed)
            }
            timing?.submitted(SystemClock.elapsedRealtimeNanos())
            capture.takePicture(output,
                ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
                    override fun onCaptureStarted() {
                        timing?.exposureStarted(SystemClock.elapsedRealtimeNanos())
                    }
                    override fun onImageSaved(results: ImageCapture.OutputFileResults) = deliver(RESULT_OK)
                    override fun onError(exception: ImageCaptureException) = deliver(BUILT_IN_WRITE_FAILED)
                })
        } catch (_: Exception) {
            deliver(BUILT_IN_WRITE_FAILED)
        }
    }

    private fun finishCaptureResult(code: Int, zoom: Float?) {
        val ratio = if (code == RESULT_OK) validBuiltInZoom(zoom) else null
        if (ratio == null) setResult(code)
        else setResult(code, Intent().putExtra(BUILT_IN_CAPTURE_ZOOM, ratio))
        finish()
    }

    private fun takeFastPhoto(
        port: FastCameraPort, phoneDegrees: Int, reopenRoute: FastCameraReopenRoute?, zoom: Float?,
    ) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing ||
            isDestroyed || captureQuality == null || qualityWriting || !hasCameraPermission() || !shutter.begin()
        ) return
        writing = true
        val lease = BuiltInCaptureWrites.claim(attempt)
        fun finishAttempt(ok: Boolean) {
            lease?.close()
            if (!shutter.complete() || isDestroyed || isFinishing) return
            if (ok && reopenRoute != null)
                fastCameraReopenCache.remember(reopenRoute, SystemClock.elapsedRealtime())
            finishCaptureResult(if (ok) RESULT_OK else BUILT_IN_WRITE_FAILED, zoom)
        }
        try {
            checkNotNull(lease)
            port.capture(CameraCaptureStore.unusedOutputFile(filesDir, attempt), phoneDegrees, ::finishAttempt)
        } catch (_: Exception) {
            finishAttempt(false)
        }
    }

    override fun onResume() {
        super.onResume()
        permitted = hasCameraPermission()
        updateSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) updateSystemBars()
    }

    private fun updateSystemBars() {
        if (!BuildConfig.ENABLE_STRESS_TOOLS || isFinishing || isDestroyed || !hasWindowFocus()) return
        val insets = WindowCompat.getInsetsController(window, window.decorView)
        val bars = WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()
        if (permitted) {
            insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insets.hide(bars)
        } else {
            insets.show(bars)
        }
    }

    @androidx.annotation.OptIn(markerClass = [ExperimentalZeroShutterLag::class, ExperimentalCamera2Interop::class])
    @Composable
    private fun LivePreview(modifier: Modifier) {
        var facingBack by remember { mutableStateOf(true) }
        // A different lens gets a fresh stream observer. Rotation keeps the same view and session.
        val preview = remember(facingBack) {
            PreviewView(this).apply {
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                scaleType = PreviewView.ScaleType.FIT_CENTER
            }
        }
        var shutterTrial by remember {
            mutableStateOf(CameraShutterTrialSession.current.allowed(BuildConfig.ENABLE_STRESS_TOOLS))
        }
        var diagnosticsEnabled by remember { mutableStateOf(false) }
        val orientation = rememberCameraControlOrientation(this, diagnosticsEnabled)
        val controlAngle = remember { Animatable(0f) }
        val displayDegrees = orientation.displayDegrees
        val confirmedDegrees = orientation.confirmedDegrees ?: displayDegrees
        LaunchedEffect(displayDegrees, confirmedDegrees) {
            val target = nearestCameraIconRotation(controlAngle.value.roundToInt(), confirmedDegrees, displayDegrees)
            controlAngle.animateTo(target.toFloat(), tween(180))
        }
        val iconAngle = controlAngle.asState()
        // Only the visual content rotates. The control, hit area and viewfinder keep their layout.
        val iconRotation = Modifier.graphicsLayer { rotationZ = iconAngle.value }
        val mainExecutor = remember { ContextCompat.getMainExecutor(this) }
        var provider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
        var boundCamera by remember { mutableStateOf<Camera?>(null) }
        var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
        var bufferedProbe by remember { mutableStateOf<BufferedCaptureProbe?>(null) }
        var deviceProbe by remember { mutableStateOf<DeviceZslCaptureProbe?>(null) }
        var boundDeviceTrial by remember { mutableStateOf<CameraShutterTrial?>(null) }
        var active by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        var streaming by remember { mutableStateOf(false) }
        var canSwitch by remember { mutableStateOf(false) }
        var hasFlash by remember { mutableStateOf(false) }
        var torchOn by remember { mutableStateOf(false) }
        var torchPending by remember { mutableStateOf(false) }
        var flashMode by remember { mutableStateOf(ImageCapture.FLASH_MODE_OFF) }
        var zoomState by remember { mutableStateOf<ZoomState?>(null) }
        var zoomRequest by remember { mutableStateOf(0L) }
        var focus by remember { mutableStateOf<FocusMarker?>(null) }
        var fastSelected by remember { mutableStateOf(BuildConfig.ENABLE_STRESS_TOOLS && FastCameraTestSelection.enabled) }
        var fastSuppressed by remember { mutableStateOf(false) }
        var fastPort by remember { mutableStateOf<FastCameraPort?>(null) }
        var fastReady by remember { mutableStateOf(false) }
        var fastClosing by remember { mutableStateOf(false) }
        var fastZoom by remember { mutableStateOf<FastCameraZoomState?>(null) }
        var activeFastRoute by remember { mutableStateOf<FastCameraReopenRoute?>(null) }
        var reopenPending by remember { mutableStateOf(initialFastRoute != null) }
        var fastHasFlash by remember { mutableStateOf(false) }
        var pendingZoom by remember { mutableStateOf(initialZoom) }
        var fastZoomTarget by remember { mutableStateOf<Float?>(null) }
        var pendingFocus by remember { mutableStateOf<Offset?>(null) }
        var pendingTorch by remember { mutableStateOf(false) }

        fun returnToCameraX(preserveZoom: Boolean = true) {
            if (preserveZoom && pendingZoom == null)
                pendingZoom = (fastZoomTarget ?: fastZoom?.zoomRatio)?.takeUnless { it == 1f }
            if (!preserveZoom) pendingZoom = null
            fastZoomTarget = null
            zoomRequest++
            fastSuppressed = true
            fastClosing = true
            fastReady = false
            fastPort?.close()
        }
        fun changeFastZoom(next: Float): Boolean {
            val port = fastPort ?: return false
            val state = fastZoom ?: return false
            if (writing || !fastReady || fastClosing || !next.isFinite() ||
                next !in state.minZoomRatio..state.maxZoomRatio
            ) return false
            val target = fastZoomTarget ?: state.zoomRatio
            if (target == next) return true
            val token = ++zoomRequest
            fastZoomTarget = next
            port.changeZoom(next) { supported ->
                if (fastPort === port && !fastClosing && token == zoomRequest) {
                    if (supported) {
                        fastZoom = state.copy(zoomRatio = next)
                        fastZoomTarget = null
                    } else {
                        pendingZoom = next
                        returnToCameraX()
                    }
                }
            }
            return true
        }
        DisposableEffect(Unit) {
            val stopFast = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP && !writing && fastPort != null) returnToCameraX()
            }
            lifecycle.addObserver(stopFast)
            onDispose {
                lifecycle.removeObserver(stopFast)
                fastPort?.close()
            }
        }

        // Private camera preferences, independent of editor settings and photo data.
        val preferences = remember { applicationContext.getSharedPreferences("camera_x_preferences", MODE_PRIVATE) }
        var showGrid by remember { mutableStateOf(preferences.getBoolean("show_grid", false)) }
        var showCenter by remember { mutableStateOf(preferences.getBoolean("show_center", true)) }
        var floatingEnabled by remember { mutableStateOf(preferences.getBoolean("floating_shutter", false)) }
        var floatingPosition by remember {
            mutableStateOf(FloatingShutterPosition.normalized(
                preferences.getFloat("floating_shutter_x", .18f),
                preferences.getFloat("floating_shutter_y", .72f),
            ))
        }
        var settingsOpen by rememberSaveable { mutableStateOf(false) }
        var settingsSaving by remember { mutableStateOf(false) }
        var settingsError by remember { mutableStateOf(false) }
        val settingsScope = rememberCoroutineScope()

        // Temporary, bounded diagnostics of real viewfinder size and stream state.
        // The event history excludes sensor samples, image content and capture identity.
        val diagnosticStart = remember { SystemClock.elapsedRealtime() }
        var previewEvents by remember { mutableStateOf(emptyList<String>()) }
        var bindCount by remember { mutableIntStateOf(0) }
        fun recordPreviewEvent(source: String, width: Int = preview.width, height: Int = preview.height) {
            if (!diagnosticsEnabled) return
            if (source == "bind") bindCount++
            val elapsed = SystemClock.elapsedRealtime() - diagnosticStart
            val cameraState = boundCamera?.cameraInfo?.cameraState?.value
            val cameraStatus = cameraState?.let { state ->
                state.type.name + (state.error?.let { "/E${it.code}" } ?: "")
            } ?: "-"
            val line = "$elapsed ms $source V=${preview.display?.rotation?.let(::surfaceDegrees) ?: "-"} " +
                "A=${display?.rotation?.let(::surfaceDegrees) ?: "-"} ${width}x$height " +
                "stream=${if (streaming) "ON" else "OFF"} cam=$cameraStatus " +
                "view=${if (preview.isAttachedToWindow) "ATT" else "DET"} life=${lifecycle.currentState.name}"
            previewEvents = (previewEvents + line).takeLast(24)
        }

        fun saveGuidePreference(key: String, next: Boolean, onSaved: () -> Unit) {
            if (settingsSaving) return
            settingsSaving = true
            settingsError = false
            settingsScope.launch {
                val saved = try {
                    withContext(Dispatchers.IO) {
                        preferences.edit().putBoolean(key, next).commit()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (saved) onSaved() else settingsError = true
                settingsSaving = false
            }
        }

        // Position is a cosmetic preference, not part of a captured photo/revision.
        // Persist once per completed drag, off Main, using the existing preference write guard.
        fun saveFloatingPosition(next: FloatingShutterPosition) {
            if (settingsSaving) return
            settingsSaving = true
            settingsScope.launch {
                val saved = try {
                    withContext(Dispatchers.IO) {
                        preferences.edit().putFloat("floating_shutter_x", next.x)
                            .putFloat("floating_shutter_y", next.y).commit()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                settingsSaving = false
                if (!saved) Toast.makeText(this@CameraPreviewActivity,
                    R.string.camera_x_settings_failed, Toast.LENGTH_SHORT).show()
            }
        }

        DisposableEffect(Unit) {
            active = true
            try {
                val initialized = ProcessCameraProvider.getInstance(applicationContext)
                initialized.addListener({
                    if (active && !isFinishing && !isDestroyed && hasCameraPermission()) {
                        try {
                            val ready = initialized.get()
                            val back = ready.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
                            val front = ready.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                            if (back || front) {
                                facingBack = back
                                canSwitch = back && front
                                provider = ready
                            } else {
                                failed = true
                            }
                        } catch (_: Exception) {
                            failed = true
                        }
                    }
                }, mainExecutor)
            } catch (_: Exception) {
                failed = true
            }
            onDispose { active = false }
        }

        val readyProvider = provider
        val selector = if (facingBack) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val inspectBufferedInput = shutterTrial == CameraShutterTrial.LATENCY || shutterTrial == CameraShutterTrial.BUFFERED
        val bufferedInfo = remember(readyProvider, selector, inspectBufferedInput) {
            if (BuildConfig.ENABLE_STRESS_TOOLS && inspectBufferedInput && readyProvider != null)
                runCatching {
                    val manager = getSystemService(CameraManager::class.java)
                    readyProvider.getCameraInfo(selector).takeIf { info ->
                        info.isZslSupported && manager != null &&
                            supportsBufferedJpegInput(info.cameraCharacteristics, manager::getCameraCharacteristics)
                    }
                }.getOrNull()
            else null
        }
        var bufferedRejected by remember(readyProvider, selector) { mutableStateOf(false) }
        val bufferedSupported = bufferedInfo != null && !bufferedRejected
        val inspectDeviceZsl = BuildConfig.ENABLE_STRESS_TOOLS && (settingsOpen || shutterTrial.isDeviceZslTrial)
        val deviceZslInfo = remember(readyProvider, selector, inspectDeviceZsl) {
            if (inspectDeviceZsl && readyProvider != null) runCatching {
                readyProvider.getCameraInfo(selector).takeIf { info ->
                    info.cameraCharacteristics.availableCaptureRequestKeys?.contains(CaptureRequest.CONTROL_ENABLE_ZSL) == true
                }
            }.getOrNull() else null
        }
        var deviceZslRejected by remember(readyProvider, selector) { mutableStateOf(false) }
        val deviceZslSupported = deviceZslInfo != null && !deviceZslRejected
        val flashOff = flashMode == ImageCapture.FLASH_MODE_OFF
        val effectiveTrial = shutterTrial.effective(bufferedSupported, flashOff, torchOn || torchPending, deviceZslSupported)
        val shutterMode = when (effectiveTrial) {
            CameraShutterTrial.LATENCY, CameraShutterTrial.DEVICE_DEFAULT, CameraShutterTrial.DEVICE_OFF,
            CameraShutterTrial.DEVICE_ON -> ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
            CameraShutterTrial.BUFFERED -> ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG
            else -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
        }
        val usingBuffered = effectiveTrial == CameraShutterTrial.BUFFERED
        val deviceTrial = effectiveTrial.takeIf { it.isDeviceZslTrial }
        val noFlashTrial = usingBuffered || deviceTrial != null
        if (readyProvider != null && fastPort == null && !reopenPending) {
            DisposableEffect(readyProvider, preview, shutterMode, deviceTrial) {
                val resolutions = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .build()
                val previewOutput = Preview.Builder().setResolutionSelector(resolutions).build()
                val probe = if (usingBuffered) BufferedCaptureProbe() else null
                val deviceCaptureProbe = if (deviceTrial != null) DeviceZslCaptureProbe() else null
                val realtimeClock = (probe != null || deviceCaptureProbe != null) && runCatching {
                    checkNotNull(if (probe != null) bufferedInfo else deviceZslInfo).cameraCharacteristics
                        .get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                }.getOrDefault(false)
                val capture = ImageCapture.Builder().setResolutionSelector(resolutions)
                    .setCaptureMode(shutterMode)
                    .setFlashMode(flashMode)
                    .apply {
                        effectiveTrial.jpegQualityOverride?.let { setJpegQuality(it) }
                        deviceTrial?.deviceZslRequest?.let {
                            Camera2Interop.Extender(this).setCaptureRequestOption(CaptureRequest.CONTROL_ENABLE_ZSL, it)
                        }
                        if (probe != null || deviceCaptureProbe != null) camera2Interop {
                            setStillCaptureCallback(mainExecutor, object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(
                                    session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
                                ) {
                                    if (request.isReprocess) probe?.recordReprocess(
                                        result.get(CaptureResult.SENSOR_TIMESTAMP), realtimeClock,
                                    )
                                    if (deviceCaptureProbe != null) deviceCaptureProbe.record(
                                        request.get(CaptureRequest.CONTROL_ENABLE_ZSL),
                                        result.get(CaptureResult.CONTROL_ENABLE_ZSL), request.isReprocess,
                                        result.get(CaptureResult.SENSOR_TIMESTAMP), realtimeClock,
                                        request.get(CaptureRequest.CONTROL_CAPTURE_INTENT) ==
                                            CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE,
                                    )
                                }
                            })
                        }
                    }
                    .build()
                // FIT keeps the largest sensor area shared by the two streams. The viewport
                // stays fixed even as PreviewView fits that area into a different window.
                val viewport = ViewPort.Builder(Rational(4, 3), Surface.ROTATION_0)
                    .setScaleType(ViewPort.FIT).build()
                val session = SessionConfig.Builder(previewOutput, capture)
                    .setViewPort(viewport)
                    .setAutoRotationEnabled(true)
                    .build()
                val owner = this@CameraPreviewActivity
                val camera = try {
                    previewOutput.setSurfaceProvider(preview.surfaceProvider)
                    readyProvider.bindToLifecycle(owner, selector, session)
                } catch (_: Exception) {
                    if (readyProvider.isBound(session)) readyProvider.unbind(session)
                    previewOutput.setSurfaceProvider(null)
                    if (usingBuffered) {
                        bufferedRejected = true
                        Log.i(CAMERA_SHUTTER_TRIAL_TAG, "buffered bind rejected; using baseline")
                    } else if (deviceTrial != null) {
                        deviceZslRejected = true
                        Log.i(CAMERA_SHUTTER_TRIAL_TAG, "device zsl bind rejected; using baseline")
                    } else failed = true
                    null
                }
                boundCamera = camera
                imageCapture = if (camera != null) capture else null
                bufferedProbe = if (camera != null) probe else null
                deviceProbe = if (camera != null) deviceCaptureProbe else null
                boundDeviceTrial = if (camera != null) deviceTrial else null
                val cameraInfo = camera?.cameraInfo
                recordPreviewEvent(if (camera != null) "bind" else "bind-failed")
                val streamObserver = Observer<PreviewView.StreamState> { value ->
                    streaming = camera != null && value == PreviewView.StreamState.STREAMING
                    if (!streaming) focus = null
                    zoomState = if (streaming) cameraInfo?.zoomState?.value else null
                    hasFlash = streaming && cameraInfo?.hasFlashUnit() == true
                    recordPreviewEvent("stream")
                }
                val configObserver = Observer<CameraState> { state ->
                    if (noFlashTrial && !writing && active && boundCamera === camera &&
                        state.error?.code == CameraState.ERROR_STREAM_CONFIG
                    ) {
                        streaming = false
                        if (usingBuffered) bufferedRejected = true else deviceZslRejected = true
                        Log.i(CAMERA_SHUTTER_TRIAL_TAG, "shutter experiment stream rejected; using baseline")
                    }
                }
                val torchObserver = Observer<Int> { value -> torchOn = value == TorchState.ON }
                val zoomObserver = Observer<ZoomState> { value ->
                    if (active && streaming) zoomState = value
                }
                val focusLifecycle = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_STOP) focus = null
                    recordPreviewEvent("life:${event.name}")
                }
                lifecycle.addObserver(focusLifecycle)
                preview.previewStreamState.observe(owner, streamObserver)
                cameraInfo?.torchState?.observe(owner, torchObserver)
                if (noFlashTrial) cameraInfo?.cameraState?.observe(owner, configObserver)
                cameraInfo?.zoomState?.observe(owner, zoomObserver)

                val gestureCleanup = if (camera == null) null else attachPreviewGestures(
                    preview, camera, mainExecutor,
                    canInteract = { active && boundCamera === camera && streaming && !writing &&
                        pendingZoom == null && !isDestroyed && !isFinishing &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
                    onPinch = { zoomRequest++ },
                    getFocus = { focus },
                    setFocus = { focus = it },
                )
                onDispose {
                    boundCamera = null
                    imageCapture = null
                    bufferedProbe = null
                    deviceProbe = null
                    boundDeviceTrial = null
                    streaming = false
                    hasFlash = false
                    torchOn = false
                    torchPending = false
                    zoomState = null
                    focus = null
                    zoomRequest++
                    gestureCleanup?.invoke()
                    lifecycle.removeObserver(focusLifecycle)
                    preview.previewStreamState.removeObserver(streamObserver)
                    cameraInfo?.torchState?.removeObserver(torchObserver)
                    if (noFlashTrial) cameraInfo?.cameraState?.removeObserver(configObserver)
                    cameraInfo?.zoomState?.removeObserver(zoomObserver)
                    if (readyProvider.isBound(session)) readyProvider.unbind(session)
                    previewOutput.setSurfaceProvider(null)
                }
            }
        }
        fun openFastRoute(route: FastCameraReopenRoute, direct: Boolean) {
            fastZoom = route.zoom.copy(zoomRatio = 1f)
            fastZoomTarget = null
            activeFastRoute = route
            fastHasFlash = route.hasFlash
            fastReady = false
            fastClosing = false
            val begin = SystemClock.elapsedRealtime()
            var reportedReady = false
            Log.i("CraftPlanPrivateZsl", "viewfinder start direct=$direct")
            fastPort = createFastCameraPort(this@CameraPreviewActivity, route.cameraId, route.jpeg, { ready ->
                fastReady = ready && !fastClosing
                if (fastReady && !reportedReady) {
                    reportedReady = true
                    if (!direct) fastCameraOpenCache.remember(route, SystemClock.elapsedRealtime())
                    Log.i("CraftPlanPrivateZsl", "viewfinder ready direct=$direct camera2Ms=${SystemClock.elapsedRealtime() - begin} activityMs=${SystemClock.elapsedRealtime() - diagnosticStart}")
                }
            }, {
                val failedBeforeSwitch = !fastClosing && !writing && active && !isDestroyed && !isFinishing
                if (failedBeforeSwitch) {
                    fastCameraOpenCache.invalidate()
                    pendingZoom = (fastZoomTarget ?: fastZoom?.zoomRatio)?.takeUnless { it == 1f }
                }
                fastZoomTarget = null
                zoomRequest++
                fastSuppressed = true
                fastPort = null
                fastReady = false
                fastClosing = false
                activeFastRoute = null
                if (failedBeforeSwitch) Toast.makeText(this@CameraPreviewActivity,
                    R.string.camera_x_fast_unavailable, Toast.LENGTH_SHORT).show()
            })
            if (fastPort == null) fastSuppressed = true
        }
        val reopenLifecycle = lifecycle.currentStateAsState().value
        LaunchedEffect(readyProvider, reopenPending, reopenLifecycle) {
            if (readyProvider != null && reopenPending && reopenLifecycle.isAtLeast(Lifecycle.State.RESUMED)) {
                val route = initialFastRoute
                initialFastRoute = null
                val defaultId = runCatching { readyProvider.getCameraInfo(selector).cameraId }.getOrNull()
                if (route != null && !route.matches(defaultId)) fastCameraOpenCache.invalidate()
                if (route != null && route.matches(defaultId) && active && hasCameraPermission() &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    fastCameraEligible(BuildConfig.ENABLE_STRESS_TOOLS, fastSelected, facingBack, 1f,
                        flashOff, torchOn || torchPending)
                ) openFastRoute(route, direct = true)
                reopenPending = false
            }
        }
        val camera = boundCamera
        val capture = imageCapture
        val fast = fastPort
        val imageLive = if (fast == null) streaming && !failed else fastReady && !fastClosing
        LaunchedEffect(camera, streaming, fastSelected, fastSuppressed, shutterTrial, settingsOpen, pendingZoom) {
            val current = camera?.cameraInfo?.zoomState?.value
            if (camera != null && streaming && current != null && !fastSuppressed && !settingsOpen && !writing &&
                pendingZoom == null && shutterTrial == CameraShutterTrial.OFF &&
                fastCameraEligible(BuildConfig.ENABLE_STRESS_TOOLS, fastSelected, facingBack, current.zoomRatio,
                    flashOff, torchOn || torchPending)
            ) {
                val id = runCatching { camera.cameraInfo.cameraId }.getOrNull()
                val nativeSize = capture?.resolutionInfo?.resolution
                val fullSize = nativeSize?.let { nativeFastCameraSize(it.width, it.height) }
                if (id == null || fullSize == null) {
                    val reason = if (id == null) "camera_id_unavailable" else "native_size_unavailable_or_outside_budget"
                    Log.i("CraftPlanPrivateZsl", "preflight reason=$reason jpeg=$nativeSize")
                    fastSuppressed = true
                    Toast.makeText(this@CameraPreviewActivity, R.string.camera_x_fast_unavailable, Toast.LENGTH_SHORT).show()
                } else {
                    openFastRoute(FastCameraReopenRoute(id, fullSize,
                        FastCameraZoomState(current.zoomRatio, current.minZoomRatio, current.maxZoomRatio), hasFlash),
                        direct = false)
                }
            }
        }
        LaunchedEffect(camera, streaming, pendingZoom) {
            if (camera != null && streaming) {
                pendingZoom?.let { ratio ->
                    val zoom = camera.cameraInfo.zoomState.value
                    fun finishZoom(failed: Boolean) {
                        if (boundCamera !== camera || pendingZoom != ratio) return
                        zoomState = camera.cameraInfo.zoomState.value
                        pendingZoom = null
                        if (failed && !isDestroyed && !isFinishing) Toast.makeText(this@CameraPreviewActivity,
                            R.string.camera_x_zoom_failed, Toast.LENGTH_SHORT).show()
                    }
                    val target = zoom?.let { carriedCameraZoom(ratio, it.minZoomRatio, it.maxZoomRatio) }
                    if (target == null) finishZoom(true) else {
                        runCatching {
                            val task = camera.cameraControl.setZoomRatio(target)
                            task.addListener({ finishZoom(runCatching { task.get() }.isFailure) }, mainExecutor)
                        }.onFailure { finishZoom(true) }
                    }
                }
                pendingFocus?.takeIf { pendingZoom == null }?.let { normalized ->
                    pendingFocus = null
                    val point = Offset(normalized.x * preview.width, normalized.y * preview.height)
                    val factory = preview.meteringPointFactory
                    val action = FocusMeteringAction.Builder(
                        factory.createPoint(point.x, point.y, 1f / 6f), FocusMeteringAction.FLAG_AF,
                    ).addPoint(factory.createPoint(point.x, point.y, 1f / 4f), FocusMeteringAction.FLAG_AE).build()
                    val request = ++zoomRequest
                    focus = FocusMarker(point, FocusState.STARTED, request)
                    runCatching {
                        val task = camera.cameraControl.startFocusAndMetering(action)
                        task.addListener({
                            if (boundCamera === camera && !writing && focus?.request == request) {
                                val ok = runCatching { task.get().isFocusSuccessful }.getOrDefault(false)
                                focus = focus?.copy(state = if (ok) FocusState.FOCUSED else FocusState.NOT_FOCUSED)
                            }
                        }, mainExecutor)
                    }.onFailure { focus = null }
                    delay(action.autoCancelDurationInMillis)
                    if (focus?.request == request) focus = null
                }
                if (pendingTorch && capture != null) {
                    fun finishTorch(failed: Boolean) {
                        if (boundCamera !== camera) return
                        pendingTorch = false
                        if (failed && !isDestroyed && !isFinishing) Toast.makeText(this@CameraPreviewActivity,
                            R.string.camera_x_torch_failed, Toast.LENGTH_SHORT).show()
                    }
                    runCatching {
                        val task = camera.cameraControl.enableTorch(true)
                        task.addListener({ finishTorch(runCatching { task.get() }.isFailure) }, mainExecutor)
                    }.onFailure { finishTorch(true) }
                }
            }
        }
        if (diagnosticsEnabled) {
            DisposableEffect(preview, camera) {
                val cameraStateObserver = Observer<CameraState> { state ->
                    recordPreviewEvent("camera:${state.type.name}")
                }
                val attachObserver = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = recordPreviewEvent("attach")
                    override fun onViewDetachedFromWindow(v: View) = recordPreviewEvent("detach")
                }
                val layoutObserver = View.OnLayoutChangeListener { _, left, top, right, bottom,
                    oldLeft, oldTop, oldRight, oldBottom ->
                    if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                        recordPreviewEvent("view-size", right - left, bottom - top)
                    }
                }
                preview.addOnAttachStateChangeListener(attachObserver)
                preview.addOnLayoutChangeListener(layoutObserver)
                if (preview.isAttachedToWindow) recordPreviewEvent("attach")
                val state = camera?.cameraInfo?.cameraState
                state?.observe(this@CameraPreviewActivity, cameraStateObserver)
                onDispose {
                    state?.removeObserver(cameraStateObserver)
                    preview.removeOnAttachStateChangeListener(attachObserver)
                    preview.removeOnLayoutChangeListener(layoutObserver)
                }
            }
        }
        val zoom = if (fast != null) fastZoom else zoomState?.let {
            FastCameraZoomState(it.zoomRatio, it.minZoomRatio, it.maxZoomRatio)
        }
        val zoomPresets = if (zoom == null) emptyList() else cameraZoomPresets(zoom.minZoomRatio, zoom.maxZoomRatio)
        val zoomButtons: @Composable (Boolean) -> Unit = { reversed ->
            if (zoom != null) {
                val current = zoom.zoomRatio
                for (ratio in if (reversed) zoomPresets.asReversed() else zoomPresets) {
                    CameraZoomButton(
                        iconAngle = iconAngle,
                        ratio = ratio, selected = isCameraZoomPresetSelected(ratio, current),
                        enabled = imageLive && active && !writing && pendingZoom == null,
                        onClick = {
                            if (pendingZoom != null) return@CameraZoomButton
                            if (fast != null && imageLive && !writing) changeFastZoom(ratio)
                            val latest = camera?.cameraInfo?.zoomState?.value
                            if (camera != null && active && streaming && !failed && !writing &&
                                latest != null && ratio in latest.minZoomRatio..latest.maxZoomRatio
                            ) {
                                val request = ++zoomRequest
                                try {
                                    val result = camera.cameraControl.setZoomRatio(ratio)
                                    result.addListener({
                                        if (active && boundCamera === camera && !isDestroyed && !isFinishing && request == zoomRequest) {
                                            try {
                                                result.get()
                                            } catch (error: Exception) {
                                                // A pinch or a newer request can supersede an earlier zoom.
                                                if (error !is CancellationException &&
                                                    error.cause !is CameraControl.OperationCanceledException
                                                ) Toast.makeText(this@CameraPreviewActivity,
                                                    R.string.camera_x_zoom_failed, Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }, mainExecutor)
                                } catch (_: Exception) {
                                    Toast.makeText(this@CameraPreviewActivity,
                                        R.string.camera_x_zoom_failed, Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    )
                }
                // The live ratio always occupies the same slot. Never insert/remove a
                // child when crossing a preset: that shifts the whole centered group.
                Box(
                    Modifier.size(CAMERA_ZOOM_CONTROL_DP.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(cameraZoomLabel(current), color = Color.White, modifier = iconRotation,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1, softWrap = false)
                }
            }
        }
        val switchButton: @Composable () -> Unit = {
            CameraIconButton(
                iconAngle = iconAngle,
                description = stringResource(R.string.camera_x_switch),
                glyph = CameraGlyph.SWITCH,
                enabled = imageLive && canSwitch && !torchPending && !writing && pendingZoom == null,
                onClick = {
                    if (fast != null && imageLive && !writing) {
                        facingBack = false
                        returnToCameraX(preserveZoom = false)
                    }
                    if (camera != null && active && streaming && !failed && canSwitch && !torchPending && !writing) {
                        streaming = false
                        focus = null
                        zoomState = null
                        zoomRequest++
                        flashMode = ImageCapture.FLASH_MODE_OFF
                        facingBack = !facingBack
                    }
                },
            )
        }
        val flashButton: @Composable () -> Unit = {
            CameraIconButton(
                iconAngle = iconAngle,
                description = stringResource(when (flashMode) {
                    ImageCapture.FLASH_MODE_ON -> R.string.camera_x_flash_on
                    ImageCapture.FLASH_MODE_AUTO -> R.string.camera_x_flash_auto
                    else -> R.string.camera_x_flash_off
                }),
                glyph = when (flashMode) {
                    ImageCapture.FLASH_MODE_ON -> CameraGlyph.FLASH_ON
                    ImageCapture.FLASH_MODE_AUTO -> CameraGlyph.FLASH_AUTO
                    else -> CameraGlyph.FLASH_OFF
                },
                enabled = imageLive && active && (if (fast == null) hasFlash else fastHasFlash) &&
                    !torchOn && !torchPending && !writing && !noFlashTrial,
                onClick = {
                    if (fast != null && imageLive && !writing) {
                        flashMode = ImageCapture.FLASH_MODE_ON
                        returnToCameraX()
                    }
                    if (capture != null && imageCapture === capture && active && streaming && !failed &&
                        hasFlash && !torchOn && !torchPending && !writing && !noFlashTrial
                    ) {
                        val next = when (flashMode) {
                            ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_ON
                            ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_AUTO
                            else -> ImageCapture.FLASH_MODE_OFF
                        }
                        try {
                            capture.flashMode = next
                            flashMode = next
                        } catch (_: Exception) {
                            Toast.makeText(this@CameraPreviewActivity,
                                R.string.camera_x_flash_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
            )
        }
        // Continuous lighting is a separate, explicitly enabled tool; never the flash toggle.
        val onTorchChange: (Boolean) -> Unit = { next ->
            if (next && fast != null && imageLive && !writing) {
                pendingTorch = true
                returnToCameraX()
            }
            if (camera != null && boundCamera === camera && capture != null && active && streaming &&
                !failed && hasFlash && !torchPending && !writing && !noFlashTrial && next != torchOn
            ) {
                torchPending = true
                try {
                    if (next) {
                        capture.flashMode = ImageCapture.FLASH_MODE_OFF
                        flashMode = ImageCapture.FLASH_MODE_OFF
                    }
                    val result = camera.cameraControl.enableTorch(next)
                    result.addListener({
                        if (active && boundCamera === camera && !isDestroyed && !isFinishing) {
                            torchPending = false
                            try {
                                result.get()
                            } catch (_: Exception) {
                                Toast.makeText(this@CameraPreviewActivity,
                                    R.string.camera_x_torch_failed, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }, mainExecutor)
                } catch (_: Exception) {
                    torchPending = false
                    Toast.makeText(this@CameraPreviewActivity,
                        R.string.camera_x_torch_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
        val settingsButton: @Composable () -> Unit = {
            CameraIconButton(
                iconAngle = iconAngle,
                description = stringResource(R.string.camera_x_settings),
                glyph = CameraGlyph.SETTINGS,
                enabled = !writing,
                onClick = { if (!writing) { settingsError = false; settingsOpen = true } },
            )
        }
        val closeButton: @Composable () -> Unit = {
            CameraIconButton(
                iconAngle = iconAngle,
                description = stringResource(R.string.camera_x_close),
                glyph = CameraGlyph.CLOSE,
                enabled = !writing,
                onClick = ::closeCamera,
            )
        }
        val cameraXReady = capture != null && capture.captureMode == shutterMode && boundDeviceTrial == deviceTrial
        val captureEnabled = active && imageLive && !torchPending && !writing && captureQuality != null &&
            !qualityWriting && pendingZoom == null && pendingFocus == null && !pendingTorch && fastZoomTarget == null &&
            (fast != null || cameraXReady)
        val captureFromEitherShutter: () -> Unit = {
            if (captureEnabled && !writing) {
                if (fast != null && fastPort === fast && fastReady && !fastClosing && fastZoomTarget == null) {
                    takeFastPhoto(fast, confirmedDegrees, activeFastRoute, fastZoom?.zoomRatio)
                } else if (fast == null && capture != null && imageCapture === capture && cameraXReady) {
                    takePhoto(capture, mirrored = !facingBack, trial = effectiveTrial, buffered = bufferedProbe,
                        deviceZsl = deviceProbe, zoom = camera?.cameraInfo?.zoomState?.value?.zoomRatio)
                }
            }
        }
        val shutterButton: @Composable () -> Unit = {
            CameraIconButton(
                iconAngle = iconAngle,
                description = stringResource(if (writing) R.string.camera_x_writing else R.string.camera_x_shutter),
                glyph = CameraGlyph.SHUTTER,
                sizeDp = CAMERA_SHUTTER_SIZE_DP,
                enabled = captureEnabled,
                onClick = captureFromEitherShutter,
            )
        }

        // Stable composition slot for the PreviewView, with only its bounds changing.
        // Keep 4:3 (3:4 portrait), FIT_CENTER, and reserve room for the controls.
        BoxWithConstraints(modifier) {
            val baseLayout = cameraPreviewLayout(maxWidth.value, maxHeight.value)
            val wide = baseLayout.sideControls
            val density = LocalDensity.current
            // Match the pixel rounding of the padding below, not independently rounded dp dimensions.
            val railPx = with(density) { baseLayout.railDp.dp.roundToPx() }
            val (imageWidthPx, imageHeightPx) = exactCameraPreviewSize(
                availableWidthPx = (constraints.maxWidth - (if (wide) railPx else 0)).coerceAtLeast(0),
                availableHeightPx = (constraints.maxHeight - (if (wide) 0 else railPx)).coerceAtLeast(0),
                landscape = maxWidth > maxHeight,
            )
            val layout = baseLayout.copy(
                imageWidthDp = with(density) { imageWidthPx.toDp().value },
                imageHeightDp = with(density) { imageHeightPx.toDp().value },
            )
            val controls = cameraControlLayout(maxWidth.value, maxHeight.value, layout, withZoom = true)
            val rail = layout.railDp.dp
            val space = controls.spaceDp.dp
            val outerInset = controls.edgeDp.dp
            val innerInset = minOf(CAMERA_CONTROL_SIDE_MARGIN_DP.dp,
                (space - outerInset - CAMERA_SHUTTER_SIZE_DP.dp).coerceAtLeast(0.dp))
            val imageWidth = layout.imageWidthDp.dp
            val imageHeight = layout.imageHeightDp.dp
            Box(Modifier.fillMaxSize().padding(
                end = if (wide) rail else 0.dp,
                bottom = if (wide) 0.dp else rail,
            )) {
                Box(
                    Modifier.align(if (wide) Alignment.CenterStart else Alignment.TopCenter)
                        .size(imageWidth, imageHeight)
                        .onSizeChanged { size ->
                            focus = null
                            recordPreviewEvent("size", size.width, size.height)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (fast == null) {
                        key(preview) { AndroidView(factory = { preview }, modifier = Modifier.fillMaxSize()) }
                    } else {
                        key(fast) {
                            AndroidView(factory = { fast.view }, modifier = Modifier.fillMaxSize())
                            DisposableEffect(fast) {
                                var multiTouch = false
                                val view = fast.view
                                val taps = GestureDetector(view.context, object : GestureDetector.SimpleOnGestureListener() {
                                    override fun onDown(event: MotionEvent) = true
                                    override fun onSingleTapUp(event: MotionEvent): Boolean {
                                        if (multiTouch || writing || !fastReady || fastClosing ||
                                            view.width <= 0 || view.height <= 0
                                        ) return false
                                        pendingFocus = Offset(event.x / view.width, event.y / view.height)
                                        returnToCameraX()
                                        return true
                                    }
                                })
                                val pinch = ScaleGestureDetector(view.context,
                                    object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                                        override fun onScale(detector: ScaleGestureDetector): Boolean {
                                            val z = fastZoom ?: return false
                                            if (writing || !fastReady || fastClosing) return false
                                            val ratio = cameraPinchZoomRatio(fastZoomTarget ?: z.zoomRatio,
                                                detector.scaleFactor, z.minZoomRatio, z.maxZoomRatio) ?: return false
                                            return changeFastZoom(ratio)
                                        }
                                    }).apply { isQuickScaleEnabled = false; isStylusScaleEnabled = false }
                                view.setOnTouchListener { v, event ->
                                    if (event.actionMasked == MotionEvent.ACTION_DOWN) multiTouch = false
                                    if (event.pointerCount > 1) multiTouch = true
                                    pinch.onTouchEvent(event)
                                    if (taps.onTouchEvent(event) && event.actionMasked == MotionEvent.ACTION_UP && !multiTouch)
                                        v.performClick()
                                    true
                                }
                                onDispose { view.setOnTouchListener(null) }
                            }
                        }
                    }
                    if (imageLive) {
                        CameraGuideOverlay(showGrid, showCenter)
                        focus?.let { FocusOverlay(it) }
                    }
                    if (floatingEnabled && imageWidth >= CAMERA_FLOATING_SHUTTER_DP.dp &&
                        imageHeight >= CAMERA_FLOATING_SHUTTER_DP.dp
                    ) {
                        FloatingCameraShutter(
                            iconAngle = iconAngle,
                            modifier = Modifier.align(AbsoluteAlignment.TopLeft),
                            position = floatingPosition,
                            travelWidthDp = layout.imageWidthDp - CAMERA_FLOATING_SHUTTER_DP,
                            travelHeightDp = layout.imageHeightDp - CAMERA_FLOATING_SHUTTER_DP,
                            enabled = captureEnabled && !settingsSaving,
                            onPositionChange = { floatingPosition = it },
                            onPositionSaved = ::saveFloatingPosition,
                            onCapture = captureFromEitherShutter,
                        )
                    }
                    if (!imageLive && !writing) {
                        Text(
                            stringResource(if (failed) R.string.camera_x_unavailable else R.string.camera_x_waiting),
                            color = Color.White,
                            modifier = iconRotation.widthIn(max = minOf(imageWidth, imageHeight))
                                .background(Color.Black).padding(12.dp),
                        )
                    }
                    if (writing) {
                        Text(
                            stringResource(R.string.camera_x_hold_steady_until_review),
                            color = Color.White,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(6.dp)
                                .then(iconRotation).background(Color.Black).padding(8.dp),
                        )
                    }
                    if (imageLive) {
                        val quality = captureQuality
                        val qualityPosition = Modifier.align(Alignment.TopCenter).padding(4.dp)
                        if (quality != null) {
                            PhotoQualityPicker(quality, !writing && !qualityWriting, { loadCaptureQuality(it) },
                                qualityPosition.then(iconRotation))
                        } else if (!qualityWriting) {
                            TextButton(onClick = { loadCaptureQuality() }, modifier = qualityPosition.then(iconRotation)) {
                                Text(stringResource(R.string.document_retry))
                            }
                        }
                    }
                    if (diagnosticsEnabled) {
                        Box(Modifier.matchParentSize().clipToBounds()) {
                            CameraLiveOrientationDiagnostics(
                                orientation, lifecycle, preview, capture, streaming, bindCount, previewEvents.lastOrNull(),
                                angle = { controlAngle.value },
                            )
                        }
                    }
                }
            }
            val accessoryButtons: @Composable (Boolean) -> Unit = { reversed ->
                if (reversed) {
                    closeButton()
                    settingsButton()
                    flashButton()
                    switchButton()
                } else {
                    switchButton()
                    flashButton()
                    settingsButton()
                    closeButton()
                }
            }
            if (wide) {
                val panel = Modifier.align(Alignment.CenterEnd).width(space).fillMaxHeight()
                    .padding(start = innerInset,
                        end = if (controls.separateShutter) CAMERA_CONTROL_SIDE_MARGIN_DP.dp else outerInset,
                        top = CAMERA_CONTROL_SIDE_MARGIN_DP.dp, bottom = CAMERA_CONTROL_SIDE_MARGIN_DP.dp)
                if (controls.separateShutter) {
                    Row(panel, verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp)) {
                        Column(Modifier.width(CAMERA_ZOOM_CONTROL_DP.dp).fillMaxHeight().verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                            zoomButtons(true)
                        }
                        // Equal free space on either side of the main shutter.
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            shutterButton()
                        }
                        Column(Modifier.width(CAMERA_CONTROL_SIZE_DP.dp).fillMaxHeight().verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp, Alignment.CenterVertically)) {
                            accessoryButtons(true)
                        }
                    }
                } else {
                    Column(panel, horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp)) {
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                            zoomButtons(true)
                        }
                        shutterButton()
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp, Alignment.CenterVertically)) {
                            accessoryButtons(true)
                        }
                    }
                }
            } else {
                val panel = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(space)
                    .padding(start = CAMERA_CONTROL_SIDE_MARGIN_DP.dp, end = CAMERA_CONTROL_SIDE_MARGIN_DP.dp,
                        top = innerInset, bottom = outerInset)
                if (controls.separateShutter) {
                    Column(panel, horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp, Alignment.CenterVertically)) {
                        Row(Modifier.fillMaxWidth().height(CAMERA_ZOOM_CONTROL_DP.dp).horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally)) {
                            zoomButtons(false)
                        }
                        shutterButton()
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp, Alignment.CenterHorizontally)) {
                            accessoryButtons(false)
                        }
                    }
                } else {
                    Row(panel, verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp)) {
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally)) {
                            zoomButtons(false)
                        }
                        shutterButton()
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp, Alignment.CenterHorizontally)) {
                            accessoryButtons(false)
                        }
                    }
                }
            }
        }
        // Separate modal window; do not remove or resize the running PreviewView.
        if (settingsOpen) {
            CameraSettingsDialog(
                showGrid = showGrid,
                showCenter = showCenter,
                floatingEnabled = floatingEnabled,
                onFloatingChange = { next ->
                    if (next != floatingEnabled) saveGuidePreference("floating_shutter", next) { floatingEnabled = next }
                },
                torchOn = torchOn,
                torchEnabled = active && imageLive && (if (fast == null) hasFlash else fastHasFlash) &&
                    !torchPending && !writing && !noFlashTrial,
                onTorchChange = onTorchChange,
                saving = settingsSaving,
                error = settingsError,
                previewEvents = previewEvents,
                fastSelected = fastSelected,
                onFastSelected = { next ->
                    if (BuildConfig.ENABLE_STRESS_TOOLS && !writing) {
                        FastCameraTestSelection.enabled = next
                        fastSelected = next
                        if (next) {
                            fastSuppressed = false
                            CameraShutterTrialSession.current = CameraShutterTrial.OFF
                            shutterTrial = CameraShutterTrial.OFF
                        } else {
                            fastCameraOpenCache.invalidate()
                            if (fastPort != null) returnToCameraX()
                        }
                    }
                },
                shutterTrial = shutterTrial,
                bufferedAvailable = bufferedSupported && flashOff,
                deviceZslAvailable = deviceZslSupported && flashOff,
                shutterTrialEnabled = !writing && !torchOn && !torchPending,
                onShutterTrial = { next ->
                    if (BuildConfig.ENABLE_STRESS_TOOLS && !writing && !torchOn && !torchPending) {
                        FastCameraTestSelection.enabled = false
                        fastSelected = false
                        if (fastPort != null) returnToCameraX()
                        val nextEffective = next.effective(bufferedSupported, flashOff, false, deviceZslSupported)
                        fun rebindMode(trial: CameraShutterTrial) = when (trial) {
                            CameraShutterTrial.LATENCY, CameraShutterTrial.BUFFERED, CameraShutterTrial.DEVICE_DEFAULT,
                            CameraShutterTrial.DEVICE_OFF, CameraShutterTrial.DEVICE_ON -> trial
                            else -> CameraShutterTrial.BASELINE
                        }
                        if (rebindMode(effectiveTrial) != rebindMode(nextEffective)) streaming = false
                        CameraShutterTrialSession.current = next
                        shutterTrial = next
                    }
                },
                diagnosticsEnabled = diagnosticsEnabled,
                onDiagnosticsChange = { enabled ->
                    diagnosticsEnabled = enabled
                    if (!enabled) {
                        previewEvents = emptyList()
                        bindCount = 0
                    }
                },
                onGridChange = { next ->
                    if (next != showGrid) saveGuidePreference("show_grid", next) { showGrid = next }
                },
                onCenterChange = { next ->
                    if (next != showCenter) saveGuidePreference("show_center", next) { showCenter = next }
                },
                onDismiss = { if (!settingsSaving) settingsOpen = false },
            )
        }
    }
}

/** Modal settings use the same Android window orientation as the viewfinder. */
@Composable
private fun CameraSettingsDialog(
    showGrid: Boolean,
    showCenter: Boolean,
    floatingEnabled: Boolean,
    onFloatingChange: (Boolean) -> Unit,
    torchOn: Boolean,
    torchEnabled: Boolean,
    onTorchChange: (Boolean) -> Unit,
    saving: Boolean,
    error: Boolean,
    previewEvents: List<String>,
    fastSelected: Boolean,
    onFastSelected: (Boolean) -> Unit,
    shutterTrial: CameraShutterTrial,
    bufferedAvailable: Boolean,
    deviceZslAvailable: Boolean,
    shutterTrialEnabled: Boolean,
    onShutterTrial: (CameraShutterTrial) -> Unit,
    diagnosticsEnabled: Boolean,
    onDiagnosticsChange: (Boolean) -> Unit,
    onGridChange: (Boolean) -> Unit,
    onCenterChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val gridLabel = stringResource(R.string.camera_x_grid_label)
    val centerLabel = stringResource(R.string.camera_x_center_label)
    val torchLabel = stringResource(R.string.camera_x_torch_label)
    val floatingLabel = stringResource(R.string.camera_x_floating_shutter)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = !saving,
            dismissOnClickOutside = false,
        ),
    ) {
        CameraSettingsLayout(saving, onDismiss) { available ->
            Surface(
                modifier = Modifier.width(available).heightIn(max = available).pointerInput(Unit) {},
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(stringResource(R.string.camera_x_settings), style = MaterialTheme.typography.titleLarge)
                    if (BuildConfig.ENABLE_STRESS_TOOLS) {
                        TextButton(enabled = shutterTrialEnabled && !saving, onClick = { onFastSelected(!fastSelected) }) {
                            Text(stringResource(if (fastSelected) R.string.camera_x_fast_disable else R.string.camera_x_fast_enable))
                        }
                        Text(stringResource(R.string.camera_x_shutter_trial, stringResource(when (shutterTrial) {
                            CameraShutterTrial.OFF -> R.string.camera_x_shutter_trial_off
                            CameraShutterTrial.BASELINE -> R.string.camera_x_shutter_trial_baseline
                            CameraShutterTrial.LATENCY -> R.string.camera_x_shutter_trial_latency
                            CameraShutterTrial.BUFFERED -> if (bufferedAvailable)
                                R.string.camera_x_shutter_trial_buffered else R.string.camera_x_shutter_trial_buffered_fallback
                            CameraShutterTrial.DEVICE_DEFAULT -> R.string.camera_x_device_zsl_default
                            CameraShutterTrial.DEVICE_OFF -> R.string.camera_x_device_zsl_off
                            CameraShutterTrial.DEVICE_ON -> R.string.camera_x_device_zsl_on
                        })))
                        if (shutterTrial.isDeviceZslTrial && !deviceZslAvailable) {
                            Text(stringResource(R.string.camera_x_device_zsl_fallback))
                        }
                        if (shutterTrial == CameraShutterTrial.LATENCY && !bufferedAvailable) {
                            Text(stringResource(R.string.camera_x_shutter_trial_buffered_unavailable))
                        }
                        TextButton(
                            enabled = shutterTrialEnabled && !saving,
                            onClick = {
                                onShutterTrial(when (shutterTrial) {
                                    CameraShutterTrial.OFF -> CameraShutterTrial.BASELINE
                                    CameraShutterTrial.BASELINE -> CameraShutterTrial.LATENCY
                                    CameraShutterTrial.LATENCY -> if (bufferedAvailable)
                                        CameraShutterTrial.BUFFERED else CameraShutterTrial.OFF
                                    CameraShutterTrial.BUFFERED, CameraShutterTrial.DEVICE_DEFAULT,
                                    CameraShutterTrial.DEVICE_OFF, CameraShutterTrial.DEVICE_ON -> CameraShutterTrial.OFF
                                })
                            },
                        ) { Text(stringResource(R.string.camera_x_shutter_trial_change)) }
                        if (deviceZslAvailable) {
                            val modes = listOf(
                                CameraShutterTrial.DEVICE_DEFAULT to R.string.camera_x_device_zsl_default,
                                CameraShutterTrial.DEVICE_OFF to R.string.camera_x_device_zsl_off,
                                CameraShutterTrial.DEVICE_ON to R.string.camera_x_device_zsl_on,
                            )
                            for ((mode, label) in modes) {
                                TextButton(
                                    onClick = { onShutterTrial(mode) },
                                    enabled = shutterTrialEnabled && !saving && shutterTrial != mode,
                                ) { Text(stringResource(label)) }
                            }
                        } else {
                            Text(stringResource(R.string.camera_x_device_zsl_unavailable))
                        }
                        val diagnosticsLabel = stringResource(R.string.camera_x_orientation_diagnostics_toggle)
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(diagnosticsLabel, modifier = Modifier.weight(1f))
                            Switch(
                                checked = diagnosticsEnabled,
                                onCheckedChange = onDiagnosticsChange,
                                enabled = !saving,
                                modifier = Modifier.semantics { contentDescription = diagnosticsLabel },
                            )
                        }
                    }
                    if (diagnosticsEnabled && previewEvents.isNotEmpty()) {
                        Text(
                            stringResource(R.string.camera_x_orientation_diagnostics) + "\n" +
                                previewEvents.last(),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(gridLabel, modifier = Modifier.weight(1f))
                        Switch(
                            checked = showGrid,
                            onCheckedChange = onGridChange,
                            enabled = !saving,
                            modifier = Modifier.semantics { contentDescription = gridLabel },
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(centerLabel, modifier = Modifier.weight(1f))
                        Switch(
                            checked = showCenter,
                            onCheckedChange = onCenterChange,
                            enabled = !saving,
                            modifier = Modifier.semantics { contentDescription = centerLabel },
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(torchLabel, modifier = Modifier.weight(1f))
                        Switch(
                            checked = torchOn,
                            onCheckedChange = onTorchChange,
                            enabled = torchEnabled && !saving,
                            modifier = Modifier.semantics { contentDescription = torchLabel },
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(floatingLabel, modifier = Modifier.weight(1f))
                        Switch(
                            checked = floatingEnabled,
                            onCheckedChange = onFloatingChange,
                            enabled = !saving,
                            modifier = Modifier.semantics { contentDescription = floatingLabel },
                        )
                    }
                    if (diagnosticsEnabled && previewEvents.size > 1) {
                        Text(previewEvents.dropLast(1).asReversed().joinToString("\n"),
                            style = MaterialTheme.typography.labelSmall)
                    }
                    if (saving) Text(stringResource(R.string.camera_x_settings_saving))
                    if (error) Text(
                        stringResource(R.string.camera_x_settings_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = onDismiss, enabled = !saving, modifier = Modifier.align(Alignment.End)) {
                        Text(stringResource(R.string.camera_x_close))
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraSettingsLayout(
    saving: Boolean,
    onDismiss: () -> Unit,
    content: @Composable (androidx.compose.ui.unit.Dp) -> Unit,
) {
    val dismiss by rememberUpdatedState(onDismiss)
    Box(Modifier.fillMaxSize()) {
        // The dialog window fills the screen. Handle outside taps inside the modal
        // so the viewfinder never receives the same gesture.
        Box(Modifier.matchParentSize().pointerInput(saving) {
            detectTapGestures { if (!saving) dismiss() }
        })
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            content((minOf(maxWidth, maxHeight, 380.dp) - 24.dp).coerceAtLeast(0.dp))
        }
    }
}

internal class BuiltInCaptureSession : ViewModel() {
    val shutter = BuiltInShutter()
}

@Composable
private fun CameraLiveOrientationDiagnostics(
    orientation: CameraControlOrientation,
    lifecycle: Lifecycle,
    preview: PreviewView,
    capture: ImageCapture?,
    streaming: Boolean,
    bindCount: Int,
    lastEvent: String?,
    angle: () -> Float,
) {
    var captureDegrees by remember(capture) { mutableStateOf<Int?>(null) }
    var previewSize by remember(preview) { mutableStateOf(IntSize.Zero) }
    var iconDegrees by remember { mutableIntStateOf(0) }
    LaunchedEffect(lifecycle, preview, capture) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                captureDegrees = capture?.targetRotation?.let(::surfaceDegrees)
                previewSize = IntSize(preview.width, preview.height)
                iconDegrees = Math.floorMod(angle().roundToInt(), 360)
                delay(100)
            }
        }
    }
    val sample = orientation.sample
    val raw = sample?.let {
        val xyz = "%.2f %.2f %.2f".format(it.x, it.y, it.z)
        it.w?.let { w -> "$xyz %.2f".format(w) } ?: xyz
    } ?: "—"
    val source = orientation.source?.substringAfterLast('.') ?: "—"
    val roll = sample?.roll?.roundToInt() ?: "—"
    val physical = orientation.confirmedDegrees ?: "—"
    Text(
        "$source  raw=$raw  roll=$roll°\n" +
            "směr=$physical°  okno=${orientation.displayDegrees}°  foto=${captureDegrees ?: "—"}°  " +
            "ikony=$iconDegrees°\n" +
            "${previewSize.width}×${previewSize.height} px  stream=${if (streaming) "ON" else "OFF"}  bind=$bindCount\n" +
            (lastEvent ?: ""),
        color = Color.White,
        style = MaterialTheme.typography.labelSmall,
        modifier = Modifier.background(Color.Black.copy(alpha = 0.75f)).padding(4.dp),
    )
}

internal fun surfaceDegrees(rotation: Int): Int = when (rotation) {
    Surface.ROTATION_90 -> 90
    Surface.ROTATION_180 -> 180
    Surface.ROTATION_270 -> 270
    else -> 0
}

private enum class FocusState { STARTED, FOCUSED, NOT_FOCUSED }
private data class FocusMarker(val point: Offset, val state: FocusState, val request: Long)

private fun attachPreviewGestures(
    preview: PreviewView,
    camera: Camera,
    executor: Executor,
    canInteract: () -> Boolean,
    onPinch: () -> Unit,
    getFocus: () -> FocusMarker?,
    setFocus: (FocusMarker?) -> Unit,
): () -> Unit {
    var multiTouch = false
    var focusRequest = 0L
    var clearFocus: Runnable? = null
    val taps = GestureDetector(preview.context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true

        override fun onSingleTapUp(event: MotionEvent): Boolean {
            if (multiTouch || !canInteract()) return false
            val factory = preview.meteringPointFactory
            val autofocus = factory.createPoint(event.x, event.y, 1f / 6f)
            val exposure = factory.createPoint(event.x, event.y, 1f / 4f)
            val action = FocusMeteringAction.Builder(autofocus, FocusMeteringAction.FLAG_AF)
                .addPoint(exposure, FocusMeteringAction.FLAG_AE)
                .build()
            val request = ++focusRequest
            setFocus(FocusMarker(Offset(event.x, event.y), FocusState.STARTED, request))
            clearFocus?.let(preview::removeCallbacks)
            clearFocus = Runnable {
                if (getFocus()?.request == request) setFocus(null)
            }.also { preview.postDelayed(it, action.autoCancelDurationInMillis) }

            fun complete(state: FocusState) {
                if (canInteract()) getFocus()?.takeIf { it.request == request }?.let {
                    setFocus(it.copy(state = state))
                }
            }

            try {
                val result = camera.cameraControl.startFocusAndMetering(action)
                result.addListener({
                    val outcome = try {
                        if (result.get().isFocusSuccessful) FocusState.FOCUSED else FocusState.NOT_FOCUSED
                    } catch (_: Exception) {
                        FocusState.NOT_FOCUSED
                    }
                    complete(outcome)
                }, executor)
            } catch (_: Exception) {
                complete(FocusState.NOT_FOCUSED)
            }
            return true
        }
    }).apply { setOnDoubleTapListener(null) }
    val pinch = ScaleGestureDetector(preview.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (!canInteract()) return false
            val zoom = camera.cameraInfo.zoomState.value ?: return false
            val next = cameraPinchZoomRatio(zoom.zoomRatio, detector.scaleFactor, zoom.minZoomRatio, zoom.maxZoomRatio)
                ?: return false
            if (next != zoom.zoomRatio) {
                onPinch()
                // A newer gesture/preset can replace this request. ZoomState is authoritative.
                camera.cameraControl.setZoomRatio(next)
            }
            return true
        }
    }).apply {
        isQuickScaleEnabled = false
        isStylusScaleEnabled = false
    }
    preview.setOnTouchListener { view, event ->
        if (event.actionMasked == MotionEvent.ACTION_DOWN) multiTouch = false
        if (event.pointerCount > 1) multiTouch = true
        pinch.onTouchEvent(event)
        val tapped = taps.onTouchEvent(event)
        if (tapped && event.actionMasked == MotionEvent.ACTION_UP && !multiTouch) view.performClick()
        true
    }
    return {
        preview.setOnTouchListener(null)
        clearFocus?.let(preview::removeCallbacks)
    }
}

/** Draw-only overlay: same measured bounds and pixel coordinates as the PreviewView. */
@Composable
private fun FocusOverlay(marker: FocusMarker) {
    Canvas(Modifier.fillMaxSize().clipToBounds()) {
        val point = marker.point
        if (point.x !in 0f..size.width || point.y !in 0f..size.height) return@Canvas
        val half = 24.dp.toPx()
        val topLeft = point - Offset(half, half)
        val frameSize = Size(2 * half, 2 * half)
        val color = when (marker.state) {
            FocusState.STARTED -> Color(0xFFFFD54F)
            FocusState.FOCUSED -> Color(0xFF69F0AE)
            else -> Color(0xFFFF7070)
        }
        drawRect(Color.Black, topLeft, frameSize, style = Stroke(4.dp.toPx()))
        drawRect(color, topLeft, frameSize, style = Stroke(2.dp.toPx()))
        // Shape distinguishes the two results even when the colors are hard to see.
        val a = half * 0.30f
        when (marker.state) {
            FocusState.STARTED -> Unit
            FocusState.FOCUSED -> {
                val left = point + Offset(-a, 0f)
                val middle = point + Offset(-a * 0.2f, a)
                val right = point + Offset(a, -a)
                drawLine(color, left, middle, strokeWidth = 2.dp.toPx())
                drawLine(color, middle, right, strokeWidth = 2.dp.toPx())
            }
            FocusState.NOT_FOCUSED -> {
                drawLine(color, point - Offset(a, a), point + Offset(a, a), strokeWidth = 2.dp.toPx())
                drawLine(color, point + Offset(-a, a), point + Offset(a, -a), strokeWidth = 2.dp.toPx())
            }
        }
    }
}

/** Composition guides only; never consume touch or change autofocus or image data. */
@Composable
private fun CameraGuideOverlay(showGrid: Boolean, showCenter: Boolean) {
    Canvas(Modifier.fillMaxSize().clipToBounds()) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        if (showGrid) {
            for (i in 1..2) {
                val x = w * i / 3f
                val y = h * i / 3f
                val shadow = Color.Black.copy(alpha = 0.35f)
                val guide = Color.White.copy(alpha = 0.60f)
                drawLine(shadow, Offset(x, 0f), Offset(x, h), strokeWidth = 2.dp.toPx())
                drawLine(shadow, Offset(0f, y), Offset(w, y), strokeWidth = 2.dp.toPx())
                drawLine(guide, Offset(x, 0f), Offset(x, h), strokeWidth = 1.dp.toPx())
                drawLine(guide, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
            }
        }
        if (showCenter) {
            val center = Offset(w / 2f, h / 2f)
            val radius = minOf(9.dp.toPx(), w / 4f, h / 4f)
            val arm = radius * 0.45f
            val black = Color.Black.copy(alpha = 0.75f)
            val white = Color.White.copy(alpha = 0.85f)
            drawCircle(black, radius, center, style = Stroke(3.dp.toPx()))
            drawCircle(white, radius, center, style = Stroke(1.2.dp.toPx()))
            for ((color, stroke) in listOf(black to 3.dp.toPx(), white to 1.2.dp.toPx())) {
                drawLine(color, center - Offset(arm, 0f), center + Offset(arm, 0f), strokeWidth = stroke)
                drawLine(color, center - Offset(0f, arm), center + Offset(0f, arm), strokeWidth = stroke)
            }
        }
    }
}

@Composable
private fun CameraZoomButton(
    iconAngle: State<Float>, ratio: Float, selected: Boolean, enabled: Boolean, onClick: () -> Unit,
) {
    FilledIconButton(
        onClick = onClick, enabled = enabled, shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (selected) Color(0xFF606060) else Color(0xFF303030),
            contentColor = Color.White,
            disabledContainerColor = Color(0xFF242424),
        ),
        modifier = Modifier.size(CAMERA_ZOOM_CONTROL_DP.dp),
    ) {
        Text(cameraZoomLabel(ratio), modifier = Modifier.graphicsLayer { rotationZ = iconAngle.value },
            style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
    }
}


/** The overlay owns only touches beginning on its button. The camera's normal gestures
 * remain available everywhere else. A single recognizer arbitrates tap vs drag.
 */
@Composable
private fun FloatingCameraShutter(
    iconAngle: State<Float>,
    modifier: Modifier,
    position: FloatingShutterPosition,
    travelWidthDp: Float,
    travelHeightDp: Float,
    enabled: Boolean,
    onPositionChange: (FloatingShutterPosition) -> Unit,
    onPositionSaved: (FloatingShutterPosition) -> Unit,
    onCapture: () -> Unit,
) {
    val density = LocalDensity.current
    val travelX = with(density) { travelWidthDp.dp.toPx() }
    val travelY = with(density) { travelHeightDp.dp.toPx() }
    val latestPosition by rememberUpdatedState(position)
    val latestMove by rememberUpdatedState(onPositionChange)
    val latestSave by rememberUpdatedState(onPositionSaved)
    val latestCapture by rememberUpdatedState(onCapture)
    val description = stringResource(R.string.camera_x_floating_shutter)
    Box(
        modifier = modifier
            .absoluteOffset { IntOffset((position.x * travelX).roundToInt(), (position.y * travelY).roundToInt()) }
            .size(CAMERA_FLOATING_SHUTTER_DP.dp)
            .background(Color.Black.copy(alpha = .38f), CircleShape)
            .semantics {
                contentDescription = description
                role = Role.Button
                if (enabled) onClick { latestCapture(); true } else disabled()
            }
            .pointerInput(enabled, travelX, travelY) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    if (!enabled) return@awaitEachGesture
                    val start = latestPosition
                    val gesture = FloatingShutterGesture(start, viewConfiguration.touchSlop, travelX, travelY)
                    var completed = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null || change.isConsumed ||
                                event.changes.any { it.id != down.id && (it.pressed || it.previousPressed) }
                            ) {
                                gesture.cancel()
                                break
                            }
                            val delta = change.positionChange()
                            gesture.move(delta.x, delta.y)
                            change.consume()
                            if (gesture.dragged) latestMove(gesture.position)
                            if (!change.pressed) {
                                val action = gesture.finish(
                                    change.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis,
                                )
                                completed = action != FloatingShutterAction.NONE
                                when (action) {
                                    FloatingShutterAction.CAPTURE -> latestCapture()
                                    FloatingShutterAction.MOVE -> latestSave(gesture.position)
                                    FloatingShutterAction.NONE -> Unit
                                }
                                break
                            }
                        }
                    } finally {
                        if (!completed && gesture.dragged) latestMove(start)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize().graphicsLayer { rotationZ = iconAngle.value }) {
            val color = Color.White.copy(alpha = if (enabled) .85f else .30f)
            val radius = size.minDimension / 2f
            drawCircle(color, radius * .85f, center, style = Stroke(2.dp.toPx()))
            drawCircle(color, radius * .69f, center)
        }
    }
}

private enum class CameraGlyph { SWITCH, FLASH_OFF, FLASH_ON, FLASH_AUTO, SETTINGS, CLOSE, SHUTTER }

/** Compact, accessible camera controls. */
@Composable
private fun CameraIconButton(
    iconAngle: State<Float>,
    description: String,
    glyph: CameraGlyph,
    onClick: () -> Unit,
    enabled: Boolean = true,
    selected: Boolean = false,
    sizeDp: Float = CAMERA_CONTROL_SIZE_DP,
) {
    FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = Color(0xFF383838),
            disabledContainerColor = Color(0xFF242424),
        ),
        modifier = Modifier.size(sizeDp.dp).semantics { contentDescription = description },
    ) {
        Canvas(Modifier.size(if (glyph == CameraGlyph.SHUTTER) 76.dp else 32.dp)
            .graphicsLayer { rotationZ = iconAngle.value }) {
            val color = when {
                !enabled -> Color.White.copy(alpha = 0.35f)
                selected -> Color(0xFFFFD54F)
                else -> Color.White
            }
            val w = size.width
            val h = size.height
            val stroke = 2.dp.toPx()
            fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
                drawLine(color, Offset(w*x1, h*y1), Offset(w*x2, h*y2), strokeWidth = stroke)
            }
            when (glyph) {
                CameraGlyph.SHUTTER -> {
                    val radius = size.minDimension / 2f
                    drawCircle(color, radius * 0.9f, center, style = Stroke(stroke))
                    drawCircle(color, radius * 0.79f, center)
                }
                CameraGlyph.SWITCH -> {
                    drawArc(color, 205f, 145f, false, Offset(w*.12f,h*.12f),
                        Size(w*.76f,h*.76f), style = Stroke(stroke))
                    drawArc(color, 25f, 145f, false, Offset(w*.12f,h*.12f),
                        Size(w*.76f,h*.76f), style = Stroke(stroke))
                    line(.87f,.21f,.87f,.44f)
                    line(.87f,.44f,.64f,.44f)
                    line(.13f,.79f,.13f,.56f)
                    line(.13f,.56f,.36f,.56f)
                }
                CameraGlyph.FLASH_OFF, CameraGlyph.FLASH_ON, CameraGlyph.FLASH_AUTO -> {
                    val scale = if (glyph == CameraGlyph.FLASH_AUTO) .72f else 1f
                    val shift = if (glyph == CameraGlyph.FLASH_AUTO) -.04f else 0f
                    fun bolt(x1: Float, y1: Float, x2: Float, y2: Float) =
                        line(x1*scale+shift, y1, x2*scale+shift, y2)
                    bolt(.57f,.06f,.22f,.53f)
                    bolt(.22f,.53f,.49f,.53f)
                    bolt(.49f,.53f,.43f,.94f)
                    bolt(.43f,.94f,.78f,.43f)
                    bolt(.78f,.43f,.51f,.43f)
                    bolt(.51f,.43f,.57f,.06f)
                    if (glyph == CameraGlyph.FLASH_OFF) line(.08f,.1f,.92f,.9f)
                    if (glyph == CameraGlyph.FLASH_AUTO) {
                        line(.62f,.72f,.77f,.32f)
                        line(.77f,.32f,.92f,.72f)
                        line(.68f,.57f,.86f,.57f)
                    }
                }
                CameraGlyph.SETTINGS -> {
                    val center = Offset(w / 2f, h / 2f)
                    val radius = minOf(w, h)
                    drawCircle(color, radius * .15f, center, style = Stroke(stroke))
                    val gear = androidx.compose.ui.graphics.Path()
                    for (i in 0 until 32) {
                        val angle = (i * 2.0 * Math.PI / 32.0) - Math.PI / 2.0
                        val r = radius * if (i % 4 == 1 || i % 4 == 2) .45f else .33f
                        val x = center.x + (kotlin.math.cos(angle) * r).toFloat()
                        val y = center.y + (kotlin.math.sin(angle) * r).toFloat()
                        if (i == 0) gear.moveTo(x, y) else gear.lineTo(x, y)
                    }
                    gear.close()
                    drawPath(gear, color, style = Stroke(stroke))
                }
                CameraGlyph.CLOSE -> {
                    line(.18f,.18f,.82f,.82f)
                    line(.82f,.18f,.18f,.82f)
                }
            }
        }
    }
}
