package cz.craftplan.app

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class OrganizationPhotoCopyPlanTest {
    private fun id() = UUID.randomUUID().toString()

    private fun document(node: String?): BackupDocument {
        val photo = StoredPhoto.synthetic.copy(id = PhotoId(id()), mediaId = UUID.randomUUID())
        val dim = PhotoDimension(UUID.randomUUID(), photo.id, PhotoAnchor(.1f, .2f),
            PhotoAnchor(.8f, .9f), note = "Přesné", labelT = .25f).withManualLength("1/3 in")
        val version = id()
        val previous = id()
        val current = id()
        val old = SnapshotCodec.encode(DocumentSnapshot(listOf(dim), false, photo))
        val new = SnapshotCodec.encode(DocumentSnapshot(listOf(dim.copy(note = "Nová poznámka")), true, photo))
        return BackupDocument(DocumentHead(photo.id.name, version, current, previous), node, listOf(
            DocumentRevision(current, photo.id.name, version, previous, id(), 2, sha256(new), new),
            DocumentRevision(previous, photo.id.name, version, null, id(), 1, sha256(old), old),
        ))
    }

    private fun job() = OrganizationNode(id(), id(), OrganizationKind.JOB.code, "Cvičná", null, null, 0)

    @Test
    fun copyUsesExistingDestinationAndRemapsHistoryWithoutChangingOriginals() {
        val fromFolder = id()
        val old = listOf(document(fromFolder), document(null))
        val originalBytes = old.map { it.revisions.map { row -> row.snapshot.copyOf() } }
        val destination = job()
        val plan = planOrganizationPhotoCopy(old, destination)
        assertEquals(destination.id, plan.destination)
        assertEquals(2, plan.photos.size)
        val newDocuments = plan.photos.map { it.target.head.documentId }.toSet()
        assertEquals(2, newDocuments.size)
        assertTrue(newDocuments.intersect(old.map { it.head.documentId }.toSet()).isEmpty())

        for ((i, copy) in plan.photos.withIndex()) {
            assertEquals(old[i], copy.source)
            assertEquals(destination.id, copy.target.nodeId)
            assertNotEquals(copy.sourcePhoto.mediaId, copy.targetPhoto.mediaId)
            assertEquals(copy.sourcePhoto.copy(id = copy.targetPhoto.id, mediaId = copy.targetPhoto.mediaId), copy.targetPhoto)
            assertEquals(copy.target.revisions.first().revisionId, copy.target.head.revisionId)
            assertEquals(copy.target.revisions.last().revisionId, copy.target.revisions.first().previousRevisionId)
            assertNotEquals(copy.source.head.storageGeneration, copy.target.head.storageGeneration)
            val identities = mutableSetOf<UUID>()
            for ((j, pair) in copy.source.revisions.zip(copy.target.revisions).withIndex()) {
                val (sourceRev, targetRev) = pair
                assertArrayEquals(originalBytes[i][j], sourceRev.snapshot)
                assertNotEquals(sourceRev.revisionId, targetRev.revisionId)
                assertNotEquals(sourceRev.saveOperationId, targetRev.saveOperationId)
                val before = SnapshotCodec.decode(sourceRev.snapshot)
                val after = SnapshotCodec.decode(targetRev.snapshot)
                val newDimension = after.dimensions.single()
                identities += newDimension.id
                assertNotEquals(before.dimensions.single().id, newDimension.id)
                assertEquals(copy.targetPhoto.id, newDimension.photoId)
                assertEquals(before.dimensions.single().copy(id = newDimension.id, photoId = copy.targetPhoto.id), newDimension)
                assertEquals(before.showNotes, after.showNotes)
            }
            assertEquals(1, identities.size)
        }
    }

    @Test
    fun pinnedOperationRebuildsTheSameHistoryAndTargetIdentitiesInAnySelectionOrder() {
        val sources = listOf(document(id()), document(null))
        val destination = job()
        val previous = planOrganizationPhotoCopy(sources, destination)
        val stored = OrganizationPhotoCopyIntentCodec.encode(previous.intent)
        val recovered = OrganizationPhotoCopyIntentCodec.decode(stored)
        assertArrayEquals(stored, OrganizationPhotoCopyIntentCodec.encode(recovered))
        val again = planOrganizationPhotoCopy(recovered, sources.reversed(), destination)
        assertEquals(previous.intent, again.intent)
        assertEquals(previous.photos.size, again.photos.size)
        val copyBySource = again.photos.associateBy { it.source.head.documentId }
        for (original in previous.photos) {
            val rebuilt = copyBySource.getValue(original.source.head.documentId)
            assertEquals(original.target.head, rebuilt.target.head)
            assertEquals(original.targetPhoto, rebuilt.targetPhoto)
            for ((before, after) in original.target.revisions.zip(rebuilt.target.revisions)) {
                assertEquals(before.copy(snapshot = after.snapshot), after)
                assertArrayEquals(before.snapshot, after.snapshot)
            }
        }
        val fresh = planOrganizationPhotoCopy(sources, destination)
        assertTrue(previous.photos.map { it.target.head.documentId }.toSet()
            .intersect(fresh.photos.map { it.target.head.documentId }.toSet()).isEmpty())
    }

    @Test
    fun aRebuiltIntentNeverSubstitutesNewPlacementOrDestination() {
        val initial = document(id())
        val destination = job()
        val old = planOrganizationPhotoCopy(listOf(initial), destination)
        assertThrows(PhotoCopyConflict::class.java) {
            planOrganizationPhotoCopy(old.intent, listOf(initial.copy(nodeId = id())), destination)
        }
        assertThrows(PhotoCopyConflict::class.java) {
            planOrganizationPhotoCopy(old.intent, listOf(initial), destination.copy(id = id()))
        }
        assertThrows(PhotoCopyConflict::class.java) {
            val changedHead = initial.head.copy(storageGeneration = id())
            planOrganizationPhotoCopy(old.intent, listOf(initial.copy(head = changedHead)), destination)
        }
    }

    @Test
    fun copyRequestCodecRejectsCorruptOrUncanonicalReservations() {
        val intent = planOrganizationPhotoCopy(listOf(document(id()), document(null)), job()).intent
        val encoded = OrganizationPhotoCopyIntentCodec.encode(intent)
        val unsupported = encoded.copyOf().apply { this[7] = 2 }
        assertThrows(IllegalArgumentException::class.java) { OrganizationPhotoCopyIntentCodec.decode(unsupported) }
        assertThrows(IllegalArgumentException::class.java) { OrganizationPhotoCopyIntentCodec.decode(encoded + byteArrayOf(0)) }
        assertThrows(java.io.EOFException::class.java) { OrganizationPhotoCopyIntentCodec.decode(encoded.copyOf(encoded.size - 1)) }
        assertThrows(IllegalArgumentException::class.java) {
            OrganizationPhotoCopyIntentCodec.encode(intent.copy(sources = intent.sources.reversed()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OrganizationPhotoCopyIntentCodec.encode(intent.copy(sources = intent.sources + intent.sources.last()))
        }
    }

    @Test
    fun malformedSourcesAndNonDestinationDoNotProduceACopyPlan() {
        val valid = document(id())
        val destination = job()
        assertThrows(IllegalArgumentException::class.java) {
            planOrganizationPhotoCopy(emptyList(), destination)
        }
        assertThrows(IllegalArgumentException::class.java) {
            planOrganizationPhotoCopy(listOf(valid), destination.copy(kindCode = OrganizationKind.CUSTOMER.code, parentId = destination.id))
        }
        assertThrows(InvalidPortableBackup::class.java) {
            planOrganizationPhotoCopy(listOf(valid, valid), destination)
        }
        assertThrows(InvalidPortableBackup::class.java) {
            val invalid = valid.copy(revisions = valid.revisions.dropLast(1))
            planOrganizationPhotoCopy(listOf(invalid), destination)
        }
    }
    @Test
    fun copyDirectlyToCustomerUsesUnassignedPlacementAndKeepsSourcePlacements() {
        val sources = listOf(document(null), document(id()), document(id()))
        val customer = job().copy(kindCode = OrganizationKind.CUSTOMER.code, parentId = null)
        val plan = planOrganizationPhotoCopy(sources, customer)
        assertEquals(customer.id, plan.destination)
        assertEquals(sources.map { it.nodeId }, plan.photos.map { it.source.nodeId })
        assertEquals(List(3) { customer.id }, plan.photos.map { it.target.nodeId })
        assertEquals(3, plan.photos.map { it.target.head.documentId }.toSet().size)
        assertTrue(plan.photos.none { it.source.head.documentId == it.target.head.documentId })
        assertEquals(plan.photos.map { it.target.head },
            planOrganizationPhotoCopy(plan.intent, sources, customer).photos.map { it.target.head })
    }
}
