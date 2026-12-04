package cz.craftplan.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.InputConfiguration
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal enum class Camera2ProbeAnswer { SUPPORTED, REJECTED, INVALID_CONFIGURATION, QUERY_UNAVAILABLE, CAMERA_UNAVAILABLE }

internal data class Camera2ProbeReport(
    val jpeg: ProbeSize = ProbeSize(4000, 3000),
    val preview: ProbeSize? = null,
    val baseline: Camera2ProbeAnswer? = null,
    val privateResults: Map<ProbeSize, Camera2ProbeAnswer> = emptyMap(),
    val reason: String? = null,
    val deviceZslKey: Boolean? = null,
    val stillTemplateZsl: Boolean? = null,
) {
    fun logLine(): String = "jpeg=$jpeg preview=$preview baseline=$baseline reason=$reason private=" +
        privateResults.entries.joinToString(",") { "${it.key}:${it.value}" } +
        " deviceZslKey=$deviceZslKey stillTemplateZsl=$stillTemplateZsl"
}

private val camera2ProbeLock = Mutex()

/** Diagnostic only: issue configuration queries, never create a session or request/receive pixels. */
internal suspend fun probeCamera2Support(context: Context): Camera2ProbeReport = withContext(Dispatchers.IO) {
    camera2ProbeLock.withLock {
        try {
            withTimeoutOrNull(5_000) { runCamera2Query(context) }
                ?: Camera2ProbeReport(reason = "TIMEOUT")
        } catch (_: CameraAccessException) {
            Camera2ProbeReport(reason = "CAMERA_UNAVAILABLE")
        } catch (_: SecurityException) {
            Camera2ProbeReport(reason = "PERMISSION")
        } catch (_: IllegalArgumentException) {
            Camera2ProbeReport(reason = "INVALID_METADATA")
        } catch (_: UnsupportedOperationException) {
            Camera2ProbeReport(reason = "QUERY_UNAVAILABLE")
        } catch (_: IllegalStateException) {
            Camera2ProbeReport(reason = "CAMERA_UNAVAILABLE")
        }
    }
}

private suspend fun runCamera2Query(context: Context): Camera2ProbeReport {
    val noResult = Camera2ProbeReport()
    val manager = context.getSystemService(CameraManager::class.java)
        ?: return noResult.copy(reason = "CAMERA_UNAVAILABLE")
    val (id, characteristics) = manager.cameraIdList.asSequence()
        .map { it to manager.getCameraCharacteristics(it) }
        .firstOrNull { (_, data) ->
            data.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                data.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA,
                ) == true
        } ?: return noResult.copy(reason = "NO_LOGICAL_REAR")
    val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ?: return noResult.copy(reason = "NO_STREAM_MAP")
    val format = ImageFormat.PRIVATE
    val hasPrivateJpeg = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING) == true &&
        map.getValidOutputFormatsForInput(format)?.contains(ImageFormat.JPEG) == true
    val inputs = if (hasPrivateJpeg) {
        val privateOutputs = map.getOutputSizes(format).orEmpty().toSet()
        map.getInputSizes(format).orEmpty().filter { it in privateOutputs }
            .map { ProbeSize(it.width, it.height) }
    } else emptyList()
    val plan = camera2ProbePlan(noResult.jpeg,
        map.getOutputSizes(ImageFormat.JPEG).orEmpty().map { ProbeSize(it.width, it.height) },
        map.getOutputSizes(SurfaceTexture::class.java).orEmpty().map { ProbeSize(it.width, it.height) }, inputs,
    ) ?: return noResult.copy(reason = "NO_EXACT_JPEG_OR_PREVIEW")

    val device = openProbeCamera(context, manager, id)
        ?: return noResult.copy(preview = plan.preview, reason = "CAMERA_NOT_OPENED")
    return device.use {
        currentCoroutineContext().ensureActive()
        val zslKey = characteristics.availableCaptureRequestKeys?.contains(CaptureRequest.CONTROL_ENABLE_ZSL) == true
        val defaultZsl = if (zslKey) runCatching {
            device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).get(CaptureRequest.CONTROL_ENABLE_ZSL)
        }.getOrNull() else null
        val baseline = queryCamera2Combination(device, plan, input = null)
        val results = linkedMapOf<ProbeSize, Camera2ProbeAnswer>()
        if (baseline == Camera2ProbeAnswer.SUPPORTED) {
            for (input in plan.inputs) {
                currentCoroutineContext().ensureActive()
                results[input] = queryCamera2Combination(device, plan, input)
            }
        }
        noResult.copy(preview = plan.preview, baseline = baseline, privateResults = results,
            deviceZslKey = zslKey, stillTemplateZsl = defaultZsl)
    }
}

@SuppressLint("MissingPermission") // Permission is checked immediately before using the public API.
private suspend fun openProbeCamera(context: Context, manager: CameraManager, id: String): CameraDevice? =
    suspendCancellableCoroutine { continuation ->
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        manager.openCamera(id, context.mainExecutor, object : CameraDevice.StateCallback() {
            private var delivered = false // Serialized by mainExecutor.

            override fun onOpened(camera: CameraDevice) {
                delivered = true
                continuation.resume(camera) { _, undelivered, _ -> undelivered.close() }
            }

            private fun lost(camera: CameraDevice) {
                camera.close()
                if (!delivered) {
                    delivered = true
                    continuation.resume(null)
                }
            }

            override fun onDisconnected(camera: CameraDevice) = lost(camera)
            override fun onError(camera: CameraDevice, error: Int) = lost(camera)
        })
    }

private fun queryCamera2Combination(
    device: CameraDevice, plan: Camera2ProbePlan, input: ProbeSize?,
): Camera2ProbeAnswer = try {
    // Real output surfaces for the legacy query path; no streams are started on them.
    val texture = SurfaceTexture(false)
    try {
        texture.setDefaultBufferSize(plan.preview.width, plan.preview.height)
        val preview = Surface(texture)
        try {
            ImageReader.newInstance(plan.jpeg.width, plan.jpeg.height, ImageFormat.JPEG, 1).use { jpeg ->
                val outputs = listOf(OutputConfiguration(preview), OutputConfiguration(jpeg.surface))
                if (input == null) {
                    askCamera2(device, outputs, inputConfiguration = null)
                } else {
                    ImageReader.newInstance(input.width, input.height, ImageFormat.PRIVATE, 1,
                        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).use { buffered ->
                        askCamera2(device, outputs + OutputConfiguration(buffered.surface),
                            InputConfiguration(input.width, input.height, ImageFormat.PRIVATE))
                    }
                }
            }
        } finally {
            preview.release()
        }
    } finally {
        texture.release()
    }
} catch (_: UnsupportedOperationException) {
    Camera2ProbeAnswer.QUERY_UNAVAILABLE
} catch (_: IllegalArgumentException) {
    Camera2ProbeAnswer.INVALID_CONFIGURATION
} catch (_: CameraAccessException) {
    Camera2ProbeAnswer.CAMERA_UNAVAILABLE
} catch (_: IllegalStateException) {
    Camera2ProbeAnswer.CAMERA_UNAVAILABLE
}

private fun askCamera2(
    device: CameraDevice, outputs: List<OutputConfiguration>, inputConfiguration: InputConfiguration?,
): Camera2ProbeAnswer {
    val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, { it.run() },
        object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) = session.close()
            override fun onConfigureFailed(session: CameraCaptureSession) = session.close()
        })
    if (inputConfiguration != null) config.inputConfiguration = inputConfiguration
    return if (device.isSessionConfigurationSupported(config)) Camera2ProbeAnswer.SUPPORTED
    else Camera2ProbeAnswer.REJECTED
}
