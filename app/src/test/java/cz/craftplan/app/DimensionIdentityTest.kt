package cz.craftplan.app

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class DimensionIdentityTest {
    @Test
    fun legacyBatchSurvivesPersistenceButTransientIdsCannotEnterScene() {
        val workbench = PhotoId.SYNTHETIC_WORKBENCH
        val legacy = PhotoDimension(UUID.fromString("43505354-5245-0353-0000-000000000001"),
            workbench, PhotoAnchor(0f, 0f), PhotoAnchor(1f, 1f)).withManualLength("1/3 in")
        val fixture = legacy.copy(id = UUID.fromString("43505354-5245-0354-0000-000000000001"))
        val scene = DimensionScene().prepareSingle()
        assertTrue(DimensionIdentity.isPersistentSynthetic(legacy))
        assertTrue(DimensionIdentity.isTransient(fixture))
        assertFalse(DimensionIdentity.isPersistentSynthetic(fixture))
        assertEquals(scene, scene.create(fixture))
        assertThrows(IllegalArgumentException::class.java) { scene.replaceSynthetic(listOf(fixture)) }
        val snapshot = DocumentSnapshot(scene.replaceSynthetic(listOf(legacy)).dimensions, showNotes = true)
        assertEquals(snapshot, SnapshotCodec.decode(SnapshotCodec.encode(snapshot)))
    }
}
