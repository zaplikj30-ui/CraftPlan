package cz.craftplan.app

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class CameraSeriesSessionTest {
    @Test
    fun onlyCurrentAttemptCanArmContinuationAndOnlyOnce() {
        val series = CameraSeriesSession(PhotoCamera.PHONE)
        val a = id()
        val b = id()
        series.bind(a)
        assertFalse(series.confirm(b))
        assertTrue(series.matches(a))
        assertFalse(series.take(PhotoCamera.PHONE))
        assertTrue(series.confirm(a))
        assertFalse(series.confirm(a))
        assertFalse(series.take(PhotoCamera.CRAFTPLAN))
        assertTrue(series.take(PhotoCamera.PHONE))
        assertFalse(series.take(PhotoCamera.PHONE))
        series.bind(b)
        assertFalse(series.matches(a))
        assertTrue(series.matches(b))
    }

    @Test
    fun retakeMovesMembershipAndOldSessionCannotAcknowledgeReplacement() {
        val original = CameraSeriesSession(PhotoCamera.CRAFTPLAN)
        val a = id()
        val retake = id()
        original.bind(a)
        original.bind(retake)
        assertFalse(original.confirm(a))
        val replacement = CameraSeriesSession(PhotoCamera.CRAFTPLAN)
        replacement.bind(id())
        assertFalse(replacement.confirm(retake))
        assertFalse(replacement.take(PhotoCamera.CRAFTPLAN))
        assertTrue(original.confirm(retake))
    }

    @Test
    fun retryRetainsTheFirstChoiceOnlyForTheCurrentAttempt() {
        val series = CameraSeriesSession(PhotoCamera.PHONE)
        val finishing = id()
        val replacement = id()
        series.bind(finishing)
        assertNull(series.saveIntent(replacement, true))
        assertEquals(false, series.saveIntent(finishing, false))
        assertEquals(false, series.saveIntent(finishing, true))
        series.bind(replacement)
        assertNull(series.saveIntent(finishing, false))
        assertEquals(true, series.saveIntent(replacement, true))
        assertEquals(true, series.saveIntent(replacement, false))
        assertTrue(series.confirm(replacement))
        assertNull(series.saveIntent(replacement, true))
        assertTrue(series.take(PhotoCamera.PHONE))
    }

    private fun id() = PhotoId(UUID.randomUUID().toString())
}
