package cz.craftplan.app

import android.os.Build
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ProductDiagnosticRestartQaTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val archive get() = File(context.noBackupFilesDir, "editor-diagnostics")
    private val marker get() = File(context.cacheDir, "f39-restart-synthetic.txt")
    private val store get() = ProductDiagnosticHistory(archive, syncDirectory = ::syncPrivateDirectory)

    private fun nonce(): String {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        return checkNotNull(args.getString("craftplanF39Nonce")).also {
            check(it.matches(Regex("[0-9a-f]{24}")))
        }
    }

    @Test fun writeConfirmedReportsBeforeRestart() {
        val markerNonce = nonce()
        check(!archive.exists() && !marker.exists())
        val session = ProductEditorDiagnosticSession()
        session.setEditorVisible(true)
        session.setForeground(true)
        for (event in listOf(ProductEditorDiagnosticBuffer.Event.UNDO_APPLIED,
            ProductEditorDiagnosticBuffer.Event.REDO_APPLIED)) {
            session.setEnabled(true)
            session.record(event)
            store.save(checkNotNull(session.capture()))
            session.setEnabled(false)
        }
        assertTrue(storeProductDiagnosticMarker(context, 0.26f, 0.71f))
        marker.writeText("$markerNonce ${Process.myPid()}")
    }

    @Test fun readConfirmedReportsAndPositionAfterRestart() {
        val markerNonce = nonce()
        val previous = marker.readText().split(" ")
        assertEquals(markerNonce, previous[0])
        assertNotEquals(previous[1].toInt(), Process.myPid())
        try {
            val session = ProductEditorDiagnosticSession()
            session.setEditorVisible(true)
            session.setForeground(true)
            assertFalse(session.enabled)
            assertFalse(session.recording)
            assertEquals(0.26f to 0.71f, readProductDiagnosticMarker(context))
            assertEquals(
                listOf(ProductEditorDiagnosticBuffer.Event.REDO_APPLIED, ProductEditorDiagnosticBuffer.Event.UNDO_APPLIED),
                store.list().map { it.capture.samples.last().event },
            )
        } finally {
            check(marker.delete())
            check(archive.deleteRecursively())
            check(context.deleteSharedPreferences("f39-marker"))
        }
    }
}
