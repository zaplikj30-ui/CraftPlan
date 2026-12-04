package cz.craftplan.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.InputConfiguration
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.ImageWriter
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val PRIVATE_TRIAL_TAG = "CraftPlanPrivateZsl"
private const val MAX_JPEG_BYTES = 25 * 1024 * 1024
private const val ZOOM_TIMEOUT_MS = 1_200L

internal enum class PrivateTrialState { OPENING, WARMING, READY, CAPTURING, STALE, COMPLETE, CONTROL_COMPLETE, UNVERIFIED, UNAVAILABLE }
internal data class PrivateTrialUi(
    val state: PrivateTrialState, val bitmap: Bitmap? = null, val sensorDeltaMs: Long? = null,
    val gpuBitmap: Bitmap? = null, val diagnostic: String? = null,
    val previewGeometry: Camera2PreviewGeometry? = null,
)

/** Test builds only. Owns camera, session and buffers; no file, provider, editor or gallery integration. */
internal class Camera2PrivateTrial(
    private val context: Context,
    private val texture: SurfaceTexture,
    private val displayDegrees: Int,
    private val mode: Camera2ComparisonMode,
    private val integratedCamera: FastCameraTarget? = null,
    private val integratedClosed: () -> Unit = {},
    private val updateUi: (PrivateTrialUi) -> Unit,
) : AutoCloseable {
    private val thread = HandlerThread("CraftPlanPrivateZsl").apply { start() }
    private val worker = Handler(thread.looper)
    private val callbackExecutor = Executor { action ->
        // Only session callbacks use this executor. Closing the CameraDevice closes the session.
        worker.post(action)
    }
    private val closed = AtomicBoolean(false)
    @Volatile private var released = false
    private var openIssued = false
    private var unregisterAvailability: (() -> Unit)? = null
    private val notifiedClosed = AtomicBoolean(false)
    private var fileShot: FileShot? = null
    private val pendingFile = FastCameraCompletion<FileShot>()
    private var pendingStillPress: Long? = null
    private val stillFocusTimeout = Runnable { fail("ordinary_focus_or_exposure_timeout") }
    private var fixedFocus = false
    private data class FileShot(val target: File, val phoneDegrees: Int, val report: (Boolean) -> Unit)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var privateReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var writer: ImageWriter? = null
    private var plan: Camera2ProbePlan? = null
    private var input: ProbeSize? = null
    private var realtime = false
    private var supportsDeviceZsl = false
    private var supportsZoomRatio = false
    private var confirmedZoomRange: Range<Float>? = null
    private var zoomRequest: FastCameraZoomProof? = null
    private var pendingZoomReport: ((Boolean) -> Unit)? = null
    private var verifiedZoomGeneration = 0L
    private val physicalRoute = FastCameraPhysicalRoute()
    private data class ZoomCommand(val ratio: Float, val report: (Boolean) -> Unit)
    private val queuedZoom = AtomicReference<ZoomCommand?>(null)
    private val zoomTimeout = Runnable { declineZoom("timeout") }
    private var supportsContinuousAf = false
    private val modeLabel = if (integratedCamera == null) mode.name else "PRIVATE_NATIVE"
    private val inputFormat = if (mode == Camera2ComparisonMode.YUV) ImageFormat.YUV_420_888 else ImageFormat.PRIVATE
    private var sensorDegrees = 0
    private var jpegOrientation = 0
    private var warmed = false
    private var current: Shot? = null
    private val frames = PrivateTrialFrames<Image, TotalCaptureResult>(4, Image::close)
    private val startupTimeout = Runnable { fail("open_or_warm_timeout") }
    private val shotTimeout = Runnable { fail("jpeg_or_result_timeout") }

    private data class Shot(
        val pressNs: Long, val sourceNs: Long?, val submittedNs: Long, val af: Int?, val ae: Int?,
        var result: TotalCaptureResult? = null, var jpeg: PreviewJpeg? = null,
    )

    private data class PreviewJpeg(
        val bitmap: Bitmap?, val gpuBitmap: Bitmap?, val timestampNs: Long, val bytes: Int,
        val encoded: ByteArray? = null,
    )

    fun start() {
        worker.post {
            if (closed.get() || released) return@post
            worker.postDelayed(startupTimeout, 8_000)
            guard("open") { open() }
        }
    }

    fun capture() {
        val pressed = SystemClock.elapsedRealtimeNanos()
        worker.post {
            if (!closed.get() && !released && current == null) guard("submit") { submit(pressed) }
        }
    }

    fun captureTo(target: File, phoneDegrees: Int, report: (Boolean) -> Unit) {
        val pressed = SystemClock.elapsedRealtimeNanos()
        val shot = FileShot(target, phoneDegrees, report)
        if (!pendingFile.claim(shot)) {
            context.mainExecutor.execute { report(false) }
            return
        }
        if (!worker.post {
            if (closed.get() || released || !warmed || device == null || session == null ||
                jpegReader == null || current != null || fileShot != null || integratedCamera == null ||
                !zoomVerified()
            ) {
                finishFile(shot, false)
            } else {
                fileShot = shot
                guard("submit_file") { submit(pressed) }
            }
        }) finishFile(shot, false)
    }

    fun changeZoom(ratio: Float, report: (Boolean) -> Unit) {
        // A pinch can send updates before the worker reaches the previous one. Only the newest
        // queued value becomes a Camera2 request; the UI disregards superseded callbacks.
        val displaced = queuedZoom.getAndSet(ZoomCommand(ratio, report))
        if (displaced != null) reportZoom(displaced.report, false)
        else if (!worker.post { queuedZoom.getAndSet(null)?.let(::applyZoom) }) {
            queuedZoom.getAndSet(null)?.let { reportZoom(it.report, false) }
        }
    }

    private fun applyZoom(command: ZoomCommand) {
        val camera = device
        val active = session
        val preview = previewSurface
        val reader = privateReader
        if (closed.get() || released || !warmed || integratedCamera == null ||
            camera == null || active == null || preview == null || reader == null ||
            current != null || fileShot != null
        ) {
            reportZoom(command.report, false)
            return
        }
        finishZoom(false) // Superseded, never reuse the previous request's proof.
        val generation = (zoomRequest?.generation ?: 0L) + 1
        val request = FastCameraZoomProof(generation, command.ratio, SystemClock.elapsedRealtimeNanos())
        zoomRequest = request
        pendingZoomReport = command.report
        frames.clear()
        if (!fastCameraZoomSupported(request.ratio, confirmedZoomRange?.lower, confirmedZoomRange?.upper)) {
            declineZoom("unsupported")
            return
        }
        guard("set_zoom_repeating") {
            setRepeating(camera, active, preview, reader, request)
            worker.postDelayed(zoomTimeout, ZOOM_TIMEOUT_MS)
        }
    }

    private fun reportZoom(report: (Boolean) -> Unit, ok: Boolean) {
        context.mainExecutor.execute { report(ok && !closed.get() && !released) }
    }

    private fun zoomVerified(): Boolean = (zoomRequest?.generation ?: 0L) == verifiedZoomGeneration

    private fun finishZoom(ok: Boolean) {
        worker.removeCallbacks(zoomTimeout)
        val report = pendingZoomReport ?: return
        pendingZoomReport = null
        reportZoom(report, ok)
    }

    private fun declineZoom(reason: String) {
        Log.i(PRIVATE_TRIAL_TAG, "zoom mode=$modeLabel verified=false reason=$reason")
        // Keep capture blocked until a fresh request is verified or the UI closes this route.
        finishZoom(false)
    }

    private fun checkZoomReady(nowNs: Long) {
        val requested = zoomRequest ?: return
        if (pendingZoomReport != null &&
            frames.hasFreshPairAt(nowNs, MAX_COMPARISON_FRAME_AGE_NS, realtime, ::matchesPhysicalRoute)
        ) {
            verifiedZoomGeneration = requested.generation
            Log.i(PRIVATE_TRIAL_TAG, "zoom mode=$modeLabel verified=true ratio=${requested.ratio}")
            finishZoom(true)
        }
    }

    private fun matchesPhysicalRoute(sensorNs: Long, result: TotalCaptureResult): Boolean =
        integratedCamera == null || physicalRoute.matches(
            sensorNs, result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID),
        )

    private fun finishFile(shot: FileShot, ok: Boolean) {
        if (pendingFile.finish(shot)) context.mainExecutor.execute { shot.report(ok) }
    }

    private fun notifyIntegratedClosed() {
        if (integratedCamera != null && notifiedClosed.compareAndSet(false, true)) {
            context.mainExecutor.execute(integratedClosed)
        }
    }

    fun restorePreviewBufferSize() {
        worker.post {
            if (closed.get() || released) return@post
            val preview = plan?.preview ?: return@post
            guard("resize_preview") { texture.setDefaultBufferSize(preview.width, preview.height) }
        }
    }

    private fun ui(
        state: PrivateTrialState, bitmap: Bitmap? = null, sensorDeltaMs: Long? = null,
        gpuBitmap: Bitmap? = null, diagnostic: String? = null,
    ) {
        val geometry = plan?.let { Camera2PreviewGeometry(it.preview, sensorDegrees, displayDegrees) }
        context.mainExecutor.execute {
            if (!closed.get()) updateUi(PrivateTrialUi(state, bitmap, sensorDeltaMs, gpuBitmap, diagnostic, geometry))
        }
    }

    @SuppressLint("MissingPermission") // Check immediately before opening.
    private fun open() {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            fail("permission")
            return
        }
        val manager = checkNotNull(context.getSystemService(CameraManager::class.java))
        val cameras = manager.cameraIdList.map { it to manager.getCameraCharacteristics(it) }
        val selected = if (integratedCamera != null) cameras.firstOrNull { (id, c) ->
            id == integratedCamera.cameraId && c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } else {
            cameras.firstOrNull { (_, c) ->
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                    c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA,
                    ) == true
            } ?: cameras.firstOrNull { (_, c) -> c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        }
        val (id, info) = selected ?: return fail("no_rear")
        val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return fail("no_stream_map")
        val inputCandidates = if (mode != Camera2ComparisonMode.NORMAL) {
            val capability = if (mode == Camera2ComparisonMode.YUV)
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING
            else CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING
            val supported = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(capability) == true
            if (!supported || map.getValidOutputFormatsForInput(inputFormat)?.contains(ImageFormat.JPEG) != true) {
                return fail("no_reprocess_jpeg")
            }
            val outputSizes = map.getOutputSizes(inputFormat).orEmpty().toSet()
            map.getInputSizes(inputFormat).orEmpty().filter { it in outputSizes }.map { ProbeSize(it.width, it.height) }
        } else emptyList()
        val jpegOutputs = map.getOutputSizes(ImageFormat.JPEG).orEmpty().map { ProbeSize(it.width, it.height) }
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java).orEmpty().map { ProbeSize(it.width, it.height) }
        val p = if (integratedCamera != null) {
            val size = integratedCamera.nativeJpeg
            nativeFastCameraPlan(ProbeSize(size.width, size.height), jpegOutputs, previewSizes, inputCandidates)
                ?: return fail("no_exact_native_jpeg_private_preview")
        } else {
            camera2ProbePlan(ProbeSize(4000, 3000), jpegOutputs, previewSizes, mode.candidates(inputCandidates))
                ?: return fail("no_full_jpeg_or_preview")
        }
        if (mode != Camera2ComparisonMode.NORMAL && p.inputs.isEmpty()) return fail("no_test_input_size")
        supportsDeviceZsl = info.availableCaptureRequestKeys?.contains(CaptureRequest.CONTROL_ENABLE_ZSL) == true
        supportsZoomRatio = info.availableCaptureRequestKeys.contains(CaptureRequest.CONTROL_ZOOM_RATIO)
        if (supportsZoomRatio && info.availableCaptureResultKeys.contains(CaptureResult.CONTROL_ZOOM_RATIO)) {
            confirmedZoomRange = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        }
        fixedFocus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) == 0f
        supportsContinuousAf = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            ?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true
        plan = p
        realtime = info.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        sensorDegrees = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        jpegOrientation = (sensorDegrees - displayDegrees + 360) % 360
        if (integratedCamera != null && (!realtime || !p.preview.sameAspect(p.jpeg)))
            return fail("unverified_clock_or_preview_geometry")
        val callbacks = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed.get() || !worker.post {
                    if (closed.get() || released) camera.close()
                    else {
                        device = camera
                        guard("configure") { configure(camera, p) }
                    }
                }) camera.close()
            }

            override fun onClosed(camera: CameraDevice) = notifyIntegratedClosed()

            override fun onDisconnected(camera: CameraDevice) = lost(camera, "disconnected")
            override fun onError(camera: CameraDevice, error: Int) = lost(camera, "camera_error_$error")

            private fun lost(camera: CameraDevice, reason: String) {
                camera.close()
                worker.post { if (!closed.get() && !released) fail(reason) }
            }
        }
        fun openAvailable() {
            if (closed.get() || released) return
            openIssued = true
            try {
                manager.openCamera(id, context.mainExecutor, callbacks)
            } catch (e: Exception) {
                openIssued = false
                throw e
            }
        }
        if (integratedCamera == null) {
            openAvailable()
        } else {
            // Let the CameraX session unbind and release the selected physical route first.
            val availability = object : CameraManager.AvailabilityCallback() {
                override fun onCameraAvailable(cameraId: String) {
                    if (cameraId != id || unregisterAvailability == null) return
                    unregisterAvailability?.invoke()
                    unregisterAvailability = null
                    guard("open_available", ::openAvailable)
                }
            }
            unregisterAvailability = { manager.unregisterAvailabilityCallback(availability) }
            manager.registerAvailabilityCallback(callbackExecutor, availability)
        }
    }

    private fun configure(camera: CameraDevice, plan: Camera2ProbePlan) {
        texture.setDefaultBufferSize(plan.preview.width, plan.preview.height)
        val preview = Surface(texture).also { previewSurface = it }
        val jpeg = ImageReader.newInstance(plan.jpeg.width, plan.jpeg.height, ImageFormat.JPEG, 2).also {
            jpegReader = it
        }
        val candidates: List<ProbeSize?> = if (mode == Camera2ComparisonMode.NORMAL) listOf(null)
            else plan.inputs
        for (size in candidates) {
            // Match CameraX/CTS: let Android choose the PRIVATE buffer usage. No additional GPU usage.
            val reader = size?.let { ImageReader.newInstance(it.width, it.height, inputFormat, 6) }
            privateReader = reader
            val outputs = mutableListOf(OutputConfiguration(preview), OutputConfiguration(jpeg.surface))
            if (reader != null) outputs.add(OutputConfiguration(reader.surface))
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs,
                callbackExecutor, object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(ready: CameraCaptureSession) {
                        if (released || closed.get()) {
                            ready.close()
                            return
                        }
                        session = ready
                        guard("start_repeating") { startRepeating(camera, ready, preview, reader, jpeg) }
                    }

                    override fun onConfigureFailed(failed: CameraCaptureSession) {
                        failed.close()
                        if (!released && !closed.get()) fail("session_rejected")
                    }
                })
            if (size != null) config.inputConfiguration = InputConfiguration(size.width, size.height, inputFormat)
            val supported = try {
                camera.isSessionConfigurationSupported(config)
            } catch (_: IllegalArgumentException) {
                false
            } catch (_: UnsupportedOperationException) {
                // A normal session is attempted with advertised outputs even if the vendor lacks the query.
                size == null
            }
            Log.i(PRIVATE_TRIAL_TAG, "query mode=$modeLabel jpeg=${plan.jpeg} preview=${plan.preview} input=$size supported=$supported")
            if (!supported) {
                reader?.close()
                privateReader = null
                continue
            }
            input = size
            camera.createCaptureSession(config)
            return
        }
        fail("no_supported_combination")
    }

    private fun startRepeating(
        camera: CameraDevice, ready: CameraCaptureSession, preview: Surface, reader: ImageReader?, jpeg: ImageReader,
    ) {
        if (reader != null) {
            if (!ready.isReprocessable) return fail("session_not_reprocessable")
            writer = ImageWriter.newInstance(checkNotNull(ready.inputSurface), 1)
            reader.setOnImageAvailableListener({ images ->
                if (!closed.get() && !released) guard("input_reader") {
                    images.acquireNextImage()?.let { frame ->
                        frames.offerImage(frame.timestamp, frame, SystemClock.elapsedRealtimeNanos())
                        checkWarm()
                        checkZoomReady(SystemClock.elapsedRealtimeNanos())
                    }
                }
            }, worker)
        }
        jpeg.setOnImageAvailableListener({ images ->
            if (!closed.get() && !released) guard("jpeg_reader") {
                images.acquireNextImage()?.use { receivedJpeg(it) }
            }
        }, worker)
        setRepeating(camera, ready, preview, reader, null)
        Log.i(PRIVATE_TRIAL_TAG, "session mode=$modeLabel reprocessable=${ready.isReprocessable} jpeg=${plan?.jpeg} input=$input sensorRealtime=$realtime")
        ui(PrivateTrialState.WARMING)
    }

    private fun setRepeating(
        camera: CameraDevice, active: CameraCaptureSession, preview: Surface, reader: ImageReader?,
        zoom: FastCameraZoomProof?,
    ) {
        val generation = zoom?.generation ?: 0L
        val template = if (reader == null) CameraDevice.TEMPLATE_PREVIEW else CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG
        val repeating = camera.createCaptureRequest(template).apply {
            addTarget(preview)
            if (reader != null) addTarget(reader.surface)
            configureLightAndFocus(zoom?.ratio ?: 1f)
        }.build()
        active.setRepeatingRequest(repeating, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                val requested = zoomRequest
                if (closed.get() || released || s !== session ||
                    generation != (requested?.generation ?: 0L)
                ) return
                if (reader != null) {
                    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                    // Observe the active lens even if the device hasn't applied the requested ratio yet.
                    if (integratedCamera != null) {
                        physicalRoute.observe(ts, result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID))
                    }
                    if (requested != null && !requested.accepts(generation, ts, result.get(CaptureResult.CONTROL_ZOOM_RATIO))) return
                    val nowNs = SystemClock.elapsedRealtimeNanos()
                    frames.offerResult(ts, result, nowNs)
                    checkZoomReady(nowNs)
                    pendingStillPress?.let { press ->
                        if (ts >= press && zoomVerified() && matchesPhysicalRoute(ts, result) &&
                            focusReady(result) && exposureReady(result)
                        ) {
                            pendingStillPress = null
                            worker.removeCallbacks(stillFocusTimeout)
                            guard("submit_ordinary") { submit(press, forceOrdinary = true) }
                        }
                    }
                }
                checkWarm()
            }
        }, worker)
    }

    private fun CaptureRequest.Builder.configureLightAndFocus(zoomRatio: Float) {
        if (supportsContinuousAf) set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        if (integratedCamera != null && supportsZoomRatio) set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
    }

    private fun focusReady(result: TotalCaptureResult): Boolean {
        val af = result.get(CaptureResult.CONTROL_AF_STATE)
        return fixedFocus || af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
            af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
    }

    private fun exposureReady(result: TotalCaptureResult): Boolean {
        val ae = result.get(CaptureResult.CONTROL_AE_STATE)
        return ae == CaptureResult.CONTROL_AE_STATE_CONVERGED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
    }

    private fun checkWarm() {
        if (!warmed && (mode == Camera2ComparisonMode.NORMAL || frames.hasPair)) {
            warmed = true
            worker.removeCallbacks(startupTimeout)
            ui(PrivateTrialState.READY)
        }
    }

    private fun submit(pressNs: Long, forceOrdinary: Boolean = false) {
        val camera = device ?: return
        val active = session ?: return
        val target = jpegReader?.surface ?: return
        val integrated = fileShot
        val frame = if (mode == Camera2ComparisonMode.NORMAL || forceOrdinary) null
        else frames.takeAt(pressNs, MAX_COMPARISON_FRAME_AGE_NS, realtime) { ts, result ->
            integrated == null || (matchesPhysicalRoute(ts, result) && fastCameraFrameEligible(
                ts, pressNs, focusReady(result), exposureReady(result), realtime,
            ))
        }
        if (mode != Camera2ComparisonMode.NORMAL && frame == null && !forceOrdinary) {
            Log.i(PRIVATE_TRIAL_TAG, "capture mode=$modeLabel no_fresh_qualified_frame")
            if (integrated == null) {
                ui(PrivateTrialState.STALE, diagnostic = "no_fresh_matched_frame")
                return
            }
            // No reprocess was submitted. Wait for 3A after the press, then submit one ordinary still.
            pendingStillPress = pressNs
            ui(PrivateTrialState.CAPTURING)
            worker.postDelayed(stillFocusTimeout, 1400)
            return
        }
        val normal = frame == null
        var imageTransferred = false
        try {
            val builder = if (frame == null) camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                configureLightAndFocus(zoomRequest?.ratio ?: 1f)
                if (supportsDeviceZsl) set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
            } else camera.createReprocessCaptureRequest(frame.result)
            val request = builder.apply {
                addTarget(target)
                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
                val degrees = integrated?.let { (sensorDegrees - it.phoneDegrees + 360) % 360 }
                set(CaptureRequest.JPEG_ORIENTATION, degrees ?: jpegOrientation)
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            }.build()
            check(request.isReprocess == !normal)
            val shot = Shot(pressNs, frame?.timestampNs, SystemClock.elapsedRealtimeNanos(),
                frame?.result?.get(CaptureResult.CONTROL_AF_STATE), frame?.result?.get(CaptureResult.CONTROL_AE_STATE))
            current = shot
            ui(PrivateTrialState.CAPTURING)
            worker.postDelayed(shotTimeout, 4_000)
            if (frame != null) {
                checkNotNull(writer).queueInputImage(frame.image)
                imageTransferred = true
            }
            active.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    if (closed.get() || released || current !== shot) return
                    shot.result = result
                    guard("complete_still") { complete() }
                }

                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                    if (!closed.get() && !released && current === shot) fail("capture_failed_${failure.reason}")
                }
            }, worker)
        } finally {
            if (!imageTransferred) frame?.image?.close()
        }
    }

    private fun receivedJpeg(image: Image) {
        val shot = current ?: return
        if (shot.jpeg != null) return fail("duplicate_jpeg")
        val bytes = image.planes[0].buffer.remaining()
        val expected = checkNotNull(plan).jpeg
        if (bytes !in 1..MAX_JPEG_BYTES) return fail("jpeg_size_limit")
        val encoded = ByteArray(bytes)
        image.planes[0].buffer.get(encoded)
        if (fileShot != null) {
            // Read only the encoded dimensions here; the existing import validates the full JPEG.
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(encoded, 0, bytes, bounds)
            val correctSize = (bounds.outWidth == expected.width && bounds.outHeight == expected.height) ||
                (bounds.outWidth == expected.height && bounds.outHeight == expected.width)
            if (!correctSize || bounds.outMimeType != "image/jpeg") return fail("unexpected_file_jpeg")
            shot.jpeg = PreviewJpeg(null, null, image.timestamp, bytes, encoded)
            complete()
            return
        }
        fun decode(allocator: Int): Bitmap =
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(encoded))) { decoder, info, _ ->
                val w = info.size.width
                val h = info.size.height
                val fullSize = (w == expected.width && h == expected.height) ||
                    (w == expected.height && h == expected.width)
                if (!fullSize) throw IllegalArgumentException("Unexpected JPEG dimensions")
                val ratio = 1400f / maxOf(w, h)
                decoder.allocator = allocator
                decoder.setTargetSize((w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1))
            }
        val bitmap = decode(ImageDecoder.ALLOCATOR_SOFTWARE)
        val gpu = try {
            decode(ImageDecoder.ALLOCATOR_HARDWARE)
        } catch (_: Exception) {
            null
        }
        shot.jpeg = PreviewJpeg(bitmap, gpu, image.timestamp, bytes)
        complete()
    }

    private fun complete() {
        val shot = current ?: return
        val result = shot.result ?: return
        val jpeg = shot.jpeg ?: return
        worker.removeCallbacks(shotTimeout)
        current = null
        val resultTs = result.get(CaptureResult.SENSOR_TIMESTAMP)
        val proof = camera2ComparisonProof(shot.sourceNs, resultTs, jpeg.timestampNs,
            result.request.isReprocess, shot.pressNs, realtime)
        val deltaMs = proof.sensorDeltaNs?.div(1_000_000L)
        val diag = "mode=$modeLabel input=$input jpeg=${plan?.jpeg} prePress=${proof.prePress}" +
            " timestampMatch=${proof.matched} sensorMinusPressNs=${proof.sensorDeltaNs}" +
            " isReprocess=${result.request.isReprocess} af=${shot.af} ae=${shot.ae}" +
            " hwPreview=${jpeg.gpuBitmap != null} jpegBytes=${jpeg.bytes}" +
            " pressToSubmitNs=${shot.submittedNs - shot.pressNs} pressToPreviewNs=${SystemClock.elapsedRealtimeNanos() - shot.pressNs}"
        Log.i(PRIVATE_TRIAL_TAG, "capture $diag")
        val output = fileShot
        if (output != null) {
            if (!proof.matched || (shot.sourceNs != null && !proof.prePress)) return fail("unverified_file_timestamp")
            // Reprocess has already proved its source crop; verify the ordinary still's own reported ratio.
            if (shot.sourceNs == null && zoomRequest?.matchesRatio(result.get(CaptureResult.CONTROL_ZOOM_RATIO)) == false) {
                return fail("unverified_still_zoom")
            }
            val encoded = jpeg.encoded ?: return fail("missing_file_jpeg")
            writeFastCameraOutput(output.target, encoded)
            fileShot = null
            finishFile(output, true)
            return
        }
        val state = when {
            mode == Camera2ComparisonMode.NORMAL -> PrivateTrialState.CONTROL_COMPLETE
            proof.prePress -> PrivateTrialState.COMPLETE
            else -> PrivateTrialState.UNVERIFIED
        }
        ui(state, jpeg.bitmap, deltaMs, jpeg.gpuBitmap, diag)
    }

    private inline fun guard(stage: String, run: () -> Unit) {
        try {
            run()
        } catch (e: Exception) {
            fail("${stage}_${e.javaClass.simpleName}")
        }
    }

    private fun fail(reason: String) {
        Log.i(PRIVATE_TRIAL_TAG, "failure mode=$modeLabel reason=$reason")
        ui(PrivateTrialState.UNAVAILABLE, diagnostic = "mode=$modeLabel reason=$reason")
        release()
    }

    private fun release() {
        if (released) return
        released = true
        worker.removeCallbacksAndMessages(null)
        current = null
        pendingStillPress = null
        finishZoom(false)
        queuedZoom.getAndSet(null)?.let { reportZoom(it.report, false) }
        unregisterAvailability?.invoke()
        unregisterAvailability = null
        fileShot = null
        pendingFile.cancelPending()?.let { shot -> context.mainExecutor.execute { shot.report(false) } }
        // Never reuse a session after a queued image or pending callback fails.
        session?.close()
        device?.close()
        frames.clear()
        writer?.close()
        privateReader?.close()
        jpegReader?.close()
        previewSurface?.release()
        thread.quitSafely()
        if (!openIssued) notifyIntegratedClosed()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) worker.post(::release)
    }
}
