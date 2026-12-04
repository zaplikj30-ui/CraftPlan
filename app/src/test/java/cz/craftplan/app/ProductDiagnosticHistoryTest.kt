package cz.craftplan.app

import cz.craftplan.app.ProductEditorDiagnosticBuffer.Event
import cz.craftplan.app.ProductEditorDiagnosticBuffer.Sample
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProductDiagnosticHistoryTest {
    @get:Rule val folder = TemporaryFolder()

    private val capture = ProductDiagnosticCapture(listOf(Sample(Event.UNDO_APPLIED, 42)), 3)

    @Test fun confirmedReportsSurviveNewInstanceAndOnlyExactSelectionIsDeleted() {
        val root = File(folder.root, "history")
        val unrelated = File(folder.root, "photo").apply { writeText("synthetic photo") }
        val writer = ProductDiagnosticHistory(root, clock = { 123L })
        assertTrue(writer.list().isEmpty())
        val first = writer.save(capture).single()
        val second = writer.save(capture.copy(dropped = 0)).first()
        val third = writer.save(capture.copy(dropped = 6)).first()
        val reader = ProductDiagnosticHistory(root)
        assertEquals(listOf(third, second, first), reader.list())
        assertEquals(listOf(second), reader.delete(setOf(first.id, third.id)))
        assertEquals(listOf(second), writer.list())
        assertEquals("synthetic photo", unrelated.readText())
        assertTrue(reader.delete(setOf(second.id)).isEmpty())
        assertTrue(writer.list().isEmpty())
    }

    @Test fun fullHistoryRejectsTheNewReportAndRetainsAllConfirmedReports() {
        val history = ProductDiagnosticHistory(File(folder.root, "history"))
        repeat(ProductDiagnosticHistory.LIMIT) { history.save(capture) }
        val original = history.list()
        assertThrows(ProductDiagnosticHistory.Full::class.java) { history.save(capture) }
        assertEquals(original, history.list())
        history.delete(setOf(original.last().id))
        assertEquals(ProductDiagnosticHistory.LIMIT, history.save(capture).size)
    }

    @Test fun failedReplacementDoesNotAffectPriorReportsOrPretendDeletionSucceeded() {
        val root = File(folder.root, "history")
        val normal = ProductDiagnosticHistory(root)
        val original = normal.save(capture)
        val faulted = ProductDiagnosticHistory(root, replace = { _, _ -> throw IOException("synthetic failure") })
        assertThrows(IOException::class.java) { faulted.save(capture) }
        assertThrows(IOException::class.java) { faulted.delete(original.map { it.id }.toSet()) }
        assertEquals(original, normal.list())
        File(root, "history-v1.pending").writeText("incomplete")
        assertEquals(original, normal.list())
        assertEquals(2, normal.save(capture).size)
    }

    @Test fun malformedOrOverlongDataIsRejectedWithoutReplacingTheFile() {
        val root = folder.newFolder()
        val file = File(root, "history-v1")
        val history = ProductDiagnosticHistory(root)
        listOf(byteArrayOf(1, 2, 3), ByteArray(25 * 1024)).forEach { contents ->
            file.writeBytes(contents)
            assertThrows(IOException::class.java) { history.list() }
            assertThrows(IOException::class.java) { history.save(capture) }
            assertArrayEquals(contents, file.readBytes())
        }
    }

    @Test fun boundedBufferReportsDroppedEventsAndOffDiscardsUnconfirmedData() {
        val session = ProductEditorDiagnosticSession()
        session.setEditorVisible(true)
        session.setForeground(true)
        assertNull(session.capture())
        session.setEnabled(true)
        repeat(ProductEditorDiagnosticBuffer.CAPACITY + 4) { session.record(Event.REDO_APPLIED) }
        val snapshot = checkNotNull(session.capture())
        assertEquals(128, snapshot.samples.size)
        assertEquals(5L, snapshot.dropped)
        assertTrue(snapshot.samples.all { it.event == Event.REDO_APPLIED })
        session.setEnabled(false)
        assertNull(session.capture())
        assertEquals(128, snapshot.samples.size)
    }
}
