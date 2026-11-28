package cz.craftplan.app

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.TorchState
import androidx.camera.core.ZoomState
import androidx.camera.core.CameraControl
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.camera.view.TapToFocusInfo
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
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
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
    private var permitted by mutableStateOf(false)
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        permitted = hasCameraPermission()
        updateSystemBars()
    }

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(BUILT_IN_CAPTURE_ID)?.let { runCatching { PhotoId(it) }.getOrNull() }
        if (!BuildConfig.ENABLE_STRESS_TOOLS || id == null || id == PhotoId.SYNTHETIC_WORKBENCH ||
            shutter.started || savedInstanceState?.getBoolean("capture_started") == true
        ) {
            finish()
            return
        }
        attempt = id
        permitted = hasCameraPermission()
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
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

    private fun takePhoto(controller: LifecycleCameraController) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing ||
            isDestroyed || !hasCameraPermission() || !shutter.begin()
        ) return
        writing = true
        val lease = BuiltInCaptureWrites.claim(attempt)
        fun deliver(code: Int) {
            lease?.close()
            if (!shutter.complete() || isDestroyed || isFinishing) return
            setResult(code)
            finish()
        }
        try {
            checkNotNull(lease)
            val target = CameraCaptureStore.unusedOutputFile(filesDir, attempt)
            // CameraController applies physical target rotation and front-preview mirroring via EXIF.
            controller.takePicture(ImageCapture.OutputFileOptions.Builder(target).build(),
                ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(results: ImageCapture.OutputFileResults) = deliver(RESULT_OK)
                    override fun onError(exception: ImageCaptureException) = deliver(BUILT_IN_WRITE_FAILED)
                })
        } catch (_: Exception) {
            deliver(BUILT_IN_WRITE_FAILED)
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

    /**
     * Physical rotation affects the UI glyphs only. PreviewView stays in its
     * display coordinate space; CameraController manages its own use-case rotation.
     */
    @Composable
    private fun cameraIconRotation(preview: PreviewView): CameraRotationReading {
        var reading by remember { mutableStateOf(CameraRotationReading(0, emptyList())) }
        DisposableEffect(preview) {
            val manager = getSystemService(DisplayManager::class.java)
            val handler = Handler(Looper.getMainLooper())
            val filter = CameraIconOrientationFilter()
            var rawOrientation: Int? = null
            var sensor: OrientationEventListener? = null
            var listening = false
            var generation = 0L
            fun currentDisplayDegrees(): Int? =
                (preview.display?.rotation ?: display?.rotation)?.let(::surfaceDegrees)

            fun update(source: String) {
                val viewRotation = preview.display?.rotation
                val activityRotation = display?.rotation
                val screenDegrees = (viewRotation ?: activityRotation)?.let(::surfaceDegrees) ?: return
                val physicalDegrees = filter.confirmedDegrees ?: screenDegrees
                val target = nearestCameraIconRotation(reading.degrees, physicalDegrees, screenDegrees)
                // Report raw, pending and accepted UI orientation, only on transitions.
                // No image, capture ID, touch location, or other user data.
                val line = "$source V=${viewRotation?.let(::surfaceDegrees) ?: "-"} " +
                    "A=${activityRotation?.let(::surfaceDegrees) ?: "-"} R=${rawOrientation ?: "-"} " +
                    "S=${filter.confirmedDegrees ?: "-"} P=${filter.pendingDegrees ?: "-"} " +
                    "UI=${Math.floorMod(target, 360)}"
                if (line != reading.events.lastOrNull() || target != reading.degrees) {
                    reading = CameraRotationReading(target, (reading.events + line).takeLast(6))
                }
            }
            val confirmPending = Runnable {
                if (listening && filter.confirm()) update("stable")
            }
            fun onOrientation(raw: Int) {
                val screenDegrees = currentDisplayDegrees() ?: return
                val wasKnown = rawOrientation?.let { it in 0..359 }
                val acceptedBefore = filter.confirmedDegrees
                rawOrientation = raw
                val pendingChanged = filter.observe(raw, screenDegrees)
                if (pendingChanged) {
                    handler.removeCallbacks(confirmPending)
                    if (filter.pendingDegrees != null) {
                        handler.postDelayed(confirmPending, CAMERA_ICON_ROTATION_CONFIRM_MS)
                    }
                }
                if (pendingChanged || acceptedBefore != filter.confirmedDegrees ||
                    wasKnown != (raw in 0..359)
                ) update("sensor")
            }
            val displayListener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) = Unit
                override fun onDisplayChanged(displayId: Int) {
                    if (listening && displayId == (preview.display ?: display)?.displayId) update("display")
                }
            }
            val attachListener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (listening) update("attach")
                }
                override fun onViewDetachedFromWindow(v: View) = Unit
            }
            fun start() {
                if (listening) return
                listening = true
                val session = ++generation
                filter.reset()
                rawOrientation = null
                update("resume")
                manager?.registerDisplayListener(displayListener, handler)
                // Standard Android orientation events provide raw degrees and UNKNOWN.
                // Only the UI uses this filter; CameraController retains its own rotation.
                val next = object : OrientationEventListener(this@CameraPreviewActivity) {
                    override fun onOrientationChanged(orientation: Int) {
                        if (listening && generation == session) onOrientation(orientation)
                    }
                }
                if (next.canDetectOrientation()) {
                    sensor = next
                    next.enable()
                }
            }
            fun stop() {
                if (!listening) return
                listening = false
                generation++
                sensor?.disable()
                sensor = null
                handler.removeCallbacks(confirmPending)
                filter.reset()
                manager?.unregisterDisplayListener(displayListener)
            }
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> start()
                    Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_DESTROY -> stop()
                    else -> Unit
                }
            }
            preview.addOnAttachStateChangeListener(attachListener)
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                preview.removeOnAttachStateChangeListener(attachListener)
                stop()
            }
        }
        return reading
    }

    @Composable
    private fun LivePreview(modifier: Modifier) {
        val preview = remember {
            PreviewView(this).apply {
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                scaleType = PreviewView.ScaleType.FIT_CENTER
            }
        }
        val controller = remember {
            try {
                LifecycleCameraController(applicationContext)
            } catch (_: Exception) {
                null
            }
        }
        val mainExecutor = remember { ContextCompat.getMainExecutor(this) }
        var active by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(controller == null) }
        var streaming by remember { mutableStateOf(false) }
        var canSwitch by remember { mutableStateOf(false) }
        var facingBack by remember { mutableStateOf(true) }
        var hasFlash by remember { mutableStateOf(false) }
        var torchOn by remember { mutableStateOf(false) }
        var torchPending by remember { mutableStateOf(false) }
        var flashMode by remember { mutableStateOf(ImageCapture.FLASH_MODE_OFF) }
        var zoomState by remember { mutableStateOf<ZoomState?>(null) }
        var zoomRequest by remember { mutableStateOf(0L) }
        var focus by remember { mutableStateOf<FocusMarker?>(null) }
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

        DisposableEffect(controller, preview) {
            active = true
            val streamObserver = Observer<PreviewView.StreamState> { value ->
                streaming = value == PreviewView.StreamState.STREAMING
                if (!streaming) focus = null
                zoomState = if (streaming) controller?.cameraInfo?.zoomState?.value else null
                hasFlash = streaming && controller?.cameraInfo?.hasFlashUnit() == true
            }
            val torchObserver = Observer<Int> { value -> torchOn = value == TorchState.ON }
            val zoomObserver = Observer<ZoomState> { value ->
                if (active && streaming) zoomState = value
            }
            // CameraX reports coordinates in PreviewView pixels and the actual AF result.
            // Observe only; do not intercept touches or initiate a second focus request.
            val focusObserver = Observer<TapToFocusInfo> { info ->
                val point = info.tapPoint?.let { Offset(it.x, it.y) }
                val state = info.focusState
                focus = when {
                    !active || !streaming || failed || point == null ||
                        !point.x.isFinite() || !point.y.isFinite() -> null
                    state == CameraController.TAP_TO_FOCUS_STARTED -> FocusMarker(point, state)
                    state == CameraController.TAP_TO_FOCUS_FOCUSED ||
                        state == CameraController.TAP_TO_FOCUS_NOT_FOCUSED ||
                        state == CameraController.TAP_TO_FOCUS_FAILED ->
                        focus?.takeIf { it.point == point }?.copy(state = state)
                    else -> null
                }
            }
            val focusLifecycle = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) focus = null
            }
            lifecycle.addObserver(focusLifecycle)
            if (controller != null) {
                try {
                    preview.previewStreamState.observe(this@CameraPreviewActivity, streamObserver)
                    controller.torchState.observe(this@CameraPreviewActivity, torchObserver)
                    controller.zoomState.observe(this@CameraPreviewActivity, zoomObserver)
                    controller.tapToFocusInfoState.observe(this@CameraPreviewActivity, focusObserver)
                    val initialized = controller.initializationFuture
                    initialized.addListener({
                        if (active && !isFinishing && !isDestroyed && hasCameraPermission()) {
                            try {
                                // get() here cannot block: this listener runs only after completion.
                                initialized.get()
                                val back = controller.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
                                val front = controller.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                                if (!back && !front) {
                                    failed = true
                                } else {
                                    facingBack = back
                                    canSwitch = back && front
                                    controller.cameraSelector = if (back) CameraSelector.DEFAULT_BACK_CAMERA
                                        else CameraSelector.DEFAULT_FRONT_CAMERA
                                    controller.setEnabledUseCases(CameraController.IMAGE_CAPTURE)
                                    controller.setImageCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                                    controller.setImageCaptureFlashMode(ImageCapture.FLASH_MODE_OFF)
                                    controller.setPinchToZoomEnabled(true)
                                    controller.setTapToFocusEnabled(true)
                                    controller.bindToLifecycle(this@CameraPreviewActivity)
                                    preview.controller = controller
                                }
                            } catch (_: Exception) {
                                failed = true
                                controller.unbind()
                            }
                        }
                    }, mainExecutor)
                } catch (_: Exception) {
                    failed = true
                }
            }
            onDispose {
                active = false
                focus = null
                lifecycle.removeObserver(focusLifecycle)
                controller?.tapToFocusInfoState?.removeObserver(focusObserver)
                preview.previewStreamState.removeObserver(streamObserver)
                controller?.torchState?.removeObserver(torchObserver)
                controller?.zoomState?.removeObserver(zoomObserver)
                preview.controller = null
                controller?.unbind()
            }
        }

        val orientationReading = cameraIconRotation(preview)
        val iconRotation = orientationReading.degrees
        val zoom = zoomState
        val zoomPresets = if (zoom == null) emptyList() else cameraZoomPresets(zoom.minZoomRatio, zoom.maxZoomRatio)
        val zoomButtons: @Composable () -> Unit = {
            if (zoom != null) {
                val current = zoom.zoomRatio
                for (ratio in zoomPresets) {
                    CameraZoomButton(
                        ratio = ratio, selected = isCameraZoomPresetSelected(ratio, current),
                        rotationDegrees = iconRotation,
                        enabled = controller != null && active && streaming && !failed && !writing,
                        onClick = {
                            val latest = controller?.cameraInfo?.zoomState?.value
                            if (controller != null && active && streaming && !failed && !writing &&
                                latest != null && ratio in latest.minZoomRatio..latest.maxZoomRatio
                            ) {
                                val request = ++zoomRequest
                                try {
                                    val result = controller.setZoomRatio(ratio)
                                    result.addListener({
                                        if (active && !isDestroyed && !isFinishing && request == zoomRequest) {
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
                    Text(cameraZoomLabel(current), color = Color.White,
                        modifier = Modifier.rotate(iconRotation.toFloat()),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1, softWrap = false)
                }
            }
        }
        val switchButton: @Composable () -> Unit = {
            CameraIconButton(
                description = stringResource(R.string.camera_x_switch),
                glyph = CameraGlyph.SWITCH,
                rotationDegrees = iconRotation,
                enabled = controller != null && streaming && !failed && canSwitch && !torchPending && !writing,
                onClick = {
                    if (controller != null && active && streaming && !failed && canSwitch && !torchPending && !writing) {
                        try {
                            val next = if (facingBack) CameraSelector.DEFAULT_FRONT_CAMERA
                                else CameraSelector.DEFAULT_BACK_CAMERA
                            focus = null
                            zoomState = null
                            zoomRequest++
                            controller.setImageCaptureFlashMode(ImageCapture.FLASH_MODE_OFF)
                            flashMode = ImageCapture.FLASH_MODE_OFF
                            controller.cameraSelector = next
                            facingBack = !facingBack
                            hasFlash = controller.cameraInfo?.hasFlashUnit() == true
                        } catch (_: Exception) {
                            failed = true
                            controller.unbind()
                        }
                    }
                },
            )
        }
        val flashButton: @Composable () -> Unit = {
            CameraIconButton(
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
                rotationDegrees = iconRotation,
                enabled = controller != null && active && streaming && !failed && hasFlash &&
                    !torchOn && !torchPending && !writing,
                onClick = {
                    if (controller != null && active && streaming && !failed && hasFlash &&
                        controller.cameraInfo?.hasFlashUnit() == true && !torchOn && !torchPending && !writing
                    ) {
                        val next = when (flashMode) {
                            ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_ON
                            ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_AUTO
                            else -> ImageCapture.FLASH_MODE_OFF
                        }
                        try {
                            controller.setImageCaptureFlashMode(next)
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
            if (controller != null && active && streaming && !failed && hasFlash &&
                controller.cameraInfo?.hasFlashUnit() == true && !torchPending && !writing && next != torchOn
            ) {
                torchPending = true
                try {
                    if (next) {
                        controller.setImageCaptureFlashMode(ImageCapture.FLASH_MODE_OFF)
                        flashMode = ImageCapture.FLASH_MODE_OFF
                    }
                    val result = controller.enableTorch(next)
                    result.addListener({
                        if (active && !isDestroyed && !isFinishing) {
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
                description = stringResource(R.string.camera_x_settings),
                glyph = CameraGlyph.SETTINGS,
                rotationDegrees = iconRotation,
                enabled = !writing,
                onClick = { if (!writing) { settingsError = false; settingsOpen = true } },
            )
        }
        val closeButton: @Composable () -> Unit = {
            CameraIconButton(
                description = stringResource(R.string.camera_x_close),
                glyph = CameraGlyph.CLOSE,
                rotationDegrees = iconRotation,
                enabled = !writing,
                onClick = ::closeCamera,
            )
        }
        val captureEnabled = controller != null && active && streaming && !failed && !torchPending && !writing
        val captureFromEitherShutter: () -> Unit = {
            if (controller != null && active && streaming && !failed && !torchPending && !writing) takePhoto(controller)
        }
        val shutterButton: @Composable () -> Unit = {
            CameraIconButton(
                description = stringResource(if (writing) R.string.camera_x_writing else R.string.camera_x_shutter),
                glyph = CameraGlyph.SHUTTER,
                rotationDegrees = iconRotation,
                sizeDp = CAMERA_SHUTTER_SIZE_DP,
                enabled = captureEnabled,
                onClick = captureFromEitherShutter,
            )
        }

        // Stable composition slot for the PreviewView, with only its bounds changing.
        // Keep 4:3 (3:4 portrait), FIT_CENTER, and reserve room for the controls.
        BoxWithConstraints(modifier) {
            val layout = cameraPreviewLayout(maxWidth.value, maxHeight.value)
            val wide = layout.sideControls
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
                        .onSizeChanged { focus = null },
                    contentAlignment = Alignment.Center,
                ) {
                    AndroidView(factory = { preview }, modifier = Modifier.fillMaxSize())
                    if (streaming && !failed) {
                        CameraGuideOverlay(showGrid, showCenter)
                        focus?.let { FocusOverlay(it) }
                    }
                    if (floatingEnabled && imageWidth >= CAMERA_FLOATING_SHUTTER_DP.dp &&
                        imageHeight >= CAMERA_FLOATING_SHUTTER_DP.dp
                    ) {
                        FloatingCameraShutter(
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
                    if (failed || !streaming) {
                        Text(
                            stringResource(if (failed) R.string.camera_x_unavailable else R.string.camera_x_waiting),
                            color = Color.White,
                            modifier = Modifier.widthIn(max = minOf(imageWidth, imageHeight))
                                .rotate(iconRotation.toFloat())
                                .background(Color.Black).padding(12.dp),
                        )
                    }
                }
            }
            val accessoryButtons: @Composable () -> Unit = {
                switchButton()
                flashButton()
                settingsButton()
                closeButton()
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
                            zoomButtons()
                        }
                        // Equal free space on either side of the main shutter.
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            shutterButton()
                        }
                        Column(Modifier.width(CAMERA_CONTROL_SIZE_DP.dp).fillMaxHeight().verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp, Alignment.CenterVertically)) {
                            accessoryButtons()
                        }
                    }
                } else {
                    Column(panel, horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp)) {
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                            zoomButtons()
                        }
                        shutterButton()
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp, Alignment.CenterVertically)) {
                            accessoryButtons()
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
                            zoomButtons()
                        }
                        shutterButton()
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp, Alignment.CenterHorizontally)) {
                            accessoryButtons()
                        }
                    }
                } else {
                    Row(panel, verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp)) {
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally)) {
                            zoomButtons()
                        }
                        shutterButton()
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CAMERA_CONTROL_GAP_DP.dp, Alignment.CenterHorizontally)) {
                            accessoryButtons()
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
                torchEnabled = controller != null && active && streaming && !failed && hasFlash && !torchPending && !writing,
                onTorchChange = onTorchChange,
                saving = settingsSaving,
                error = settingsError,
                rotationDegrees = iconRotation,
                orientationEvents = orientationReading.events,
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

/** Modal settings remain upright relative to physical orientation on a locked display. */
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
    rotationDegrees: Int,
    orientationEvents: List<String>,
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
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            val available = (minOf(maxWidth, maxHeight, 380.dp) - 24.dp).coerceAtLeast(0.dp)
            Surface(
                modifier = Modifier.width(available).heightIn(max = available)
                    .rotate(rotationDegrees.toFloat()),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(stringResource(R.string.camera_x_settings), style = MaterialTheme.typography.titleLarge)
                    if (BuildConfig.ENABLE_STRESS_TOOLS && orientationEvents.isNotEmpty()) {
                        Text(
                            stringResource(R.string.camera_x_orientation_diagnostics) + "\n" +
                                orientationEvents.last(),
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
                    if (BuildConfig.ENABLE_STRESS_TOOLS && orientationEvents.size > 1) {
                        Text(orientationEvents.dropLast(1).asReversed().joinToString("\n"),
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

internal class BuiltInCaptureSession : ViewModel() {
    val shutter = BuiltInShutter()
}

private fun surfaceDegrees(rotation: Int): Int = when (rotation) {
    Surface.ROTATION_90 -> 90
    Surface.ROTATION_180 -> 180
    Surface.ROTATION_270 -> 270
    else -> 0
}

private data class CameraRotationReading(val degrees: Int, val events: List<String>)

private data class FocusMarker(val point: Offset, val state: Int)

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
            CameraController.TAP_TO_FOCUS_STARTED -> Color(0xFFFFD54F)
            CameraController.TAP_TO_FOCUS_FOCUSED -> Color(0xFF69F0AE)
            else -> Color(0xFFFF7070)
        }
        drawRect(Color.Black, topLeft, frameSize, style = Stroke(4.dp.toPx()))
        drawRect(color, topLeft, frameSize, style = Stroke(2.dp.toPx()))
        // Shape distinguishes the two results even when the colors are hard to see.
        val a = half * 0.30f
        when (marker.state) {
            CameraController.TAP_TO_FOCUS_FOCUSED -> {
                val left = point + Offset(-a, 0f)
                val middle = point + Offset(-a * 0.2f, a)
                val right = point + Offset(a, -a)
                drawLine(color, left, middle, strokeWidth = 2.dp.toPx())
                drawLine(color, middle, right, strokeWidth = 2.dp.toPx())
            }
            CameraController.TAP_TO_FOCUS_NOT_FOCUSED, CameraController.TAP_TO_FOCUS_FAILED -> {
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
    ratio: Float, selected: Boolean, rotationDegrees: Int, enabled: Boolean, onClick: () -> Unit,
) {
    val rotation by animateFloatAsState(rotationDegrees.toFloat(),
        animationSpec = tween(durationMillis = 180), label = "zoom orientation")
    FilledIconButton(
        onClick = onClick, enabled = enabled, shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (selected) Color(0xFF606060) else Color(0xFF303030),
            contentColor = Color.White,
            disabledContainerColor = Color(0xFF242424),
        ),
        modifier = Modifier.size(CAMERA_ZOOM_CONTROL_DP.dp),
    ) {
        Text(cameraZoomLabel(ratio), modifier = Modifier.rotate(rotation),
            style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
    }
}


/** The overlay owns only touches beginning on its button. The camera's normal gestures
 * remain available everywhere else. A single recognizer arbitrates tap vs drag.
 */
@Composable
private fun FloatingCameraShutter(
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
        Canvas(Modifier.fillMaxSize()) {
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
    description: String,
    glyph: CameraGlyph,
    rotationDegrees: Int,
    onClick: () -> Unit,
    enabled: Boolean = true,
    selected: Boolean = false,
    sizeDp: Float = CAMERA_CONTROL_SIZE_DP,
) {
    val animatedRotation by animateFloatAsState(
        targetValue = rotationDegrees.toFloat(),
        animationSpec = tween(durationMillis = 180),
        label = "camera icon orientation",
    )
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
        Canvas(Modifier.size(if (glyph == CameraGlyph.SHUTTER) 76.dp else 32.dp).rotate(animatedRotation)) {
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
