package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class MsdfMeshCacheTest {
    @Test
    fun distinguishesMeshRejectionReasonsWithoutChangingCachePolicy() {
        val cache = MsdfMeshCache<String>(byteLimit = 10, creationsPerFrame = 1)
        cache.beginFrame()
        assertNull(cache.getOrCreate("oversized", 11) { error("Too large") })
        assertEquals(MsdfDrawOutcome.MESH_TOO_LARGE, cache.lastRejection)
        assertEquals("hot", cache.getOrCreate("hot", 10) { "hot" })
        assertNull(cache.lastRejection)
        assertNull(cache.getOrCreate("overflow", 1) { error("Hot set") })
        assertEquals(MsdfDrawOutcome.MESH_HOT_SET, cache.lastRejection)
        cache.beginFrame()
        assertNull(cache.getOrCreate("next", 10) { error("Cooldown") })
        assertEquals(MsdfDrawOutcome.MESH_COOLDOWN, cache.lastRejection)
        cache.beginFrame()
        assertNull(cache.getOrCreate("next", 1) { null })
        assertEquals(MsdfDrawOutcome.MESH_BUILD_UNAVAILABLE, cache.lastRejection)
        assertNull(cache.getOrCreate("next", 1) { error("Frame limit") })
        assertEquals(MsdfDrawOutcome.MESH_FRAME_LIMIT, cache.lastRejection)
        assertEquals(10, cache.bytes)
        cache.clear()
        assertNull(cache.lastRejection)
    }

    @Test
    fun accountsForMixedWeightsAndEvictsLeastRecentlyUsed() {
        val cache = MsdfMeshCache<String>(byteLimit = 12)
        cache.beginFrame()
        cache.getOrCreate("a", 4) { "a" }
        cache.getOrCreate("b", 5) { "b" }
        cache.getOrCreate("c", 3) { "c" }
        assertEquals("a", cache["a"])
        repeat(2) { cache.beginFrame() }
        assertEquals("d", cache.getOrCreate("d", 5) { "d" })
        assertNull(cache["b"])
        assertEquals("c", cache["c"])
        assertEquals("a", cache["a"])
        assertEquals(12, cache.bytes)
    }

    @Test
    fun allowsMoreThan512DistinctLabelsWithinEightMiB() {
        val cache = MsdfMeshCache<Int>()
        var builds = 0
        repeat(40) { frame ->
            cache.beginFrame()
            repeat(20) { index ->
                val label = frame * 20 + index
                assertEquals(label, cache.getOrCreate(label.toString(), 10_000) { builds++; label })
            }
        }
        assertEquals(800, cache.size)
        assertEquals(8_000_000, cache.bytes)
        cache.beginFrame()
        repeat(800) { label ->
            assertEquals(label, cache.getOrCreate(label.toString(), 10_000) { error("Repeated allocation") })
        }
        assertEquals(800, builds)
        repeat(2) { cache.beginFrame() }
        assertEquals(801, cache.getOrCreate("next", 512 * 1024) { 801 })
        assertTrue(cache.bytes <= 8 * 1024 * 1024)
        assertNull(cache["0"])
        assertEquals(799, cache["799"])
    }

    @Test
    fun protectsActiveWorkingSetAndReportsOnlyActionableRetries() {
        val cache = MsdfMeshCache<String>(byteLimit = 10)
        cache.beginFrame()
        cache.getOrCreate("hot", 10) { "hot" }
        repeat(4) {
            assertNull(cache.getOrCreate("overflow", 1) { error("Hot cache must not churn") })
            assertFalse(cache.needsAnotherFrame)
            cache.beginFrame()
            assertEquals("hot", cache["hot"])
        }
        cache.beginFrame()
        assertNull(cache.getOrCreate("new viewport", 10) { error("Allow one frame cooldown") })
        assertTrue(cache.needsAnotherFrame)
        cache.beginFrame()
        assertEquals("new", cache.getOrCreate("new viewport", 10) { "new" })
        assertNull(cache["hot"])
        assertEquals(10, cache.bytes)
    }

    @Test
    fun missBeforeHotHitDoesNotKeepRedrawing() {
        val cache = MsdfMeshCache<String>(byteLimit = 10)
        cache.beginFrame()
        cache.getOrCreate("hot", 10) { "hot" }
        repeat(5) {
            cache.beginFrame()
            assertNull(cache.getOrCreate("overflow", 1) { error("Hot cache must not churn") })
            assertEquals("hot", cache["hot"])
            assertFalse(cache.needsAnotherFrame)
        }
    }

    @Test
    fun rateLimitsColdDrawWithoutRebuildingHits() {
        val cache = MsdfMeshCache<String>(creationsPerFrame = 2)
        cache.beginFrame()
        cache.getOrCreate("a", 1) { "a" }
        cache.getOrCreate("b", 1) { "b" }
        assertEquals("a", cache.getOrCreate("a", 1) { error("Cached") })
        assertNull(cache.getOrCreate("c", 1) { error("Rate limited") })
        assertTrue(cache.needsAnotherFrame)
        cache.beginFrame()
        assertFalse(cache.needsAnotherFrame)
        assertEquals("c", cache.getOrCreate("c", 1) { "c" })
    }

    @Test
    fun fallbackPreservesCachedDataAndClearReleasesSession() {
        val cache = MsdfMeshCache<String>(byteLimit = 10)
        cache.beginFrame()
        cache.getOrCreate("kept", 8) { "fixture" }
        repeat(2) { cache.beginFrame() }
        assertNull(cache.getOrCreate("oversized", 11) { error("Out of budget") })
        assertNull(cache.getOrCreate("unavailable", 10) { null })
        assertEquals(8, cache.bytes)
        assertEquals("fixture", cache["kept"])
        cache.clear()
        assertEquals(0, cache.size)
        assertEquals(0, cache.bytes)
        assertNull(cache["kept"])
        assertFalse(cache.needsAnotherFrame)
        assertEquals("next", cache.getOrCreate("kept", 10) { "next" })
    }
}
