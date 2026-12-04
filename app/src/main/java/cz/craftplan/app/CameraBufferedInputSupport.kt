package cz.craftplan.app

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics


/** Gating only: never request a smaller JPEG or force a physical camera. */
internal fun supportsBufferedJpegInput(
    logical: CameraCharacteristics,
    physicalCharacteristics: (String) -> CameraCharacteristics,
): Boolean {
    val logicalMap = logical.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return false
    if (logicalMap.getValidOutputFormatsForInput(ImageFormat.PRIVATE)?.contains(ImageFormat.JPEG) != true) {
        return false
    }
    val physicalIds = logical.physicalCameraIds
    if (physicalIds.isEmpty()) return !logicalMap.getInputSizes(ImageFormat.PRIVATE).isNullOrEmpty()
    val inputSizes = physicalIds.map { id ->
        val physical = physicalCharacteristics(id)
        if (physical.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING) != true
        ) return false
        val map = physical.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return false
        if (map.getValidOutputFormatsForInput(ImageFormat.PRIVATE)?.contains(ImageFormat.JPEG) != true) {
            return false
        }
        map.getInputSizes(ImageFormat.PRIVATE)?.toSet().orEmpty()
    }
    return hasCommonBufferedInputSize(inputSizes)
}

/** A logical camera may report support even though its physical cameras share no valid input size. */
internal fun <T> hasCommonBufferedInputSize(inputSizes: List<Set<T>>): Boolean =
    inputSizes.firstOrNull()?.any { size -> inputSizes.all { size in it } } == true
