package cz.craftplan.app

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import kotlin.coroutines.CoroutineContext

class EditorStressSessionTest {
    // Let the test edit or close the scene after launch and before the worker returns.
    private class QueuedWorker : CoroutineDispatcher() {
        private val work = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            work.addLast(block)
        }

        fun runNext() = work.removeFirst().run()

        fun drain() {
            while (work.isNotEmpty()) runNext()
        }
    }

    @Test
    fun persistentBatchUsesCurrentSceneAndCanceledResultDoesNotPublish() = runBlocking {
        val worker = QueuedWorker()
        val diagnostics = EditorDiagnostics().apply { start() }
        val session = EditorStressSession(this, diagnostics, worker)
        val workbench = PhotoId.SYNTHETIC_WORKBENCH
        var scene = DimensionScene()
        var publications = 0
        val publish: (DimensionScene) -> Boolean = {
            publications++
            scene = it
            true
        }
        try {
            session.generateStressBatch(workbench, 20, false, { scene }, publish)
            yield()
            assertTrue(session.stressBusy)

            val manual = PhotoDimension(UUID.randomUUID(), workbench,
                PhotoAnchor(0.1f, 0.1f), PhotoAnchor(0.9f, 0.9f)).withManualLength("850,5 mm")
            scene = scene.prepareSingle().create(manual)
            worker.runNext()
            yield()
            assertEquals(1, publications)
            assertEquals(manual, scene.find(manual.id))
            assertEquals(20, scene.dimensions.count(DimensionIdentity::isPersistentSynthetic))
            assertNotNull(session.stressGenerationMs)
            assertFalse(session.stressBusy)

            session.generateStressBatch(workbench, 50, true, { scene }, publish)
            yield()
            worker.runNext() // The worker has completed, but the result has not reached the owner.
            session.cancelStressGeneration()
            yield()
            assertEquals(1, publications)
            assertFalse(session.stressBusy)

            session.clearStressBatch(workbench, scene, publish)
            assertEquals(2, publications)
            assertEquals(listOf(manual), scene.dimensions)
            assertNull(session.stressGenerationMs)
            val export = diagnostics.export("test", null, "JVM", 0)
            for (event in listOf("GENERATE START", "GENERATE APPLIED", "GENERATE CANCELED", "CLEAR_BATCH APPLIED")) {
                assertTrue(event, export.contains("\taction $event"))
            }
        } finally {
            coroutineContext.cancelChildren()
            worker.drain()
        }
    }

    @Test
    fun overlayKeepsLastResultOnFailureAndIgnoresOldOwnerAndEpoch() = runBlocking {
        val worker = QueuedWorker()
        val session = EditorStressSession(this, EditorDiagnostics(), worker)
        val original = PhotoId.SYNTHETIC_WORKBENCH
        val next = PhotoId(UUID.randomUUID().toString())
        var owner: PhotoId? = original
        var refreshes = 0
        val refresh: () -> Unit = { refreshes++ }
        try {
            session.generateTestOverlay(20, { owner }, { false }, refresh)
            yield()
            worker.runNext()
            yield()
            val initial = session.testOverlay
            assertEquals(20, initial.size)
            assertTrue(initial.all { DimensionIdentity.isTransient(it) && it.photoId == original })
            assertEquals(1, refreshes)

            val failures = listOf<() -> Boolean>(
                { true },
                { throw IllegalStateException("synthetic QA") },
                { throw OutOfMemoryError("synthetic QA") },
            )
            for (isMemoryLow in failures) {
                session.generateTestOverlay(50, { owner }, isMemoryLow, refresh)
                yield()
                worker.runNext()
                yield()
                assertFalse(session.testOverlayBusy)
                assertTrue(session.testOverlayFailed)
                assertSame(initial, session.testOverlay)
                assertEquals(1, refreshes)
            }

            session.generateTestOverlay(50, { owner }, { false }, refresh)
            yield()
            worker.runNext()
            owner = next
            yield()
            assertFalse(session.testOverlayFailed)
            assertSame(initial, session.testOverlay)
            assertEquals(1, refreshes)

            session.generateTestOverlay(100, { owner }, { false }, refresh)
            yield()
            worker.runNext()
            session.resetTestOverlay()
            session.generateTestOverlay(5, { owner }, { false }, refresh)
            yield()
            assertTrue(session.testOverlayBusy)
            assertTrue(session.testOverlay.isEmpty())
            assertEquals(1, refreshes)
            worker.runNext()
            yield()
            assertFalse(session.testOverlayBusy)
            assertEquals(5, session.testOverlay.size)
            assertTrue(session.testOverlay.all { it.photoId == next })
            assertEquals(2, refreshes)

            session.clearTestOverlay(refresh)
            session.clearTestOverlay(refresh)
            assertTrue(session.testOverlay.isEmpty())
            assertEquals(3, refreshes)
        } finally {
            coroutineContext.cancelChildren()
            worker.drain()
        }
    }
}
