package cz.craftplan.app

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class OrganizationCopySessionTest {
    private val id = PhotoId(UUID.randomUUID().toString())
    private val destination = UUID.randomUUID().toString()
    private val expected: Map<PhotoId, String?> = mapOf(id to null)

    private class Checkpoint : OrganizationCopyCheckpoint {
        var active: UUID? = null
        var deny = false
        override fun read(): UUID? = active
        override fun write(id: UUID?) {
            if (deny) throw PhotoCopyCheckpointUnavailable()
            active = id
        }
    }

    private class Store(private val checkpoint: Checkpoint) : OrganizationPhotoCopies {
        val entries = linkedMapOf<UUID, OrganizationCopyWork>()
        var loseAck = false
        var failMedia = false
        var denyReadBarrier = false
        var completeOnCancel = false
        var writes = 0
        var cancels = 0
        var onReserve: suspend () -> Unit = {}

        override suspend fun pin(id: UUID, expected: Map<PhotoId, String?>, destination: String) =
            OrganizationPhotoCopyIntent(id, destination, expected.map { (photo, location) ->
                PhotoCopySourcePin(DocumentHead(photo.name, UUID.randomUUID().toString(),
                    UUID.randomUUID().toString(), null), location)
            })

        override suspend fun lookup(id: UUID) = entries[id]
        override suspend fun pending() = entries.values.filter { it.receipt == null }.map { it.intent }

        override suspend fun reserve(intent: OrganizationPhotoCopyIntent) {
            assertEquals(intent.operationId, checkpoint.active)
            onReserve()
            assertNull(entries.put(intent.operationId, OrganizationCopyWork(intent, null)))
        }

        override suspend fun resume(operationId: UUID): PhotoCopyReceipt {
            val work = checkNotNull(entries[operationId])
            work.receipt?.let {
                if (denyReadBarrier) throw IOException("could not re-establish durable confirmation")
                return it
            }
            if (failMedia) throw IOException("simulated media failure")
            val receipt = PhotoCopyReceipt(operationId, "a".repeat(64), work.intent.destination, emptyList())
            entries[operationId] = work.copy(receipt = receipt)
            writes++
            if (loseAck) throw IOException("commit response lost")
            return receipt
        }

        override suspend fun cancel(operationId: UUID): PhotoCopyCancellation {
            cancels++
            if (completeOnCancel) {
                resume(operationId)
                return PhotoCopyCancellation.ALREADY_PUBLISHED
            }
            val work = entries[operationId] ?: return PhotoCopyCancellation.NOT_FOUND
            check(work.receipt == null)
            entries.remove(operationId)
            return PhotoCopyCancellation.CANCELLED
        }
    }

    @Test
    fun lostAcknowledgementSurvivesFreshSessionAndDoesNotMakeAnotherCopy() = runBlocking {
        val checkpoint = Checkpoint()
        val store = Store(checkpoint).apply { loseAck = true }
        val first = OrganizationCopySession(store, checkpoint) {}
        assertTrue(runCatching { first.start(expected, destination) }.exceptionOrNull() is IOException)
        val operation = checkNotNull(checkpoint.active)
        val reopened = OrganizationCopySession(store, checkpoint) { error("confirmed receipt needs no new source") }
        store.denyReadBarrier = true
        assertTrue(runCatching { reopened.current() }.exceptionOrNull() is IOException)
        store.denyReadBarrier = false
        assertEquals(operation, reopened.current()?.receipt?.operationId)
        assertTrue(runCatching { reopened.start(expected, destination) }.exceptionOrNull() is PhotoCopyConflict)
        reopened.retry(operation)
        reopened.cancel(operation)
        assertEquals(1, store.writes)
        assertEquals(0, store.cancels)
        reopened.acknowledge(operation)
        assertNull(checkpoint.active)
        assertNull(reopened.current())
    }

    @Test
    fun pendingUsesTheSameOperationAndAChangedSourceCanBeCancelled() = runBlocking {
        val checkpoint = Checkpoint()
        val store = Store(checkpoint).apply { failMedia = true }
        val first = OrganizationCopySession(store, checkpoint) { assertEquals(expected, it) }
        assertTrue(runCatching { first.start(expected, destination) }.exceptionOrNull() is IOException)
        val operation = checkNotNull(first.current()).intent.operationId
        val changed = OrganizationCopySession(store, checkpoint) { throw PhotoCopyConflict() }
        assertTrue(runCatching { changed.retry(operation) }.exceptionOrNull() is PhotoCopyConflict)
        assertEquals(operation, changed.current()?.intent?.operationId)
        changed.cancel(operation)
        assertNull(changed.current())
        assertNull(checkpoint.active)
        assertEquals(0, store.writes)
    }

    @Test
    fun captureOfAnExistingPendingOperationUsesItsIdAndChecksTheSourcesAgain() = runBlocking {
        val checkpoint = Checkpoint()
        val store = Store(checkpoint).apply { failMedia = true }
        val first = OrganizationCopySession(store, checkpoint) {}
        assertTrue(runCatching { first.start(expected, destination) }.isFailure)
        val operation = checkNotNull(checkpoint.active)
        checkpoint.active = null
        val reopened = OrganizationCopySession(store, checkpoint) { assertEquals(expected, it) }
        store.failMedia = false
        reopened.retry(operation)
        assertEquals(operation, checkpoint.active)
        assertEquals(operation, reopened.current()?.receipt?.operationId)
        assertEquals(setOf(operation), store.entries.keys)
        assertEquals(1, store.writes)
    }

    @Test
    fun cancellationLosingToPublicationKeepsConfirmedResultUntilAcknowledged() = runBlocking {
        val checkpoint = Checkpoint()
        val store = Store(checkpoint).apply { failMedia = true }
        val session = OrganizationCopySession(store, checkpoint) {}
        assertTrue(runCatching { session.start(expected, destination) }.isFailure)
        val operation = checkNotNull(checkpoint.active)
        store.failMedia = false
        store.completeOnCancel = true
        session.cancel(operation)
        assertEquals(operation, checkpoint.active)
        assertEquals(operation, session.current()?.receipt?.operationId)
        assertEquals(1, store.writes)
    }

    @Test
    fun noReservationIfCheckpointCannotBeWrittenAndConcurrentReadCannotClearIt() = runBlocking {
        val checkpoint = Checkpoint()
        val store = Store(checkpoint)
        val session = OrganizationCopySession(store, checkpoint) {}
        checkpoint.deny = true
        assertTrue(runCatching { session.start(expected, destination) }.exceptionOrNull() is PhotoCopyCheckpointUnavailable)
        assertTrue(store.entries.isEmpty())
        checkpoint.deny = false

        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        store.onReserve = { entered.complete(Unit); proceed.await() }
        val starting = async { session.start(expected, destination) }
        entered.await()
        val active = checkNotNull(checkpoint.active)
        val checking = async { session.current() }
        yield()
        assertFalse(checking.isCompleted)
        assertEquals(active, checkpoint.active)
        proceed.complete(Unit)
        starting.await()
        assertEquals(active, checking.await()?.receipt?.operationId)
        assertEquals(1, store.writes)
    }
}
