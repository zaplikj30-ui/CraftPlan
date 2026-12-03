package cz.craftplan.app

import cz.craftplan.app.ProductEditorDiagnosticBuffer.Event
import org.junit.Assert.*
import org.junit.Test

class ProductEditorDiagnosticBufferTest {
    @Test fun offDoesNotConsultClockOrCollect() {
        val buffer = ProductEditorDiagnosticBuffer { error("OFF must not call the clock") }
        Event.entries.forEach(buffer::record)
        assertFalse(buffer.isRecording)
        assertFalse(buffer.faulted)
        assertTrue(buffer.snapshot().isEmpty())
    }

    @Test fun ringKeepsNewestEventsInOrderWithRelativeTimes() {
        var time = 10_000L
        val buffer = ProductEditorDiagnosticBuffer { time++ }
        buffer.start()
        repeat(ProductEditorDiagnosticBuffer.CAPACITY + 17) { index ->
            buffer.record(Event.entries[index % Event.entries.size])
        }
        val saved = buffer.snapshot()
        assertEquals(ProductEditorDiagnosticBuffer.CAPACITY, saved.size)
        assertEquals((18L..145L).toList(), saved.map { it.elapsedNanos })
        assertEquals((17..144).map { Event.entries[it % Event.entries.size] }, saved.map { it.event })
        buffer.record(Event.EDITOR_CLOSED)
        assertEquals(18L, saved.first().elapsedNanos)
        assertEquals(19L, buffer.snapshot().first().elapsedNanos)
    }

    @Test fun stopClearsSessionAndAnExplicitRestartDoesNotRestoreIt() {
        var time = 37L
        val buffer = ProductEditorDiagnosticBuffer { time++ }
        buffer.start()
        buffer.record(Event.EDITOR_OPENED)
        buffer.start()
        assertEquals(listOf(Event.EDITOR_OPENED), buffer.snapshot().map { it.event })
        buffer.stop()
        buffer.record(Event.EDITOR_CLOSED)
        assertFalse(buffer.isRecording)
        assertTrue(buffer.snapshot().isEmpty())
        buffer.start()
        buffer.record(Event.REDO_APPLIED)
        assertEquals(listOf(ProductEditorDiagnosticBuffer.Sample(Event.REDO_APPLIED, 1L)), buffer.snapshot())
    }

    @Test fun recordingFaultDropsSessionAndDoesNotEscapeOrKeepCallingClock() {
        var calls = 0
        val buffer = ProductEditorDiagnosticBuffer {
            if (++calls == 3) error("synthetic recorder failure")
            calls.toLong()
        }
        buffer.start()
        buffer.record(Event.EDITOR_OPENED)
        buffer.record(Event.UNDO_APPLIED)
        assertFalse(buffer.isRecording)
        assertTrue(buffer.faulted)
        assertTrue(buffer.snapshot().isEmpty())
        buffer.start()
        buffer.record(Event.REDO_APPLIED)
        assertEquals(3, calls)
        buffer.stop()
        buffer.start()
        assertFalse(buffer.faulted)
        assertTrue(buffer.isRecording)
    }

    @Test fun startFaultLeavesNoRecordingAndFreshOwnerStartsOff() {
        val buffer = ProductEditorDiagnosticBuffer { error("synthetic startup fault") }
        buffer.start()
        assertFalse(buffer.isRecording)
        assertTrue(buffer.faulted)
        assertTrue(buffer.snapshot().isEmpty())
        val fresh = ProductEditorDiagnosticBuffer()
        assertFalse(fresh.isRecording)
        assertFalse(fresh.faulted)
    }
}
