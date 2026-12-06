package cz.craftplan.app

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class OrganizationPhotoMoveTest {
    private val a = PhotoId(UUID.randomUUID().toString())
    private val b = PhotoId(UUID.randomUUID().toString())
    private val c = PhotoId(UUID.randomUUID().toString())

    @Test fun moveIncludesLooseAndAlreadyPlacedPhotosWithoutRewritingTheTarget() {
        val batch = mapOf(a to null, b to "source", c to "destination")
        assertEquals(setOf(a, b), planPhotoMove(batch, batch, "destination"))
    }

    @Test fun completedMoveCanBeRetriedWithoutAnotherWrite() {
        assertTrue(planPhotoMove(mapOf(a to null, b to "source"),
            mapOf(a to "destination", b to "destination"), "destination").isEmpty())
    }

    @Test fun staleOrIncompleteBatchIsRejectedAsAWhole() {
        val expected = mapOf(a to null, b to "source")
        assertThrows(DocumentConflict::class.java) {
            planPhotoMove(expected, mapOf(a to "destination", b to "source"), "destination")
        }
        assertThrows(IllegalArgumentException::class.java) {
            planPhotoMove(expected, mapOf(a to null), "destination")
        }
    }

    @Test fun selectionOnlyTogglesEligiblePhotosAndDropsStaleIds() {
        val visible = setOf(a, b)
        assertEquals(setOf(a, b), toggleVisiblePhotoSelection(setOf(a, c), b, visible))
        assertEquals(setOf(a), toggleVisiblePhotoSelection(setOf(a, c), c, visible))
        assertTrue(toggleVisiblePhotoSelection(setOf(a), a, visible).isEmpty())
    }
    @Test fun destinationLabelsHaveCompleteUnambiguousHierarchy() {
        fun node(id: String, parent: String?, kind: OrganizationKind) =
            OrganizationNode(id, parent, kind.code, "Stejný název", null, null, 0)
        val customer = node("customer", null, OrganizationKind.CUSTOMER)
        val job = node("job", customer.id, OrganizationKind.JOB)
        val folder = node("folder", job.id, OrganizationKind.FOLDER)
        val broken = node("broken", "missing", OrganizationKind.FOLDER)
        val cycle = node("cycle", "cycle", OrganizationKind.FOLDER)
        val invalidCustomer = node("invalidCustomer", job.id, OrganizationKind.CUSTOMER)
        val nodes = listOf(customer, job, folder, broken, cycle, invalidCustomer)
        assertTrue(customer.acceptsPhotoTransfer())
        assertFalse(invalidCustomer.acceptsPhotoTransfer())
        assertEquals(listOf(listOf(customer), listOf(customer, job), listOf(customer, job, folder)),
            photoDestinationPaths(nodes))
    }
    @Test fun noDestinationIsNotReportedWhileLoadingOrAfterReadFailure() {
        assertEquals(OrganizationDestinationAvailability.LOADING,
            organizationDestinationAvailability(null, false, emptyList()))
        assertEquals(OrganizationDestinationAvailability.FAILED,
            organizationDestinationAvailability(null, true, emptyList()))
        assertEquals(OrganizationDestinationAvailability.FAILED,
            organizationDestinationAvailability(emptyList(), true, emptyList()))
        val customer = OrganizationNode("customer", null, OrganizationKind.CUSTOMER.code, null, null, null, 0)
        val job = OrganizationNode("job", customer.id, OrganizationKind.JOB.code, null, null, null, 0)
        val folder = OrganizationNode("folder", job.id, OrganizationKind.FOLDER.code, null, null, null, 0)
        val customerOnly = listOf(customer)
        val withJobAndFolder = listOf(customer, job, folder)
        assertEquals(OrganizationDestinationAvailability.EMPTY,
            organizationDestinationAvailability(emptyList(), false, emptyList()))
        assertEquals(OrganizationDestinationAvailability.AVAILABLE,
            organizationDestinationAvailability(customerOnly, false, photoDestinationPaths(customerOnly)))
        assertEquals(OrganizationDestinationAvailability.AVAILABLE,
            organizationDestinationAvailability(withJobAndFolder, false, photoDestinationPaths(withJobAndFolder)))
    }
}
