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
    fun malformedSourcesAndNonDestinationDoNotProduceACopyPlan() {
        val valid = document(id())
        val destination = job()
        assertThrows(IllegalArgumentException::class.java) {
            planOrganizationPhotoCopy(emptyList(), destination)
        }
        assertThrows(IllegalArgumentException::class.java) {
            planOrganizationPhotoCopy(listOf(valid), destination.copy(kindCode = OrganizationKind.CUSTOMER.code, parentId = null))
        }
        assertThrows(InvalidPortableBackup::class.java) {
            planOrganizationPhotoCopy(listOf(valid, valid), destination)
        }
        assertThrows(InvalidPortableBackup::class.java) {
            val invalid = valid.copy(revisions = valid.revisions.dropLast(1))
            planOrganizationPhotoCopy(listOf(invalid), destination)
        }
    }
}
