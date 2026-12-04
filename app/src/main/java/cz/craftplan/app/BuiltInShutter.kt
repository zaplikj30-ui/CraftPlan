package cz.craftplan.app

import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

/** One exposure and at most one result per reserved output. Called on the main thread. */
internal class BuiltInShutter {
    private var state = State.READY
    val started get() = state != State.READY
    val writing get() = state == State.WRITING

    fun begin(): Boolean {
        if (state != State.READY) return false
        state = State.WRITING
        return true
    }

    fun complete(): Boolean {
        if (state != State.WRITING) return false
        state = State.CLOSED
        return true
    }

    fun interrupt() {
        state = State.CLOSED
    }

    private enum class State { READY, WRITING, CLOSED }
}

/** A destroyed Activity may still have a CameraX output callback pending in this process. */
internal object BuiltInCaptureWrites {
    private val leases = ConcurrentHashMap<PhotoId, Any>()

    fun claim(id: PhotoId): Closeable? {
        val token = Any()
        if (leases.putIfAbsent(id, token) != null) return null
        return Closeable { leases.remove(id, token) }
    }

    fun contains(id: PhotoId): Boolean = leases.containsKey(id)
}
