package cz.craftplan.app

/** Owned by one editor View and accessed only on its drawing thread. */
internal class MsdfMeshCache<T>(
    private val byteLimit: Int = 8 * 1024 * 1024,
    private val creationsPerFrame: Int = 24,
) {
    private data class Entry<T>(val value: T, val bytes: Int, var frame: Long)

    private var entries: LinkedHashMap<String, Entry<T>>? = null
    private var frame = 0L
    private var creations = 0

    val size: Int get() = entries?.size ?: 0
    var bytes = 0
        private set
    private var frameBudgetReached = false
    private var deferredWeight = Int.MAX_VALUE

    val needsAnotherFrame: Boolean
        get() {
            if (frameBudgetReached) return true
            if (deferredWeight == Int.MAX_VALUE) return false
            var available = byteLimit - bytes
            // Wait until drawing is complete. A later cache hit can make an
            // entry hot again and must cancel a speculative cooldown retry.
            for (entry in entries?.values.orEmpty()) {
                if (available >= deferredWeight || entry.frame == frame) break
                available += entry.bytes
            }
            return available >= deferredWeight
        }

    fun beginFrame() {
        frame++
        creations = 0
        frameBudgetReached = false
        deferredWeight = Int.MAX_VALUE
    }

    operator fun get(key: String): T? = entries?.get(key)?.let {
        it.frame = frame
        it.value
    }

    fun getOrCreate(key: String, weight: Int, create: () -> T?): T? {
        get(key)?.let { return it }
        if (weight !in 1..byteLimit) return null

        val required = weight - (byteLimit - bytes)
        if (required > 0) {
            var available = 0
            var availableAfterCooldown = 0
            for (entry in entries?.values.orEmpty()) {
                if (entry.frame == frame) break
                availableAfterCooldown += entry.bytes
                if (entry.frame < frame - 1) available += entry.bytes
                if (available >= required) break
            }
            if (available < required) {
                // A stable working set larger than the budget keeps its hot entries
                // and draws overflow via Canvas without requesting endless redraws.
                if (availableAfterCooldown >= required) deferredWeight = minOf(deferredWeight, weight)
                return null
            }
        }
        if (creations >= creationsPerFrame) {
            frameBudgetReached = true
            return null
        }
        creations++
        val value = create() ?: return null

        val cache = entries ?: LinkedHashMap<String, Entry<T>>(16, .75f, true).also { entries = it }
        val iterator = cache.values.iterator()
        while (weight > byteLimit - bytes) {
            bytes -= iterator.next().bytes
            iterator.remove()
        }
        cache[key] = Entry(value, weight, frame)
        bytes += weight
        return value
    }

    fun clear() {
        entries = null
        bytes = 0
        creations = 0
        frameBudgetReached = false
        deferredWeight = Int.MAX_VALUE
    }
}
