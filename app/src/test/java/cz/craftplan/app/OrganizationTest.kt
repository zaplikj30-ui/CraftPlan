package cz.craftplan.app

import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OrganizationTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun onlyExactlyMatchingScopeCanSeeAPublishedPhoto() {
        val old = PhotoId(UUID.randomUUID().toString())
        val recent = PhotoId(UUID.randomUUID().toString())
        val customer = PhotoId(UUID.randomUUID().toString())
        val job = PhotoId(UUID.randomUUID().toString())
        val nested = PhotoId(UUID.randomUUID().toString())
        val pending = PhotoId(UUID.randomUUID().toString())
        val photos = PhotoList(
            confirmed = listOf(old, recent, customer, job, nested), pending = emptyList(),
            placements = mapOf(customer.name to "customer", job.name to "job",
                nested.name to "folder", pending.name to "folder"),
        )
        assertEquals(listOf(old, recent), photos.inOrganization(null))
        assertEquals(listOf(customer), photos.inOrganization("customer"))
        assertEquals(listOf(job), photos.inOrganization("job"))
        assertEquals(listOf(nested), photos.inOrganization("folder"))
        assertTrue(photos.inOrganization("other").isEmpty())
    }

    @Test
    fun addMenuKeepsPrimaryActionsInOrderAndOnlyOffersValidCreation() {
        val acquisition = listOf(OrganizationAction.SHOOT, OrganizationAction.SERIES, OrganizationAction.IMPORT)
        assertEquals(acquisition + OrganizationAction.JOB, organizationActions(null))
        assertEquals(acquisition + OrganizationAction.JOB, organizationActions(OrganizationKind.CUSTOMER))
        assertEquals(acquisition + OrganizationAction.FOLDER, organizationActions(OrganizationKind.JOB))
        assertEquals(acquisition + OrganizationAction.FOLDER, organizationActions(OrganizationKind.FOLDER))
    }

    @Test
    fun hierarchyDoesNotAcceptJobsUnderTheWrongKindOrOrphanFolders() {
        val (customer, job, folder) = OrganizationKind.entries
        val allowed = mapOf(customer to setOf(null), job to setOf(customer), folder to setOf(job, folder))
        for (child in OrganizationKind.entries) {
            for (parent in OrganizationKind.entries + listOf(null)) {
                assertEquals(parent in allowed.getValue(child), child.allowsParent(parent))
            }
        }
        assertTrue(OrganizationAction.JOB in organizationActions(customer))
        assertFalse(OrganizationAction.FOLDER in organizationActions(customer))
        assertTrue(OrganizationAction.FOLDER in organizationActions(job))
        assertFalse(OrganizationAction.JOB in organizationActions(folder))
    }

    @Test
    fun refusingDestinationDoesNotConsumeInputOrCreateACapture() = runBlocking {
        val directory = folder.newFolder()
        val transactions = TestDocumentTransactions()
        val imports = PhotoImports(directory, {}, ImportStaging(directory, {}, File::renameToChecked),
            transactions, TestCatalog(transactions)) { _, _ -> error("Should not publish") }
        var inputRead = false
        val input = object : java.io.InputStream() {
            override fun read(): Int {
                inputRead = true
                return -1
            }
        }
        assertTrue(runCatching { imports.receiveInto(input, null, PhotoQuality.FULL, "no-store") }.isFailure)
        assertFalse(inputRead)
        assertTrue(runCatching { imports.beginCaptureIn(PhotoQuality.FULL, "no-store") }.isFailure)
        assertTrue(imports.list().captures.isEmpty())
        assertTrue(imports.list().pending.isEmpty())
    }
}

private fun File.renameToChecked(destination: File) { check(renameTo(destination)) }
