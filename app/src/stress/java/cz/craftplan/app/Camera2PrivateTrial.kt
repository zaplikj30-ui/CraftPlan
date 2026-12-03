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
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

private const val PRIVATE_TRIAL_TAG = "CraftPlanPrivateZsl"
private const val MAX_JPEG_BYTES = 25 * 1024 * 1024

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
    private val updateUi: (PrivateTrialUi) -> Unit,
) : AutoCloseable {
    private val thread = HandlerThread("CraftPlanPrivateZsl").apply { start() }
    private val worker = Handler(thread.looper)
    private val callbackExecutor = Executor { action ->
        // Only session callbacks use this executor. Closing the CameraDevice closes the session.
        worker.post(action)
    }
    private val closed = AtomicBoolean(false)
    private var released = false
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
    private var supportsContinuousAf = false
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

    private data class PreviewJpeg(val bitmap: Bitmap, val gpuBitmap: Bitmap?, val timestampNs: Long, val bytes: Int)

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
        val (id, info) = cameras.firstOrNull { (_, c) ->
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA,
                ) == true
        } ?: cameras.firstOrNull { (_, c) -> c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
            ?: return fail("no_rear")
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
        val p = camera2ProbePlan(
            ProbeSize(4000, 3000),
            map.getOutputSizes(ImageFormat.JPEG).orEmpty().map { ProbeSize(it.width, it.height) },
            map.getOutputSizes(SurfaceTexture::class.java).orEmpty().map { ProbeSize(it.width, it.height) },
            mode.candidates(inputCandidates),
        ) ?: return fail("no_full_jpeg_or_preview")
        if (mode != Camera2ComparisonMode.NORMAL && mode.candidates(p.inputs).isEmpty()) return fail("no_test_input_size")
        supportsDeviceZsl = info.availableCaptureRequestKeys?.contains(CaptureRequest.CONTROL_ENABLE_ZSL) == true
        supportsContinuousAf = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            ?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true
        plan = p
        realtime = info.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        sensorDegrees = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        jpegOrientation = (sensorDegrees - displayDegrees + 360) % 360
        manager.openCamera(id, context.mainExecutor, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed.get() || !worker.post {
                    if (closed.get() || released) camera.close()
                    else {
                        device = camera
                        guard("configure") { configure(camera, p) }
                    }
                }) camera.close()
            }

            override fun onDisconnected(camera: CameraDevice) = lost(camera, "disconnected")
            override fun onError(camera: CameraDevice, error: Int) = lost(camera, "camera_error_$error")

            private fun lost(camera: CameraDevice, reason: String) {
                camera.close()
                worker.post { if (!closed.get() && !released) fail(reason) }
            }
        })
    }

    private fun configure(camera: CameraDevice, plan: Camera2ProbePlan) {
        texture.setDefaultBufferSize(plan.preview.width, plan.preview.height)
        val preview = Surface(texture).also { previewSurface = it }
        val jpeg = ImageReader.newInstance(plan.jpeg.width, plan.jpeg.height, ImageFormat.JPEG, 2).also {
            jpegReader = it
        }
        val candidates: List<ProbeSize?> = if (mode == Camera2ComparisonMode.NORMAL) listOf(null)
            else mode.candidates(plan.inputs)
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
            Log.i(PRIVATE_TRIAL_TAG, "query mode=$mode jpeg=${plan.jpeg} preview=${plan.preview} input=$size supported=$supported")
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
                    }
                }
            }, worker)
        }
        jpeg.setOnImageAvailableListener({ images ->
            if (!closed.get() && !released) guard("jpeg_reader") {
                images.acquireNextImage()?.use { receivedJpeg(it) }
            }
        }, worker)
        val template = if (reader == null) CameraDevice.TEMPLATE_PREVIEW else CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG
        val repeating = camera.createCaptureRequest(template).apply {
            addTarget(preview)
            if (reader != null) addTarget(reader.surface)
            configureLightAndFocus()
        }.build()
        ready.setRepeatingRequest(repeating, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                if (closed.get() || released) return
                if (reader != null) {
                    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                    frames.offerResult(ts, result, SystemClock.elapsedRealtimeNanos())
                }
                checkWarm()
            }
        }, worker)
        Log.i(PRIVATE_TRIAL_TAG, "session mode=$mode reprocessable=${ready.isReprocessable} jpeg=${plan?.jpeg} input=$input sensorRealtime=$realtime")
        ui(PrivateTrialState.WARMING)
    }

    private fun CaptureRequest.Builder.configureLightAndFocus() {
        if (supportsContinuousAf) set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
    }

    private fun checkWarm() {
        if (!warmed && (mode == Camera2ComparisonMode.NORMAL || frames.hasPair)) {
            warmed = true
            worker.removeCallbacks(startupTimeout)
            ui(PrivateTrialState.READY)
        }
    }

    private fun submit(pressNs: Long) {
        val camera = device ?: return
        val active = session ?: return
        val target = jpegReader?.surface ?: return
        val normal = mode == Camera2ComparisonMode.NORMAL
        val frame = if (normal) null else frames.takeAt(pressNs, MAX_COMPARISON_FRAME_AGE_NS, realtime)
        if (!normal && frame == null) {
            Log.i(PRIVATE_TRIAL_TAG, "capture mode=$mode skipped=no_fresh_matched_frame")
            ui(PrivateTrialState.STALE, diagnostic = "no_fresh_matched_frame")
            return
        }
        var imageTransferred = false
        try {
            val builder = if (frame == null) camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                configureLightAndFocus()
                if (supportsDeviceZsl) set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
            } else camera.createReprocessCaptureRequest(frame.result)
            val request = builder.apply {
                addTarget(target)
                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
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
                    complete()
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
        val diag = "mode=$mode input=$input jpeg=${plan?.jpeg} prePress=${proof.prePress}" +
            " timestampMatch=${proof.matched} sensorMinusPressNs=${proof.sensorDeltaNs}" +
            " isReprocess=${result.request.isReprocess} af=${shot.af} ae=${shot.ae}" +
            " hwPreview=${jpeg.gpuBitmap != null} jpegBytes=${jpeg.bytes}" +
            " pressToSubmitNs=${shot.submittedNs - shot.pressNs} pressToPreviewNs=${SystemClock.elapsedRealtimeNanos() - shot.pressNs}"
        Log.i(PRIVATE_TRIAL_TAG, "capture $diag")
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
        Log.i(PRIVATE_TRIAL_TAG, "failure mode=$mode reason=$reason")
        ui(PrivateTrialState.UNAVAILABLE, diagnostic = "mode=$mode reason=$reason")
        release()
    }

    private fun release() {
        if (released) return
        released = true
        worker.removeCallbacksAndMessages(null)
        current = null
        // Never reuse a session after a queued image or pending callback fails.
        session?.close()
        device?.close()
        frames.clear()
        writer?.close()
        privateReader?.close()
        jpegReader?.close()
        previewSurface?.release()
        thread.quitSafely()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) worker.post(::release)
    }
}
