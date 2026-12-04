package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class FastCameraOpenCacheTest {
    private val rear = FastCameraReopenRoute("0", FastCameraSize(4080, 3060),
        FastCameraZoomState(1f, 0.6f, 10f), true)

    @Test fun onlyAValidatedRecentSetupCanAccelerateSeparateOpens() {
        val cache = FastCameraOpenCache()
        assertNull(cache.get(true, 1000))
        cache.remember(rear, 1000)
        assertSame(rear, cache.get(true, 1001))
        assertSame(rear, cache.get(true, 120_999))
        assertNull(cache.get(true, 121_001))
    }

    @Test fun invalidatedDisabledAndNonMonotonicSetupsAreNotReused() {
        val cache = FastCameraOpenCache()
        cache.remember(rear, 1000)
        assertNull(cache.get(false, 1100))
        assertNull(cache.get(true, 1101))
        cache.remember(rear, 1000)
        assertNull(cache.get(true, 999))
        cache.remember(rear, 1000)
        cache.invalidate()
        assertNull(cache.get(true, 1100))
    }
}
