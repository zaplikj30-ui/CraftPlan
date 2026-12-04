package cz.craftplan.app

import android.graphics.Bitmap
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Private presentation cache, never an authoritative source. At most one photo is decoded at a time. */
internal class OrganizationThumbnails(private val decode: suspend (PhotoId) -> Bitmap?) {
    private val cache = object : LruCache<PhotoId, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: PhotoId, value: Bitmap): Int = value.allocationByteCount
    }
    private val lock = Mutex()

    suspend fun get(id: PhotoId): Bitmap? = withContext(Dispatchers.IO) {
        lock.withLock {
            cache.get(id)?.let { return@withLock it }
            val decoded = try {
                decode(id)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null // The tile retains its photo action and falls back to an icon.
            }
            ensureActive()
            decoded?.also { cache.put(id, it) }
        }
    }
}
