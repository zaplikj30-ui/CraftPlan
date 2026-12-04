package cz.craftplan.app

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class TransientDimensionsTest {
    private val ordinary = PhotoId("5d4f8ad7-a760-47d1-a0cf-30cecb13a0c0")

    @Test
    fun transientFixturesHaveCorrectOwnerAndNeverUseLegacyNamespace() {
        for (owner in listOf(ordinary, PhotoId.SYNTHETIC_WORKBENCH)) {
            val first = SyntheticDimensions.generateTransient(owner, 200)
            val second = SyntheticDimensions.generateTransient(owner, 200)
            assertEquals(first, second)
            assertEquals(UUID.fromString("43505354-5245-0354-0000-000000000000"), first.first().id)
            assertEquals(UUID.fromString("43505354-5245-0354-0000-0000000000c7"), first.last().id)
            assertEquals(200, first.map { it.id }.toSet().size)
            assertTrue(first.all { it.photoId == owner && DimensionIdentity.isTransient(it) && !DimensionIdentity.isPersistentSynthetic(it) })
            val scene = DimensionScene(photoId = owner).prepareSingle()
            assertEquals(scene, scene.create(first.first()))
            assertTrue(scene.dimensions.isEmpty())
            if (owner == PhotoId.SYNTHETIC_WORKBENCH) {
                var rejected = false
                try { scene.replaceSynthetic(first) }
                catch (_: IllegalArgumentException) { rejected = true }
                assertTrue(rejected)
            }
        }
    }

    @Test
    fun arbitraryCountAndCancellation() {
        assertEquals(201, SyntheticDimensions.generateTransient(ordinary, 201).size)
        var calls = 0
        var canceled = false
        try {
            SyntheticDimensions.generateTransient(ordinary, 10_000) {
                if (++calls == 5) throw java.util.concurrent.CancellationException()
            }
        } catch (_: java.util.concurrent.CancellationException) { canceled = true }
        assertTrue(canceled)
        assertEquals(5, calls)
        for (count in listOf(0, 10_001, Int.MAX_VALUE)) {
            var rejected = false
            try { SyntheticDimensions.generateTransient(ordinary, count) }
            catch (_: IllegalArgumentException) { rejected = true }
            assertTrue(rejected)
        }
    }
}
