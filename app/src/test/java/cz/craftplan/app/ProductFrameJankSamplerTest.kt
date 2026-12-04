package cz.craftplan.app

import cz.craftplan.app.ProductEditorDiagnosticBuffer.Event
import cz.craftplan.app.ProductFrameJankSampler.Gesture
import org.junit.Assert.*
import org.junit.Test

class ProductFrameJankSamplerTest {
    private fun ms(value: Long) = value * 1_000_000
    private fun ProductFrameJankSampler.frame(time: Long, elapsed: Long = 33,
        budget: Long = 16, first: Boolean = false) = onFrame(ms(time), ms(elapsed), ms(budget), first)

    @Test fun recordsOnlyKnownSlowFramesWithRecentActualActivity() {
        val sampler = ProductFrameJankSampler(ms(100))
        sampler.markGesture(Gesture.PAN, ms(114))
        assertNull(sampler.frame(99))
        assertNull(sampler.frame(110, elapsed = 14))
        assertNull(sampler.frame(111, budget = -1))
        assertNull(sampler.frame(112, first = true))
        assertEquals(Event.FRAME_LATE_PAN, sampler.frame(113))
        assertNull(sampler.frame(115))
        assertNull(sampler.frame(210))
        sampler.markGesture(Gesture.ZOOM, ms(240))
        assertEquals(Event.FRAME_LATE_ZOOM, sampler.frame(242))
    }

    @Test fun ambiguousGestureAndLaterUnrelatedActivityAreNotAttributed() {
        val sampler = ProductFrameJankSampler(ms(100))
        sampler.markGesture(Gesture.PAN, ms(200))
        sampler.markGesture(Gesture.ZOOM, ms(220))
        assertNull(sampler.frame(219))
        assertNull(sampler.frame(255, elapsed = 145, budget = 8))
        sampler.markGesture(Gesture.PAN, ms(392))
        assertNull(sampler.frame(315, elapsed = 200))
        assertEquals(Event.FRAME_LATE_PAN, sampler.frame(389))
    }

    @Test fun savingUsesObservedIntervalButDoesNotOverrideRealGesture() {
        val sampler = ProductFrameJankSampler(ms(100))
        sampler.markSaving(true, ms(140))
        sampler.markGesture(Gesture.PAN, ms(159))
        assertEquals(Event.FRAME_LATE_PAN, sampler.frame(160))
        assertEquals(Event.FRAME_LATE_DURING_SAVE, sampler.frame(204))
        sampler.markSaving(false, ms(225))
        assertNull(sampler.frame(226))
        sampler.markSaving(true, ms(474))
        assertEquals(Event.FRAME_LATE_DURING_SAVE, sampler.frame(475))
    }

    @Test fun confirmedHistoryOrdersSamplesByVsyncNotCallbackDelivery() {
        var clock = ms(100)
        val buffer = ProductEditorDiagnosticBuffer { clock }
        buffer.start()
        clock = ms(250)
        buffer.record(Event.UNDO_APPLIED)
        buffer.record(Event.FRAME_LATE_PAN, ms(180))
        assertEquals(listOf(Event.FRAME_LATE_PAN, Event.UNDO_APPLIED),
            buffer.capture()!!.samples.map { it.event })
        assertEquals(listOf(ms(80), ms(150)), buffer.capture()!!.samples.map { it.elapsedNanos })
    }
}
