package cz.craftplan.app

internal data class ProbeSize(val width: Int, val height: Int) {
    val area: Long get() = width.toLong() * height
    fun sameAspect(other: ProbeSize): Boolean = width.toLong() * other.height == other.width.toLong() * height
    override fun toString(): String = "${width}x$height"
}

internal data class Camera2ProbePlan(val jpeg: ProbeSize, val preview: ProbeSize, val inputs: List<ProbeSize>)

internal data class FastCameraTarget(val cameraId: String, val nativeJpeg: FastCameraSize)

/** Only attempt an advertised, full-size PRIVATE input and JPEG output at the normal camera size. */
internal fun nativeFastCameraPlan(
    currentJpeg: ProbeSize, jpegOutputs: List<ProbeSize>, previews: List<ProbeSize>, privateSizes: List<ProbeSize>,
): Camera2ProbePlan? {
    val size = nativeFastCameraSize(currentJpeg.width, currentJpeg.height) ?: return null
    val landscape = ProbeSize(size.width, size.height)
    val portrait = ProbeSize(size.height, size.width)
    val jpeg = listOf(landscape, portrait).firstOrNull { it in jpegOutputs && it in privateSizes }
        ?: return null
    val sameAspect = previews.filter { it.sameAspect(jpeg) }
    return camera2ProbePlan(jpeg, jpegOutputs, sameAspect, listOf(jpeg))
}

internal fun camera2ProbePlan(
    currentJpeg: ProbeSize, jpegOutputs: List<ProbeSize>, previews: List<ProbeSize>, inputs: List<ProbeSize>,
): Camera2ProbePlan? {
    if (currentJpeg.width <= 0 || currentJpeg.height <= 0 || currentJpeg !in jpegOutputs) return null
    val cappedPreviews = previews.filter { it.width in 1..1920 && it.height in 1..1080 }
    val preview = cappedPreviews.filter { it.sameAspect(currentJpeg) }.maxByOrNull { it.area }
        ?: cappedPreviews.maxByOrNull { it.area } ?: return null
    val candidates = inputs.asSequence().filter {
        it.width >= currentJpeg.width && it.height >= currentJpeg.height && it.sameAspect(currentJpeg)
    }.distinct().sortedBy { it.area }.take(2).toList()
    return Camera2ProbePlan(currentJpeg, preview, candidates)
}
