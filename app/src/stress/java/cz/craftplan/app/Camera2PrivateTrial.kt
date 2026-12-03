package cz.craftplan.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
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
private const val MAX_FRAME_AGE_NS = 150_000_000L
private const val MAX_JPEG_BYTES = 25 * 1024 * 1024

internal enum class PrivateTrialState { OPENING, WARMING, READY, CAPTURING, STALE, COMPLETE, UNVERIFIED, UNAVAILABLE }
internal data class PrivateTrialUi(val state: PrivateTrialState, val bitmap: Bitmap? = null, val sensorDeltaMs: Long? = null)

/** Test builds only. Owns camera, session and buffers; no file, provider, editor or gallery integration. */
internal class Camera2PrivateTrial(
    private val context: Context,
    private val texture: SurfaceTexture,
    private val displayDegrees: Int,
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
    private var jpegOrientation = 0
    private var warmed = false
    private var current: Shot? = null
    private val frames = PrivateTrialFrames<Image, TotalCaptureResult>(4, Image::close)
    private val startupTimeout = Runnable { fail("open_or_warm_timeout") }
    private val shotTimeout = Runnable { fail("jpeg_or_result_timeout") }

    private data class Shot(
        val pressNs: Long, val sourceNs: Long, val submittedNs: Long, val af: Int?, val ae: Int?,
        var result: TotalCaptureResult? = null, var jpeg: PreviewJpeg? = null,
    )

    private data class PreviewJpeg(val bitmap: Bitmap, val timestampNs: Long, val bytes: Int)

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

    private fun ui(state: PrivateTrialState, bitmap: Bitmap? = null, sensorDeltaMs: Long? = null) {
        context.mainExecutor.execute { if (!closed.get()) updateUi(PrivateTrialUi(state, bitmap, sensorDeltaMs)) }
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
        val format = ImageFormat.PRIVATE
        val hasPrivate = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING) == true
        if (!hasPrivate || map.getValidOutputFormatsForInput(format)?.contains(ImageFormat.JPEG) != true) {
            return fail("no_private_jpeg")
        }
        val outputSizes = map.getOutputSizes(format).orEmpty().toSet()
        val p = camera2ProbePlan(
            ProbeSize(4000, 3000),
            map.getOutputSizes(ImageFormat.JPEG).orEmpty().map { ProbeSize(it.width, it.height) },
            map.getOutputSizes(SurfaceTexture::class.java).orEmpty().map { ProbeSize(it.width, it.height) },
            map.getInputSizes(format).orEmpty().filter { it in outputSizes }.map { ProbeSize(it.width, it.height) },
        ) ?: return fail("no_full_jpeg_or_preview")
        if (p.inputs.isEmpty()) return fail("no_full_private_input")
        plan = p
        realtime = info.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        jpegOrientation = ((info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) - displayDegrees + 360) % 360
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
        // Try only advertised full-size streams, with the same usage as the previous query.
        for (size in plan.inputs) {
            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.PRIVATE, 6,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).also { privateReader = it }
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(preview), OutputConfiguration(jpeg.surface), OutputConfiguration(reader.surface)),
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
            config.inputConfiguration = InputConfiguration(size.width, size.height, ImageFormat.PRIVATE)
            val supported = try {
                camera.isSessionConfigurationSupported(config)
            } catch (_: IllegalArgumentException) {
                false
            } catch (_: UnsupportedOperationException) {
                false
            }
            Log.i(PRIVATE_TRIAL_TAG, "query jpeg=${plan.jpeg} preview=${plan.preview} input=$size supported=$supported")
            if (!supported) {
                reader.close()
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
        camera: CameraDevice, ready: CameraCaptureSession, preview: Surface, reader: ImageReader, jpeg: ImageReader,
    ) {
        if (!ready.isReprocessable) return fail("session_not_reprocessable")
        writer = ImageWriter.newInstance(checkNotNull(ready.inputSurface), 1)
        reader.setOnImageAvailableListener({ images ->
            if (!closed.get() && !released) guard("private_reader") {
                images.acquireNextImage()?.let { frame ->
                    frames.offerImage(frame.timestamp, frame, SystemClock.elapsedRealtimeNanos())
                    checkWarm()
                }
            }
        }, worker)
        jpeg.setOnImageAvailableListener({ images ->
            if (!closed.get() && !released) guard("jpeg_reader") {
                images.acquireNextImage()?.use { receivedJpeg(it) }
            }
        }, worker)
        val repeating = camera.createCaptureRequest(CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG).apply {
            addTarget(preview)
            addTarget(reader.surface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        }.build()
        ready.setRepeatingRequest(repeating, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                if (closed.get() || released) return
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                frames.offerResult(ts, result, SystemClock.elapsedRealtimeNanos())
                checkWarm()
            }
        }, worker)
        Log.i(PRIVATE_TRIAL_TAG, "session reprocessable=true jpeg=${plan?.jpeg} input=$input sensorRealtime=$realtime")
        ui(PrivateTrialState.WARMING)
    }

    private fun checkWarm() {
        if (!warmed && frames.hasPair) {
            warmed = true
            worker.removeCallbacks(startupTimeout)
            ui(PrivateTrialState.READY)
        }
    }

    private fun submit(pressNs: Long) {
        val camera = device ?: return
        val active = session ?: return
        val writer = writer ?: return
        val target = jpegReader?.surface ?: return
        val frame = frames.takeAt(pressNs, MAX_FRAME_AGE_NS, realtime)
        if (frame == null) {
            Log.i(PRIVATE_TRIAL_TAG, "capture skipped=no_fresh_matched_frame")
            ui(PrivateTrialState.STALE)
            return
        }
        var imageTransferred = false
        try {
            val request = camera.createReprocessCaptureRequest(frame.result).apply {
                addTarget(target)
                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            }.build()
            check(request.isReprocess)
            val shot = Shot(pressNs, frame.timestampNs, SystemClock.elapsedRealtimeNanos(),
                frame.result.get(CaptureResult.CONTROL_AF_STATE), frame.result.get(CaptureResult.CONTROL_AE_STATE))
            current = shot
            ui(PrivateTrialState.CAPTURING)
            worker.postDelayed(shotTimeout, 4_000)
            writer.queueInputImage(frame.image)
            imageTransferred = true
            active.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    if (closed.get() || released || current !== shot) return
                    shot.result = result
                    complete()
                }

                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                    if (!closed.get() && !released && current === shot) fail("reprocess_failed_${failure.reason}")
                }
            }, worker)
        } finally {
            if (!imageTransferred) frame.image.close()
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
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(encoded))) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val fullSize = (w == expected.width && h == expected.height) ||
                (w == expected.height && h == expected.width)
            if (!fullSize) throw IllegalArgumentException("Unexpected JPEG dimensions")
            val ratio = 1400f / maxOf(w, h)
            decoder.setTargetSize((w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1))
        }
        shot.jpeg = PreviewJpeg(bitmap, image.timestamp, bytes)
        complete()
    }

    private fun complete() {
        val shot = current ?: return
        val result = shot.result ?: return
        val jpeg = shot.jpeg ?: return
        worker.removeCallbacks(shotTimeout)
        current = null
        val resultTs = result.get(CaptureResult.SENSOR_TIMESTAMP)
        val timestampsMatch = resultTs == shot.sourceNs && jpeg.timestampNs == shot.sourceNs
        val delta = if (realtime) shot.sourceNs - shot.pressNs else null
        val verified = result.request.isReprocess && timestampsMatch && delta != null && delta in -MAX_FRAME_AGE_NS..0
        Log.i(PRIVATE_TRIAL_TAG, "capture verified=$verified isReprocess=${result.request.isReprocess}" +
            " resultMatches=${resultTs == shot.sourceNs} jpegMatches=${jpeg.timestampNs == shot.sourceNs}" +
            " sensorMinusPressNs=$delta af=${shot.af} ae=${shot.ae} jpeg=${plan?.jpeg} jpegBytes=${jpeg.bytes}" +
            " pressToSubmitNs=${shot.submittedNs - shot.pressNs} pressToPreviewNs=${SystemClock.elapsedRealtimeNanos() - shot.pressNs}")
        ui(if (verified) PrivateTrialState.COMPLETE else PrivateTrialState.UNVERIFIED, jpeg.bitmap, delta?.div(1_000_000L))
    }

    private inline fun guard(stage: String, run: () -> Unit) {
        try {
            run()
        } catch (e: Exception) {
            fail("${stage}_${e.javaClass.simpleName}")
        }
    }

    private fun fail(reason: String) {
        Log.i(PRIVATE_TRIAL_TAG, "failure reason=$reason")
        ui(PrivateTrialState.UNAVAILABLE)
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
