package cz.craftplan.app

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.room3.useWriterConnection
import androidx.sqlite.async.step
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SaveFailureUiQaTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation

    @Test
    fun uncertainSaveStayRetryAndDiscardUseRealControls() {
        check(InstrumentationRegistry.getArguments().getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        val context = instrumentation.targetContext
        val dbFile = File(context.filesDir, "m1-documents.db")
        check(listOf("", "-journal", "-wal", "-shm").all { !File(dbFile.path + it).exists() })
        check(context.filesDir.listFiles().orEmpty().none { it.name.endsWith(".jpg") })
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        val state = main { ViewModelProvider(activity)[PhotoEditorState::class.java] }
        val observed = openDocumentDatabase(context, dbFile)

        val photos = PrivatePhotoStore(context.filesDir, ::syncPrivateDirectory) {
            error("Independent read must use already confirmed media")
        }
        val storage = DocumentRepository(RoomDocumentTransactions(observed), photos) {
            syncPrivateDirectory(context.filesDir)
        }

        fun open() {
            main { state.openPhoto(PhotoId.SYNTHETIC_WORKBENCH) }
            waitFor("synthetic editor saved") {
                main { state.photo != null && state.saveStatus == DocumentSaveStatus.SAVED }
            }
        }
        fun fault(active: Boolean) = runBlocking {
            observed.useWriterConnection { writer ->
                val sql = if (active) """
                    CREATE TRIGGER reject_ui_head BEFORE UPDATE OF revisionId ON document_head
                    WHEN NEW.documentId = '$SYNTHETIC_DOCUMENT_ID'
                    BEGIN SELECT RAISE(ABORT, 'qa rejects head update'); END
                """.trimIndent() else "DROP TRIGGER IF EXISTS reject_ui_head"
                writer.usePrepared(sql) { assertFalse(it.step()) }
            }
        }
        fun submit(dimension: PhotoDimension) = main {
            assertTrue(state.applyDimensionChange(state.scene.copy(dimensions = listOf(dimension))))
        }
        fun checkSaved(expected: OpenDocument, count: Long) = runBlocking {
            val current = storage.open()
            assertEquals(expected.version, current.version)
            assertEquals(expected.snapshot, current.snapshot)
            assertArrayEquals(expected.photoBytes, current.photoBytes)
            assertEquals(StoredPhoto.synthetic.sha256, sha256(current.photoBytes))
            assertEquals(count, observed.documents().revisionCount(SYNTHETIC_DOCUMENT_ID))
        }
        fun checkUncertain(expected: PhotoDimension) {
            waitFor("NEPOTVRZENO and retry") {
                main { state.saveStatus == DocumentSaveStatus.UNCERTAIN } &&
                    node(R.string.document_save_uncertain) != null && node(R.string.document_retry) != null
            }
            assertTrue(main { state.hasUnsavedChanges })
            assertEquals("REVISION_WRITE / SQLITE_ERROR", main { state.storageDiagnostic })
            assertNull(node(R.string.document_saved))
            assertEquals(listOf(expected), main { state.scene.dimensions })
        }
        fun back() {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(
                automation.executeShellCommand("input keyevent 4"),
            ).use { it.readBytes() }
        }
        try {
            open()
            check(main { state.scene.dimensions.isEmpty() })
            val a = PhotoDimension(UUID.randomUUID(), PhotoId.SYNTHETIC_WORKBENCH,
                PhotoAnchor(0.1f, 0.3f), PhotoAnchor(0.8f, 0.7f)).withManualLength("1/3 in")
            submit(a)
            waitFor("A saved") { main { state.saveStatus == DocumentSaveStatus.SAVED && !state.hasUnsavedChanges } }
            val savedA = runBlocking { storage.open() }
            assertEquals(listOf(a), savedA.snapshot.dimensions)
            val count = runBlocking { observed.documents().revisionCount(SYNTHETIC_DOCUMENT_ID) }
            val b = a.withManualLength("0 mm")
            fault(true)
            submit(b)
            checkUncertain(b)
            checkSaved(savedA, count)

            back()
            waitFor("unsaved warning") { node(R.string.document_leave_warning) != null }
            click(R.string.document_stay)
            waitFor("warning dismissed") { node(R.string.document_leave_warning) == null }
            checkUncertain(b)
            fault(false)
            click(R.string.document_retry)
            waitFor("B saved in UI") {
                main { state.saveStatus == DocumentSaveStatus.SAVED && !state.hasUnsavedChanges } &&
                    node(R.string.document_saved) != null
            }
            val savedB = runBlocking { storage.open() }
            assertEquals(listOf(b), savedB.snapshot.dimensions)
            checkSaved(savedB, count + 1)
            back()
            waitFor("closed after successful save") { main { state.photo == null } }
            open()
            assertEquals(listOf(b), main { state.scene.dimensions })

            val c = b.withManualLength("12,5 mm")
            fault(true)
            submit(c)
            checkUncertain(c)
            back()
            waitFor("second unsaved warning") { node(R.string.document_leave_warning) != null }
            click(R.string.document_leave)
            waitFor("closed after confirmed discard") { main { state.photo == null } }
            fault(false)
            open()
            assertEquals(listOf(b), main { state.scene.dimensions })
            checkSaved(savedB, count + 1)
        } finally {
            try {
                fault(false)
            } finally {
                observed.close()
                main { activity.finish() }
            }
        }
    }

    private fun <T> main(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private fun waitFor(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        fail("Timeout: $description")
    }

    private fun node(id: Int): AccessibilityNodeInfo? {
        val text = instrumentation.targetContext.getString(id)
        return automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)
            ?.firstOrNull { it.isVisibleToUser && it.text?.toString() == text }
    }

    private fun click(id: Int) {
        var target = checkNotNull(node(id)) { "Accessible control missing: $id" }
        while (!target.isClickable) target = checkNotNull(target.parent) { "Clickable ancestor missing: $id" }
        assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }
}
