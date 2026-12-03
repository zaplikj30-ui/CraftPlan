package cz.craftplan.app

internal data class ProbeSize(val width: Int, val height: Int) {
    val area: Long get() = width.toLong() * height
    fun sameAspect(other: ProbeSize): Boolean = width.toLong() * other.height == other.width.toLong() * height
    override fun toString(): String = "${width}x$height"
}

internal data class Camera2ProbePlan(val jpeg: ProbeSize, val preview: ProbeSize, val inputs: List<ProbeSize>)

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
