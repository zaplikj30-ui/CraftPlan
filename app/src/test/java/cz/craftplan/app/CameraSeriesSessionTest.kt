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
        assertNull(series.saveIntent(replacement, true, retryingConfirmation = false))
        assertEquals(false, series.saveIntent(finishing, false, retryingConfirmation = false))
        assertEquals(false, series.saveIntent(finishing, true, retryingConfirmation = true))
        series.bind(replacement)
        assertNull(series.saveIntent(finishing, false, retryingConfirmation = false))
        assertEquals(true, series.saveIntent(replacement, true, retryingConfirmation = false))
        assertEquals(true, series.saveIntent(replacement, false, retryingConfirmation = true))
        assertTrue(series.confirm(replacement))
        assertNull(series.saveIntent(replacement, true, retryingConfirmation = true))
        assertTrue(series.take(PhotoCamera.PHONE))
    }

    @Test
    fun definiteFailureAllowsFreshChoiceButAnUncertainRetryKeepsIt() {
        val series = CameraSeriesSession(PhotoCamera.PHONE)
        val shot = id()
        series.bind(shot)
        assertEquals(true, series.saveIntent(shot, true, retryingConfirmation = false))

        // No publication evidence: the UI once again offers two explicit actions.
        assertEquals(false, series.saveIntent(shot, false, retryingConfirmation = false))

        // Publication now uncertain: the generic retry must keep the new finish intent.
        assertEquals(false, series.saveIntent(shot, true, retryingConfirmation = true))
    }

    private fun id() = PhotoId(UUID.randomUUID().toString())
}
