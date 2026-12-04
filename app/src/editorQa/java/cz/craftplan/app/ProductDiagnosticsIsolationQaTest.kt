package cz.craftplan.app

import android.app.Application
import android.os.Build
import android.os.SystemClock
import android.system.Os
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ProductDiagnosticsIsolationQaTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    @Test
    fun confirmedHistorySurvivesReopenAndRejectsFailedWritesWithoutDeletingPriorReports() {
        check(InstrumentationRegistry.getArguments().getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        val app = instrumentation.targetContext.applicationContext
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "f39-history-").toFile()
        try {
            val archive = File(directory, "history")
            val unrelated = File(directory, "untouched-photo").apply { writeText("synthetic-content") }
            val writer = ProductDiagnosticHistory(archive, syncDirectory = ::syncPrivateDirectory)
            val session = ProductEditorDiagnosticSession()
            session.setForeground(true)
            session.setEditorVisible(true)
            assertFalse(session.enabled)
            assertNull(session.capture())
            session.setEnabled(true)
            session.record(ProductEditorDiagnosticBuffer.Event.UNDO_APPLIED)
            val old = writer.save(checkNotNull(session.capture())).single()
            session.setEnabled(false)
            session.setEnabled(true)
            session.record(ProductEditorDiagnosticBuffer.Event.REDO_APPLIED)
            val second = writer.save(checkNotNull(session.capture())).first()
            session.setEnabled(false)

            val reopened = ProductDiagnosticHistory(archive, syncDirectory = ::syncPrivateDirectory)
            assertEquals(listOf(second, old), reopened.list())
            val faultedWriter = ProductDiagnosticHistory(archive, syncDirectory = ::syncPrivateDirectory,
                replace = { _, _ -> throw java.io.IOException("Synthetic diagnostic write failure") })
            assertThrows(java.io.IOException::class.java) { faultedWriter.save(old.capture) }
            assertEquals(listOf(second, old), reopened.list())
            repeat(ProductDiagnosticHistory.LIMIT - 2) { reopened.save(old.capture) }
            val full = reopened.list()
            assertThrows(ProductDiagnosticHistory.Full::class.java) { reopened.save(old.capture) }
            assertEquals(full, writer.list())
            assertEquals(full - second, reopened.delete(setOf(second.id)))
            assertEquals("synthetic-content", unrelated.readText())
            assertFalse(session.recording)
        } finally {
            check(directory.deleteRecursively())
        }
    }

    private enum class Mode { OFF, ON, FAULT }

    @Test
    fun undoAndRedoSaveAndReopenWithDiagnosticsOffOnAndFaulted() {
        check(InstrumentationRegistry.getArguments().getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        val app = instrumentation.targetContext.applicationContext as Application
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "f39-isolation-").toFile()
        val a = PhotoDimension(UUID.randomUUID(), PhotoId.SYNTHETIC_WORKBENCH,
            PhotoAnchor(0.1f, 0.3f), PhotoAnchor(0.8f, 0.7f)).withManualLength("1/3 in")
        val b = a.withManualLength("0 mm")
        try {
            for (mode in Mode.entries) {
                val dir = File(directory, mode.name).apply { check(mkdir()) }
                val dbFile = File(dir, "documents.db")
                val bytes = app.resources.openRawResource(R.raw.synthetic_workbench).use {
                    it.readNBytes(StoredPhoto.synthetic.size + 1)
                }
                val photos = PrivatePhotoStore(dir, ::syncPrivateDirectory, { staged, final ->
                    Os.rename(staged.absolutePath, final.absolutePath)
                }) { bytes }
                fun repository(db: DocumentDatabase) =
                    DocumentRepository(RoomDocumentTransactions(db), photos) { syncPrivateDirectory(dir) }
                val store = ViewModelStore()
                val writer = openDocumentDatabase(app, dbFile)
                var faultArmed = false
                var faultCalls = 0
                var diagnosticReads = 0
                val diagnostics = ProductEditorDiagnosticSession(ProductEditorDiagnosticBuffer {
                    diagnosticReads++
                    if (faultArmed) {
                        faultCalls++
                        error("Synthetic F39 event fault")
                    }
                    System.nanoTime()
                })
                fun read(db: DocumentDatabase, expected: PhotoDimension, revisionCount: Long): OpenDocument =
                    runBlocking {
                        withTimeout(10_000) {
                            val opened = repository(db).open()
                            assertFalse(opened.recovered)
                            assertNotNull(opened.version.revisionId)
                            assertEquals(listOf(expected), opened.snapshot.dimensions)
                            assertEquals(revisionCount, db.documents().revisionCount(SYNTHETIC_DOCUMENT_ID))
                            assertArrayEquals(bytes, opened.photoBytes)
                            opened
                        }
                    }
                val confirmed = try {
                    val state = main {
                        val factory = viewModelFactory {
                            initializer { PhotoEditorState(app, repository(writer), productDiagnostics = diagnostics) }
                        }
                        ViewModelProvider.create(store, factory)[PhotoEditorState::class]
                            .also { it.openPhoto(PhotoId.SYNTHETIC_WORKBENCH) }
                    }
                    awaitSaved(state, mode)
                    assertEquals(1L, runBlocking { writer.documents().revisionCount(SYNTHETIC_DOCUMENT_ID) })
                    main {
                        state.setProductDiagnosticsForeground(true)
                        state.setProductDiagnosticsEditorVisible(true)
                        state.updateProductDiagnosticsEnabled(mode != Mode.OFF)
                        assertEquals(mode != Mode.OFF, state.productDiagnosticsRecording)
                        assertTrue(state.applyDimensionChange(state.scene.copy(dimensions = listOf(a))))
                    }
                    awaitSaved(state, mode)
                    val prior = read(writer, a, 2)
                    main { assertTrue(state.applyDimensionChange(state.scene.copy(dimensions = listOf(b)))) }
                    awaitSaved(state, mode)
                    val newer = read(writer, b, 3)
                    assertNotEquals(prior.version, newer.version)
                    main {
                        faultArmed = mode == Mode.FAULT
                        state.undo()
                        assertEquals(mode == Mode.FAULT, state.productDiagnosticsFaulted)
                        assertEquals(mode == Mode.ON, state.productDiagnosticsRecording)
                    }
                    awaitSaved(state, mode)
                    val undone = read(writer, a, 4)
                    assertNotEquals(newer.version, undone.version)
                    main {
                        state.redo()
                        assertEquals(mode == Mode.FAULT, state.productDiagnosticsFaulted)
                        assertEquals(if (mode == Mode.FAULT) 1 else 0, faultCalls)
                        assertEquals(mode != Mode.OFF, diagnosticReads > 0)
                    }
                    awaitSaved(state, mode)
                    read(writer, b, 5).also { assertNotEquals(undone.version, it.version) }
                } finally {
                    try {
                        main { store.clear() }
                    } finally {
                        writer.close()
                    }
                }
                val reopened = openDocumentDatabase(app, dbFile)
                val rebuiltStore = ViewModelStore()
                try {
                    assertEquals(confirmed.version, read(reopened, b, 5).version)
                    val rebuilt = main {
                        val factory = viewModelFactory { initializer { PhotoEditorState(app, repository(reopened)) } }
                        ViewModelProvider.create(rebuiltStore, factory)[PhotoEditorState::class].also {
                            it.setProductDiagnosticsForeground(true)
                            it.setProductDiagnosticsEditorVisible(true)
                            assertFalse(it.productDiagnosticsEnabled)
                            assertFalse(it.productDiagnosticsRecording)
                            assertFalse(it.productDiagnosticsFaulted)
                            it.openPhoto(PhotoId.SYNTHETIC_WORKBENCH)
                        }
                    }
                    awaitSaved(rebuilt, mode)
                    assertEquals(listOf(b), main { rebuilt.scene.dimensions })
                    assertEquals(confirmed.version, read(reopened, b, 5).version)
                } finally {
                    try {
                        main { rebuiltStore.clear() }
                    } finally {
                        reopened.close()
                    }
                }
            }
        } finally {
            check(directory.deleteRecursively()) { "Could not remove F39 QA directory" }
        }
    }

    private fun awaitSaved(state: PhotoEditorState, mode: Mode) {
        val limit = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < limit) {
            if (main { state.photo != null && state.saveStatus == DocumentSaveStatus.SAVED &&
                    !state.hasUnsavedChanges }) return
            SystemClock.sleep(25)
        }
        fail("$mode did not reach SAVED: ${main { state.saveStatus }}")
    }

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }
}
