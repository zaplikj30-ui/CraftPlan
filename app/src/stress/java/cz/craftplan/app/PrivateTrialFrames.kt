package cz.craftplan.app

/** Small worker-thread buffer. Only an exact sensor-timestamp match transfers an image to the writer. */
internal class PrivateTrialFrames<I, R>(private val limit: Int, private val dispose: (I) -> Unit) {
    private data class Received<T>(val value: T, val atNs: Long)
    internal data class Frame<I, R>(val timestampNs: Long, val image: I, val result: R)

    private val images = linkedMapOf<Long, Received<I>>()
    private val results = linkedMapOf<Long, Received<R>>()

    init { require(limit > 0) }

    val hasPair: Boolean get() = images.keys.any(results::containsKey)

    fun offerImage(timestampNs: Long, image: I, nowNs: Long) {
        if (timestampNs <= 0) {
            dispose(image)
            return
        }
        images.put(timestampNs, Received(image, nowNs))?.let { dispose(it.value) }
        while (images.size > limit) {
            val first = images.keys.first()
            images.remove(first)?.let { dispose(it.value) }
            results.remove(first)
        }
    }

    fun offerResult(timestampNs: Long, result: R, nowNs: Long) {
        if (timestampNs <= 0) return
        results[timestampNs] = Received(result, nowNs)
        while (results.size > limit + 2) results.remove(results.keys.first())
    }

    fun takeAt(
        pressNs: Long, maxAgeNs: Long, realtime: Boolean, eligible: (Long, R) -> Boolean = { _, _ -> true },
    ): Frame<I, R>? {
        val sensorNs = eligibleAt(pressNs, maxAgeNs, realtime, eligible).maxOrNull() ?: return null
        return Frame(sensorNs, images.remove(sensorNs)!!.value, results.remove(sensorNs)!!.value)
    }

    fun hasFreshPairAt(
        nowNs: Long, maxAgeNs: Long, realtime: Boolean, eligible: (Long, R) -> Boolean = { _, _ -> true },
    ): Boolean = eligibleAt(nowNs, maxAgeNs, realtime, eligible).any()

    private fun eligibleAt(
        nowNs: Long, maxAgeNs: Long, realtime: Boolean, eligible: (Long, R) -> Boolean,
    ): Sequence<Long> = images.keys.asSequence().filter { timestamp ->
        val image = images.getValue(timestamp)
        val result = results[timestamp] ?: return@filter false
        val pairedAtNs = maxOf(image.atNs, result.atNs)
        pairedAtNs in (nowNs - maxAgeNs)..nowNs &&
            (!realtime || timestamp in (nowNs - maxAgeNs)..nowNs) && eligible(timestamp, result.value)
    }

    fun clear() {
        images.values.forEach { dispose(it.value) }
        images.clear()
        results.clear()
    }
}
