package cz.craftplan.app

import cz.craftplan.app.ProductEditorDiagnosticBuffer.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductEditorDiagnosticSessionTest {
    @Test fun requiresExplicitOptInAndVisibleForegroundEditor() {
        var clockCalls = 0L
        val buffer = ProductEditorDiagnosticBuffer { clockCalls++ }
        val session = ProductEditorDiagnosticSession(buffer)
        session.setForeground(true)
        session.setEditorVisible(true)
        session.record(Event.UNDO_APPLIED)
        assertFalse(session.enabled)
        assertFalse(session.recording)
        assertEquals(0L, clockCalls)
        session.setEditorVisible(false)
        session.setEnabled(true)
        assertEquals(0L, clockCalls)
        session.setEditorVisible(true)
        session.record(Event.UNDO_APPLIED)
        assertEquals(listOf(Event.EDITOR_OPENED, Event.UNDO_APPLIED), buffer.snapshot().map { it.event })
        session.setForeground(false)
        session.record(Event.REDO_APPLIED)
        assertFalse(session.recording)
        assertTrue(buffer.snapshot().isEmpty())
        session.setForeground(true)
        assertEquals(listOf(Event.EDITOR_OPENED), buffer.snapshot().map { it.event })
        session.setEnabled(false)
        assertTrue(buffer.snapshot().isEmpty())
    }

    @Test fun faultCannotAutoRestartOnLifecycleTransition() {
        var reads = 0
        val buffer = ProductEditorDiagnosticBuffer {
            if (++reads == 3) error("synthetic capture fault")
            reads.toLong()
        }
        val session = ProductEditorDiagnosticSession(buffer)
        session.setForeground(true)
        session.setEditorVisible(true)
        session.setEnabled(true)
        session.record(Event.UNDO_APPLIED)
        assertTrue(session.faulted)
        assertFalse(session.recording)
        session.setForeground(false)
        session.setForeground(true)
        session.setEditorVisible(false)
        session.setEditorVisible(true)
        assertEquals(3, reads)
        session.setEnabled(false)
        session.setEnabled(true)
        assertFalse(session.faulted)
        assertTrue(session.recording)
    }

    @Test fun freshProcessDoesNotResumeAnOptedInSession() {
        val active = ProductEditorDiagnosticSession()
        active.setForeground(true)
        active.setEditorVisible(true)
        active.setEnabled(true)
        assertTrue(active.recording)
        val fresh = ProductEditorDiagnosticSession()
        fresh.setForeground(true)
        fresh.setEditorVisible(true)
        assertFalse(fresh.recording)
    }
}
