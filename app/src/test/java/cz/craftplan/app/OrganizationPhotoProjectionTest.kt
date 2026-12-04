package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class OrganizationPhotoProjectionTest {
    private val job = "job"
    private val folder = "folder"
    private fun id(number: Int) = PhotoId(UUID(0L, number.toLong()).toString())

    @Test
    fun largeListsKeepOrderAndStrictlySeparateAllDraftsAndTheCurrentFolder() {
        for (size in listOf(10, 100, 1_000)) {
            val confirmed = (1..size).map(::id).reversed()
            val assignments = confirmed.mapIndexedNotNull { index, photo ->
                when (index % 3) {
                    0 -> photo.name to job
                    1 -> photo.name to folder
                    else -> null
                }
            }.toMap()
            val snapshot = PhotoList(confirmed, emptyList(), placements = assignments)
            val all = snapshot.projectOrganizationPhotos(OrganizationPhotoScope.All)
            assertSame(confirmed, all.visible)
            assertEquals(confirmed, all.eligible.toList())
            assertEquals(confirmed.filterIndexed { index, _ -> index % 3 == 2 },
                snapshot.projectOrganizationPhotos(OrganizationPhotoScope.At(null)).visible)
            val nested = snapshot.projectOrganizationPhotos(OrganizationPhotoScope.At(folder))
            assertEquals(confirmed.filterIndexed { index, _ -> index % 3 == 1 }, nested.visible)
            assertEquals(nested.visible, nested.eligible.toList())
            assertTrue(snapshot.projectOrganizationPhotos(OrganizationPhotoScope.At("missing")).visible.isEmpty())
            assertTrue(snapshot.projectOrganizationPhotos(OrganizationPhotoScope.None).eligible.isEmpty())
            assertEquals(assignments, snapshot.placements)
        }
    }

    @Test
    fun pendingAndRecoveryItemsNeverEnterSelectAllButConfirmedRecoveryRemainsVisible() {
        val safe = id(1)
        val recovering = id(2)
        val pending = id(3)
        val otherJob = id(4)
        val snapshot = PhotoList(listOf(safe, recovering, otherJob),
            listOf(ImportCandidate(pending, "a".repeat(64))), captures = listOf(id(5)),
            confirmedWithRecoverySources = listOf(recovering),
            unconfirmedPublications = listOf(id(6)),
            placements = mapOf(safe.name to job, recovering.name to job, otherJob.name to folder, pending.name to job))
        val view = snapshot.projectOrganizationPhotos(OrganizationPhotoScope.At(job))
        assertEquals(listOf(safe, recovering), view.visible)
        assertEquals(setOf(safe), view.eligible)
        assertEquals(setOf(safe), view.retainSelection(setOf(pending, otherJob, recovering, safe)))
    }

    @Test
    fun afterRefreshAFormerlyUnavailablePhotoMustBeSelectedAgain() {
        val safe = id(1)
        val changing = id(2)
        val snapshot = PhotoList(listOf(safe, changing), emptyList())
        val before = snapshot.projectOrganizationPhotos(OrganizationPhotoScope.At(null))
        val pending = snapshot.copy(confirmedWithRecoverySources = listOf(changing))
            .projectOrganizationPhotos(OrganizationPhotoScope.At(null))
        val after = snapshot.projectOrganizationPhotos(OrganizationPhotoScope.At(null))
        val retained = pending.retainSelection(before.eligible)
        assertEquals(setOf(safe), retained)
        assertEquals(setOf(safe), after.retainSelection(retained))
        assertEquals(setOf(safe, changing), after.eligible)
    }
}
