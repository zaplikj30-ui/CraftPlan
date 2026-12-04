package cz.craftplan.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room3.useWriterConnection
import androidx.sqlite.async.step
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/**
 * Real PhotoEditorState + Room + disk staging. Only the two camera UIs are simulated:
 * QA writes a fresh JPEG into the exact attempt output and delivers the result to the state.
 */
class CameraSeriesRuntimeQaTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun eachCameraSeriesPersistsTwentyDistinctShots() = isolated { fixture ->
        val state = fixture.newState()
        val shots = linkedMapOf<PhotoId, ByteArray>()
        val digests = mutableSetOf<String>()
        val allRevisions = mutableSetOf<String>()
        val allMedia = mutableSetOf<UUID>()

        PhotoCamera.entries.forEachIndexed { seriesIndex, camera ->
            assertTrue(main { state.startCameraSeries(camera) })
            repeat(20) { index ->
                if (index != 0) takeNext(state, camera)
                val id = startCapture(state)
                val bytes = jpeg(seriesIndex * 20 + index)
                assertFalse("Attempt ID must be independent across both camera types", id in shots)
                assertTrue("Fixture JPEGs must differ, not only their IDs", digests.add(sha256(bytes)))
                // A phone camera configured for direct capture must still present explicit series review.
                val mode = if (camera == PhotoCamera.PHONE) CameraResultMode.DIRECT_AFTER_SUCCESS
                    else CameraResultMode.CRAFTPLAN_PREVIEW
                deliverPhoto(fixture, state, id, camera, bytes, mode)
                val displayed = reviewedCandidate(state, id)
                assertNull(main { state.pendingSeriesCamera })
                assertNull(main { state.photo })
                val finish = index == 19
                main { state.confirmImport(displayed, PhotoConfirmation.EXPLICIT, continueSeries = !finish) }
                if (finish) {
                    idle(state, "confirm the last shot and end the series")
                    main {
                        assertNull(state.cameraSeriesType)
                        assertNull(state.pendingSeriesCamera)
                        assertNull(state.photo)
                    }
                } else awaitNext(state, camera)
                val saved = fixture.assertConfirmed(id, bytes)
                assertTrue(allRevisions.add(checkNotNull(saved.version.revisionId)))
                assertTrue(allMedia.add(saved.snapshot.photo.mediaId))
                shots[id] = bytes
            }
            main { state.stopCameraSeries() }
            assertNull(main { state.pendingSeriesCamera })
            assertNull(main { state.cameraSeriesType })
            assertFalse(main { state.takeSeriesContinuation(camera) })
            Log.i(TAG, "$camera confirmed 20 distinct photos via state and isolated Room")
        }

        // Recreate the state and independently reopen all photos from disk. No session is restored.
        fixture.recreateState()
        val fresh = fixture.newState()
        assertNull(main { fresh.pendingSeriesCamera })
        assertNull(main { fresh.cameraSeriesType })
        assertEquals(40, shots.size)
        assertEquals(40, allRevisions.size)
        assertEquals(40, allMedia.size)
        fixture.assertExactConfirmed(shots)
    }

    @Test
    fun retryOfSaveAndFinishDoesNotReopenTheCamera() = isolated { fixture ->
        val state = fixture.newState()
        val camera = PhotoCamera.PHONE
        assertTrue(main { state.startCameraSeries(camera) })
        val id = startCapture(state)
        val bytes = jpeg(80)
        deliverPhoto(fixture, state, id, camera, bytes)
        val displayed = reviewedCandidate(state, id)
        fixture.rejectPublication(id)
        main { state.confirmImport(displayed, PhotoConfirmation.EXPLICIT, continueSeries = false) }
        idle(state, "rejected finish")
        assertTrue(main { state.retryingPhotoConfirmation })
        fixture.assertAbsent(id)
        fixture.clearPublicationFault()
        // The retry button uses the default continueSeries argument.
        main { state.confirmImport(displayed, PhotoConfirmation.EXPLICIT) }
        idle(state, "retried finish")
        fixture.assertConfirmed(id, bytes)
        assertNull(main { state.pendingSeriesCamera })
        assertNull(main { state.cameraSeriesType })
        assertFalse(main { state.takeSeriesContinuation(camera) })
    }

    @Test
    fun definiteFailureBeforePublicationAllowsChangingToFinish() = isolated { fixture ->
        val state = fixture.newState()
        val camera = PhotoCamera.PHONE
        assertTrue(main { state.startCameraSeries(camera) })
        val id = startCapture(state, PhotoQuality.MEDIUM)
        val bytes = jpeg(81)
        deliverPhoto(fixture, state, id, camera, bytes)
        val displayed = reviewedCandidate(state, id)
        assertEquals(PhotoQuality.MEDIUM, main { state.importPreview?.quality })

        fixture.failResultPreparation(id)
        main { state.confirmImport(displayed, PhotoConfirmation.EXPLICIT) }
        idle(state, "failure before publication")
        assertNotNull(main { state.importDiagnostic })
        assertEquals(displayed, main { state.importPreview?.candidate })
        assertFalse(main { state.retryingPhotoConfirmation })
        assertNull(main { state.pendingSeriesCamera })
        fixture.assertAbsent(id)
        fixture.assertRecoverable(id, displayed.digest)

        main { state.confirmImport(displayed, PhotoConfirmation.EXPLICIT, continueSeries = false) }
        idle(state, "new explicit finish after a failed continue")
        assertNull(main { state.importDiagnostic })
        fixture.assertReducedConfirmed(id, bytes)
        assertNull(main { state.cameraSeriesType })
        assertNull(main { state.pendingSeriesCamera })
        assertFalse(main { state.takeSeriesContinuation(camera) })
    }

    @Test
    fun retakeFailureRetryAndInterruptionProtectConfirmedShots() = isolated { fixture ->
        val state = fixture.newState()
        val camera = PhotoCamera.PHONE
        assertTrue(main { state.startCameraSeries(camera) })

        val first = startCapture(state)
        val firstBytes = jpeg(71)
        deliverPhoto(fixture, state, first, camera, firstBytes)
        val firstReview = reviewedCandidate(state, first)
        main { state.confirmImport(firstReview, PhotoConfirmation.EXPLICIT) }
        awaitNext(state, camera)
        fixture.assertConfirmed(first, firstBytes)
        takeNext(state, camera)

        val rejected = startCapture(state)
        deliverPhoto(fixture, state, rejected, camera, jpeg(72))
        reviewedCandidate(state, rejected)
        val second = startCapture(state) // Existing retake path (not a new session).
        assertNotEquals(rejected, second)
        fixture.assertAbsent(rejected)
        fixture.assertConfirmed(first, firstBytes)

        val secondBytes = jpeg(73)
        deliverPhoto(fixture, state, second, camera, secondBytes)
        val displayed = reviewedCandidate(state, second)
        fixture.rejectPublication(second)
        main { state.confirmImport(displayed, PhotoConfirmation.EXPLICIT) }
        idle(state, "rejected SQLite publication")
        assertEquals("REVISION_WRITE / SQLITE_ERROR", main { state.importDiagnostic })
        assertEquals(displayed, main { state.importPreview?.candidate })
        assertTrue("The potentially published candidate must remain protected", main { state.retryingPhotoConfirmation })
        assertNull(main { state.pendingSeriesCamera })
        assertNull(main { state.photo })
        assertFalse(main { state.takeSeriesContinuation(camera) })
        assertArrayEquals(secondBytes, CameraCaptureStore.outputFile(fixture.directory, second).readBytes())
        fixture.assertAbsent(second)
        fixture.assertRecoverable(second, displayed.digest)
        fixture.assertConfirmed(first, firstBytes)

        fixture.clearPublicationFault()
        main { state.confirmImport(displayed, PhotoConfirmation.EXPLICIT) }
        awaitNext(state, camera)
        fixture.assertConfirmed(second, secondBytes)
        takeNext(state, camera)

        val third = startCapture(state)
        val thirdBytes = jpeg(74)
        deliverPhoto(fixture, state, third, camera, thirdBytes)
        val candidate = reviewedCandidate(state, third)
        fixture.armBeforeCommit(third)
        main { state.confirmImport(candidate, PhotoConfirmation.EXPLICIT) }
        runBlocking { withTimeout(15_000) { fixture.beforeCommit.await() } }
        assertTrue(main { state.importBusy })
        assertNull(main { state.pendingSeriesCamera })
        assertFalse(main { state.takeSeriesContinuation(camera) })
        main { state.stopCameraSeries() } // The same stop used when the foreground session is interrupted.
        fixture.releaseCommit.complete(Unit)
        idle(state, "interrupted series write")
        assertNull(main { state.cameraSeriesType })
        assertNull(main { state.pendingSeriesCamera })
        assertNull(main { state.photo })
        assertFalse(main { state.takeSeriesContinuation(camera) })
        fixture.assertConfirmed(third, thirdBytes)

        // Recreate the ViewModel on the same files: the durable shots survive but the session does not.
        fixture.recreateState()
        val fresh = fixture.newState()
        assertNull(main { fresh.cameraSeriesType })
        assertNull(main { fresh.pendingSeriesCamera })

        assertTrue(main { fresh.startCameraSeries(PhotoCamera.CRAFTPLAN) })
        val canceled = startCapture(fresh)
        main {
            fresh.updateCaptureInFlight(null)
            fresh.cameraResult(canceled, false, CameraResultMode.CRAFTPLAN_PREVIEW, builtIn = true)
        }
        idle(fresh, "camera cancellation")
        assertNull(main { fresh.pendingSeriesCamera })
        assertNull(main { fresh.cameraSeriesType })
        fixture.assertAbsent(canceled)

        val discardedCamera = PhotoCamera.CRAFTPLAN
        assertTrue(main { fresh.startCameraSeries(discardedCamera) })
        val discarded = startCapture(fresh)
        deliverPhoto(fixture, fresh, discarded, discardedCamera, jpeg(75))
        val discardReview = reviewedCandidate(fresh, discarded)
        main { fresh.discardImport(discardReview) }
        idle(fresh, "explicit discard")
        assertNull(main { fresh.pendingSeriesCamera })
        assertNull(main { fresh.cameraSeriesType })
        fixture.assertAbsent(discarded)

        // No series is active: a newly confirmed ordinary photo must still enter the editor.
        val single = startCapture(fresh)
        val singleBytes = jpeg(76)
        deliverPhoto(fixture, fresh, single, PhotoCamera.PHONE, singleBytes)
        val singleReview = reviewedCandidate(fresh, single)
        main { fresh.confirmImport(singleReview, PhotoConfirmation.EXPLICIT) }
        idle(fresh, "single photo confirmation")
        assertEquals(single, main { fresh.currentPhoto?.id })
        assertNotNull(main { fresh.photo })
        assertNull(main { fresh.pendingSeriesCamera })
        fixture.assertExactConfirmed(
            mapOf(first to firstBytes, second to secondBytes, third to thirdBytes, single to singleBytes),
        )
        Log.i(TAG, "SQLite fault, retry, retake, discard, interruption, cancel, and single mode verified")
    }

    private fun startCapture(state: PhotoEditorState, quality: PhotoQuality = PhotoQuality.FULL): PhotoId {
        val launched = AtomicReference<PhotoId?>()
        main {
            state.requestCapture(quality) { id ->
                check(launched.compareAndSet(null, id))
                state.updateCaptureInFlight(id)
            }
        }
        idle(state, "start capture")
        return checkNotNull(launched.get()) { "Capture was not launched: ${main { state.importDiagnostic }}" }
    }

    private fun deliverPhoto(
        fixture: Fixture, state: PhotoEditorState, id: PhotoId, camera: PhotoCamera, bytes: ByteArray,
        mode: CameraResultMode = CameraResultMode.CRAFTPLAN_PREVIEW,
    ) {
        assertEquals(id, main { state.captureInFlight })
        CameraCaptureStore.outputFile(fixture.directory, id).outputStream().use {
            it.write(bytes)
            it.fd.sync()
        }
        main {
            // This order and the matching attempt ID mirror the ActivityResult adapter.
            state.updateCaptureInFlight(null)
            state.cameraResult(id, true, mode, builtIn = camera == PhotoCamera.CRAFTPLAN)
        }
    }

    private fun reviewedCandidate(state: PhotoEditorState, id: PhotoId): ImportCandidate {
        idle(state, "explicit camera review")
        return main {
            checkNotNull(state.importPreview) { "Expected camera review: ${state.importDiagnostic}" }
                .candidate.also { assertEquals(id, it.photoId) }
        }
    }

    private fun awaitNext(state: PhotoEditorState, camera: PhotoCamera) {
        idle(state, "confirm photo before requesting continuation")
        main {
            assertEquals(state.importDiagnostic, camera, state.pendingSeriesCamera)
            assertNull(state.photo)
            assertNull(state.importPreview)
            assertNull(state.captureInFlight)
        }
    }

    private fun takeNext(state: PhotoEditorState, camera: PhotoCamera) = main {
        val wrongCamera = PhotoCamera.entries.single { it != camera }
        assertFalse(state.takeSeriesContinuation(wrongCamera))
        assertTrue(state.takeSeriesContinuation(camera))
        assertFalse("One durable acknowledgement may open the camera only once", state.takeSeriesContinuation(camera))
    }

    private fun idle(state: PhotoEditorState, description: String) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (main { !state.importBusy }) return
            SystemClock.sleep(20)
        }
        fail("Timeout: $description; importDiagnostic=${main { state.importDiagnostic }}")
    }

    private fun <T> main(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private fun isolated(test: (Fixture) -> Unit) {
        check(InstrumentationRegistry.getArguments().getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        val app = instrumentation.targetContext.applicationContext as Application
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "camera-series-qa-").toFile()
        val fixture = Fixture(app, directory)
        try {
            test(fixture)
        } finally {
            fixture.releaseCommit.complete(Unit)
            fixture.recreateState()
            fixture.close()
            check(directory.deleteRecursively()) { "Could not remove uniquely created QA fixture" }
        }
    }

    private inner class Fixture(private val app: Application, val directory: File) {
        private var store = ViewModelStore()
        private val dbFile = File(directory, "documents.db")
        private val writer = openDocumentDatabase(app, dbFile)
        private val reader = openDocumentDatabase(app, dbFile)
        private val selectedGate = AtomicReference<PhotoId?>()
        val beforeCommit = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()

        private val transactions = RoomDocumentTransactions(writer)
        private val gated = object : DocumentTransactions by transactions {
            override suspend fun <T> write(block: suspend DocumentDao.() -> T): T = transactions.write {
                val result = block()
                val target = selectedGate.get()
                // Gate only after publication changed the head, still inside the writer transaction.
                if (target != null && head(target.documentId)?.revisionId != null &&
                    selectedGate.compareAndSet(target, null)
                ) {
                    check(beforeCommit.complete(Unit))
                    withTimeout(30_000) { releaseCommit.await() }
                }
                result
            }
        }

        private val failedResult = AtomicReference<String?>()
        private val rename: (File, File) -> Unit = { from, to ->
            val selected = failedResult.get()
            if (selected == to.name && failedResult.compareAndSet(selected, null)) {
                throw java.io.IOException("QA failed result preparation before publication")
            }
            Os.rename(from.absolutePath, to.absolutePath)
        }

        fun failResultPreparation(id: PhotoId) {
            check(failedResult.compareAndSet(null, "import-result-${id.name}.jpg"))
        }

        fun assertReducedConfirmed(id: PhotoId, source: ByteArray) = read {
            val document = observed.imports.open(id)
            assertFalse(document.recovered)
            val photo = document.snapshot.photo
            assertEquals(id, photo.id)
            assertEquals(PhotoQuality.MEDIUM.storedName, photo.quality)
            assertEquals(sha256(source), photo.sourceSha256)
            assertEquals(photo.sha256, sha256(document.photoBytes))
            assertEquals(1L, reader.documents().revisionCount(id.documentId))
        }

        private fun storage(db: DocumentDatabase, tx: DocumentTransactions): DocumentStorage {
            fun repository(photo: StoredPhoto, source: () -> ByteArray) =
                DocumentRepository(tx, PrivatePhotoStore(directory, ::syncPrivateDirectory, rename, photo, source)) {
                    syncPrivateDirectory(directory)
                }
            val synthetic = repository(StoredPhoto.synthetic) {
                app.resources.openRawResource(R.raw.synthetic_workbench).use {
                    it.readNBytes(StoredPhoto.synthetic.size + 1)
                }
            }
            return DocumentStorage(
                synthetic, PhotoImports(directory, ::syncPrivateDirectory,
                    ImportStaging(directory, ::syncPrivateDirectory, rename), tx, db.photoImports(), ::repository),
            )
        }

        private val testStorage = storage(writer, gated)
        private val observed = storage(reader, RoomDocumentTransactions(reader))

        fun newState(): PhotoEditorState = main {
            val owner = object : ViewModelStoreOwner { override val viewModelStore = store }
            val factory = viewModelFactory { initializer { PhotoEditorState(app, null, testStorage) } }
            ViewModelProvider(owner, factory)[PhotoEditorState::class.java]
        }

        fun recreateState() = main {
            store.clear()
            store = ViewModelStore()
        }

        fun close() {
            reader.close()
            writer.close()
        }

        fun armBeforeCommit(id: PhotoId) {
            check(selectedGate.compareAndSet(null, id))
        }

        fun rejectPublication(id: PhotoId) = sql("""
            CREATE TRIGGER reject_series_qa_update BEFORE UPDATE OF revisionId ON document_head
            WHEN NEW.documentId = '${id.documentId}'
            BEGIN SELECT RAISE(ABORT, 'qa rejects series publication'); END
        """.trimIndent())

        fun clearPublicationFault() = sql("DROP TRIGGER reject_series_qa_update")

        private fun sql(statement: String) = read {
            reader.useWriterConnection { connection ->
                connection.usePrepared(statement) { assertFalse(it.step()) }
            }
        }

        fun assertAbsent(id: PhotoId) = read {
            assertEquals(0L, reader.documents().revisionCount(id.documentId))
            assertFalse(id in observed.imports.list().confirmed)
        }

        fun assertRecoverable(id: PhotoId, digest: String) = read {
            assertTrue(id in observed.imports.list().captures)
            assertTrue(CaptureSource.Stage(ImportCandidate(id, digest)) in observed.imports.captureSources(id))
        }

        fun assertConfirmed(id: PhotoId, bytes: ByteArray): OpenDocument = read {
            val document = observed.imports.open(id)
            assertFalse(document.recovered)
            assertEquals(id, document.snapshot.photo.id)
            assertArrayEquals(bytes, document.photoBytes)
            assertEquals(sha256(bytes), document.snapshot.photo.sha256)
            assertEquals(1L, reader.documents().revisionCount(id.documentId))
            val committedFiles = checkNotNull(directory.list()).filter { it.startsWith("photo-${id.name}-") }
            assertEquals(listOf(document.snapshot.photo.mediaFileName()), committedFiles)
            document
        }

        fun assertExactConfirmed(shots: Map<PhotoId, ByteArray>) {
            assertEquals(shots.keys, read { observed.imports.list().confirmed.toSet() })
            shots.forEach { (id, bytes) -> assertConfirmed(id, bytes) }
        }

        private fun <T> read(block: suspend () -> T): T = runBlocking { withTimeout(10_000) { block() } }
    }

    private companion object {
        const val TAG = "CraftPlanCameraSeriesQa"

        fun jpeg(seed: Int): ByteArray {
            val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
            return try {
                for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
                    bitmap.setPixel(x, y, Color.rgb(
                        (seed * 23 + x * 7) and 255,
                        (seed * 13 + y * 11) and 255,
                        (seed * 47 + x * y) and 255,
                    ))
                }
                ByteArrayOutputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out))
                    out.toByteArray()
                }
            } finally { bitmap.recycle() }
        }
    }
}
