package cz.craftplan.app

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class OrganizationCopyWork(val intent: OrganizationPhotoCopyIntent, val receipt: PhotoCopyReceipt?)

internal interface OrganizationPhotoCopies {
    suspend fun pin(id: UUID, expected: Map<PhotoId, String?>, destination: String): OrganizationPhotoCopyIntent
    suspend fun lookup(id: UUID): OrganizationCopyWork?
    suspend fun pending(): List<OrganizationPhotoCopyIntent>
    suspend fun reserve(intent: OrganizationPhotoCopyIntent)
    suspend fun resume(operationId: UUID): PhotoCopyReceipt
    suspend fun cancel(operationId: UUID): PhotoCopyCancellation
}

/** Persist only the active ID, before any reservation/media writes. The Room
 * journal is authoritative; this ID lets us show a committed result again
 * after process death or a lost response, until the user acknowledges it. */
internal interface OrganizationCopyCheckpoint {
    fun read(): UUID?
    fun write(id: UUID?)
}

internal class OrganizationCopySession(
    private val store: OrganizationPhotoCopies,
    private val checkpoint: OrganizationCopyCheckpoint,
    private val verifySources: suspend (Map<PhotoId, String?>) -> Unit,
) {
    private val lock = Mutex()

    suspend fun current(): OrganizationCopyWork? = lock.withLock { currentLocked() }

    private suspend fun currentLocked(): OrganizationCopyWork? {
        val tracked = checkpoint.read()
        if (tracked != null) {
            store.lookup(tracked)?.let { work ->
                // Re-establish the database barrier even if the previous
                // process stopped between commit and confirmation.
                return if (work.receipt == null) work else work.copy(receipt = store.resume(tracked))
            }
            // No reservation was published (or cancellation already finished).
            checkpoint.write(null)
        }
        return store.pending().firstOrNull()?.let { OrganizationCopyWork(it, null) }
    }

    suspend fun start(expected: Map<PhotoId, String?>, destination: String) = lock.withLock {
        require(expected.size in 1..ORGANIZATION_COPY_MAX_SOURCES)
        if (currentLocked() != null) throw PhotoCopyConflict()
        verifySources(expected)
        val intent = store.pin(UUID.randomUUID(), expected, destination)
        checkpoint.write(intent.operationId)
        store.reserve(intent)
        store.resume(intent.operationId)
        Unit
    }

    suspend fun retry(id: UUID) = lock.withLock {
        val work = requireCurrent(id)
        if (work.receipt != null) return@withLock
        val intent = work.intent
        verifySources(intent.sources.associate { PhotoId(it.head.documentId) to it.placement })
        checkpoint.write(intent.operationId)
        store.resume(intent.operationId)
        Unit
    }

    suspend fun cancel(id: UUID): Unit = lock.withLock {
        if (requireCurrent(id).receipt != null) return@withLock
        // The serialized writer wins over this earlier read; if it published
        // in between, keep the checkpoint so the existing receipt stays visible.
        if (store.cancel(id) != PhotoCopyCancellation.ALREADY_PUBLISHED && checkpoint.read() == id) {
            checkpoint.write(null)
        }
    }

    suspend fun acknowledge(id: UUID): Unit = lock.withLock {
        if (requireCurrent(id).receipt == null) throw PhotoCopyConflict()
        if (checkpoint.read() == id) checkpoint.write(null)
    }

    private suspend fun requireCurrent(id: UUID): OrganizationCopyWork =
        currentLocked()?.takeIf { it.intent.operationId == id } ?: throw PhotoCopyConflict()
}

internal class PhotoCopyCheckpointUnavailable : IOException("Copy confirmation could not be persisted")
