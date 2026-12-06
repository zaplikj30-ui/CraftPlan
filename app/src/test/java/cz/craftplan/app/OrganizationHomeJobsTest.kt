package cz.craftplan.app

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class OrganizationHomeJobsTest {
    private fun node(id: String, kind: OrganizationKind, parent: String? = null, created: Long = 0, name: String? = id) =
        OrganizationNode(id, parent, kind.code, name, null, null, created)

    @Test
    fun cardsShowThreeLatestJobsAndCountOnlyActiveConfirmedContents() {
        val customer = node("customer", OrganizationKind.CUSTOMER)
        val jobs = (1..4).map { node("job$it", OrganizationKind.JOB, customer.id, it.toLong()) }
        val visible = jobs.last()
        val folder = node("folder", OrganizationKind.FOLDER, visible.id)
        val nested = node("nested", OrganizationKind.FOLDER, folder.id)
        val invalid = node("invalid", OrganizationKind.FOLDER, "unknown")
        val loop = node("loop", OrganizationKind.FOLDER, "loop")
        val confirmed = List(5) { PhotoId(UUID.randomUUID().toString()) }
        val pending = PhotoId(UUID.randomUUID().toString())
        val photos = PhotoList(confirmed = confirmed, pending = emptyList(),
            placements = mapOf(confirmed[0].name to visible.id, confirmed[1].name to nested.id,
                confirmed[2].name to customer.id, confirmed[3].name to "hidden-folder",
                confirmed[4].name to invalid.id, pending.name to folder.id))
        val cards = projectHomeJobs(listOf(customer, folder, nested, invalid, loop) + jobs, photos)
        assertEquals(listOf("job4", "job3", "job2"), cards.map { it.job.id })
        assertEquals(listOf(2, 0, 0), cards.map { it.folderCount })
        assertEquals(listOf(2, 0, 0), cards.map { it.photoCount })
    }

    @Test
    fun searchMatchesCustomerNamesWithoutOfferingJobsAsCustomers() {
        val customer = node("customer", OrganizationKind.CUSTOMER, name = "Jan Novák")
        val other = node("other", OrganizationKind.CUSTOMER, name = "Pavla")
        val job = node("job", OrganizationKind.JOB, customer.id, name = "Jan Novák")
        val nodes = listOf(customer, job, other)
        assertEquals(listOf(customer, other), filterOrganizationCustomers(nodes, " "))
        assertEquals(listOf(customer), filterOrganizationCustomers(nodes, "  NOVÁK "))
        assertEquals(emptyList<OrganizationNode>(), filterOrganizationCustomers(nodes, "missing"))
    }
}
