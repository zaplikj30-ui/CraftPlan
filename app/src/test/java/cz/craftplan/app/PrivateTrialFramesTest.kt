package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class PrivateTrialFramesTest {
    @Test fun pairsOnlySameTimestampAndSelectsLatestUsableFrameAlreadyAvailableAtPress() {
        val closed = mutableListOf<String>()
        val frames = PrivateTrialFrames<String, Int>(3, closed::add)
        frames.offerImage(100, "one", 200)
        frames.offerResult(101, 2, 201)
        assertFalse(frames.hasPair)
        frames.offerResult(100, 1, 202)
        frames.offerImage(101, "two", 205)
        frames.offerImage(102, "future", 210)
        frames.offerResult(102, 3, 210)
        assertEquals("two", frames.takeAt(206, 40, false)?.image)
        assertEquals("one", frames.takeAt(206, 40, false)?.image)
        assertNull(frames.takeAt(206, 40, false))
        frames.clear()
        assertEquals(listOf("future"), closed)
    }

    @Test fun rejectsStaleAndFutureSensorFramesWhenClocksMatch() {
        val frames = PrivateTrialFrames<String, Int>(3) {}
        for (sensor in listOf(20L, 95L, 110L)) {
            frames.offerResult(sensor, 3, 96)
            frames.offerImage(sensor, sensor.toString(), 97)
        }
        assertEquals("95", frames.takeAt(100, 20, true)?.image)
        assertNull(frames.takeAt(100, 20, true))
    }

    @Test fun outstandingImagesAreBoundedAndClosingIsIdempotent() {
        val closed = mutableListOf<String>()
        val frames = PrivateTrialFrames<String, Int>(2, closed::add)
        for (i in 1L..8L) frames.offerImage(i, i.toString(), i)
        assertEquals((1L..6L).map(Long::toString), closed)
        frames.clear()
        frames.clear()
        assertEquals((1L..8L).map(Long::toString), closed)
    }
}
