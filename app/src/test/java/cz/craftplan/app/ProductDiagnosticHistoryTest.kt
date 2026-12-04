package cz.craftplan.app

import cz.craftplan.app.ProductEditorDiagnosticBuffer.Event
import cz.craftplan.app.ProductEditorDiagnosticBuffer.FrameTiming
import cz.craftplan.app.ProductEditorDiagnosticBuffer.Sample
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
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
        listOf(byteArrayOf(1, 2, 3), ByteArray(57 * 1024)).forEach { contents ->
            file.writeBytes(contents)
            assertThrows(IOException::class.java) { history.list() }
            assertThrows(IOException::class.java) { history.save(capture) }
            assertArrayEquals(contents, file.readBytes())
        }
    }

    @Test fun exact248FormatSurvivesFirstTimedSaveAndSubsequentReopen() {
        val root = folder.newFolder()
        val file = File(root, "history-v1")
        val id = UUID.fromString("fe091052-bc82-4719-8be8-2aa4ce7e35d4")
        // Fixture is the actual v1 binary layout from APK 248, independent of the v2 writer.
        DataOutputStream(file.outputStream()).use {
            it.writeInt(0x43504431)
            it.writeInt(1)
            it.writeLong(id.mostSignificantBits)
            it.writeLong(id.leastSignificantBits)
            it.writeLong(248L)
            it.writeLong(0L)
            it.writeInt(1)
            it.writeByte(8) // FRAME_LATE_PAN
            it.writeLong(12_000_000)
        }
        val originalBytes = file.readBytes()
        val archive = ProductDiagnosticHistory(root)
        val old = ProductDiagnosticReport(id, 248L,
            ProductDiagnosticCapture(listOf(Sample(Event.FRAME_LATE_PAN, 12_000_000)), 0))
        assertEquals(listOf(old), archive.list())
        assertArrayEquals(originalBytes, file.readBytes())
        val timing = FrameTiming(8_950_000, 8_330_000)
        val fresh = ProductDiagnosticCapture(listOf(Sample(Event.FRAME_LATE_ZOOM, 5_000_000, timing)), 0)
        val published = archive.save(fresh)
        assertEquals(fresh, published.first().capture)
        assertEquals(old, published.last())
        val reopened = ProductDiagnosticHistory(root)
        assertEquals(published, reopened.list())
        assertEquals(620_000L, reopened.list().first().capture.samples.single().frameTiming!!.overrunNanos)
        assertEquals(listOf(old), reopened.delete(setOf(published.first().id)))
    }

    @Test fun largestTimedArchiveFitsItsBoundAndCannotSilentlyEvictReports() {
        val archive = ProductDiagnosticHistory(File(folder.root, "history"))
        val timed = ProductDiagnosticCapture(List(ProductEditorDiagnosticBuffer.CAPACITY) {
            Sample(Event.FRAME_LATE_PAN, it.toLong(), FrameTiming(17_000_000, 16_600_000))
        }, 0)
        repeat(ProductDiagnosticHistory.LIMIT) { archive.save(timed) }
        val full = archive.list()
        assertTrue(full.all { it.capture == timed })
        assertThrows(ProductDiagnosticHistory.Full::class.java) { archive.save(timed) }
        assertEquals(full, archive.list())
    }

    @Test fun invalidV2TimingDoesNotOverwriteArchive() {
        val root = folder.newFolder()
        val file = File(root, "history-v1")
        DataOutputStream(file.outputStream()).use {
            it.writeInt(0x43504432)
            it.writeInt(1)
            it.writeLong(0L)
            it.writeLong(1L)
            it.writeLong(1L)
            it.writeLong(0L)
            it.writeInt(1)
            it.writeByte(8)
            it.writeLong(1L)
            it.writeByte(1)
            it.writeLong(5L)
            it.writeLong(6L)
        }
        val bytes = file.readBytes()
        val archive = ProductDiagnosticHistory(root)
        assertThrows(IOException::class.java) { archive.list() }
        assertThrows(IOException::class.java) { archive.save(capture) }
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun overwrittenFrameLeavesNoTimingOnAnOrdinaryEvent() {
        val buffer = ProductEditorDiagnosticBuffer { 1_000_000L }
        buffer.start()
        val timing = FrameTiming(1_200_000, 1_000_000)
        buffer.record(Event.FRAME_LATE_PAN, 1_000_005L, timing)
        assertEquals(timing, buffer.capture()!!.samples.single().frameTiming)
        repeat(ProductEditorDiagnosticBuffer.CAPACITY) { buffer.record(Event.UNDO_APPLIED) }
        val capture = buffer.capture()!!
        assertEquals(1L, capture.dropped)
        assertTrue(capture.samples.all { it.event == Event.UNDO_APPLIED && it.frameTiming == null })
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
