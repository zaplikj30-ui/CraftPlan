package cz.craftplan.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** Per open workspace, not per window. A Trash operation never waits for a
 * user to finish editing; an editor opening during a Trash write waits and
 * then reads the authoritative, potentially changed document catalog. */
internal class TrashEditorAccess {
    private val lock = Any()
    private val trashActive = MutableStateFlow(false)
    private var editors = 0

    suspend fun openEditor(): Permit {
        while (true) {
            synchronized(lock) {
                if (!trashActive.value) {
                    editors++
                    return Permit { synchronized(lock) { editors-- } }
                }
            }
            trashActive.first { !it }
        }
    }

    fun tryTrash(): Permit? = synchronized(lock) {
        if (editors != 0 || trashActive.value) null
        else {
            trashActive.value = true
            Permit { synchronized(lock) { trashActive.value = false } }
        }
    }

    internal class Permit(private var release: (() -> Unit)?) : AutoCloseable {
        override fun close() {
            val action = synchronized(this) { release.also { release = null } }
            action?.invoke()
        }
    }
}
