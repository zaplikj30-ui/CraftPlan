package cz.craftplan.app

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OrganizationPhotoCopyPublicationTest {
    private fun id() = UUID.randomUUID().toString()

    private fun document(node: String?): BackupDocument {
        val photo = StoredPhoto.synthetic.copy(id = PhotoId(id()), mediaId = UUID.randomUUID())
        val dim = PhotoDimension(UUID.randomUUID(), photo.id, PhotoAnchor(.1f, .2f),
            PhotoAnchor(.8f, .9f), note = "Přesné").withManualLength("1/3 in")
        val version = id()
        val revision = id()
        val snapshot = SnapshotCodec.encode(DocumentSnapshot(listOf(dim), false, photo))
        return BackupDocument(DocumentHead(photo.id.name, version, revision, null), node, listOf(
            DocumentRevision(revision, photo.id.name, version, null, id(), 1, sha256(snapshot), snapshot),
        ))
    }

    private val job = OrganizationNode(id(), id(), OrganizationKind.JOB.code, "Cvičná", null, null, 0)
    private val sources = listOf(document(id()), document(null))
    private val operation = UUID.randomUUID()
    private val plan = planOrganizationPhotoCopy(sources, job, operation)

    private class Database(private val destination: String, sources: List<BackupDocument>) : PhotoCopyDatabase {
        val sources = sources.associateBy { it.head.documentId }.toMutableMap()
        var acceptDestination = true
        var loseCommitAck = false
        var copies = emptyMap<String, BackupDocument>()
            private set
        var receipts = emptyMap<UUID, PhotoCopyReceipt>()
            private set
        var hideReceiptRead = false

        override suspend fun receipt(operationId: UUID) =
            receipts[operationId].takeUnless { hideReceiptRead }

        override suspend fun <T> write(block: suspend PhotoCopyWriter.() -> T): T {
            val drafted = copies.toMutableMap()
            val acknowledgments = receipts.toMutableMap()
            val result = block(object : PhotoCopyWriter {
                override suspend fun receipt(operationId: UUID) = acknowledgments[operationId]
                override suspend fun acceptsDestination(id: String) = acceptDestination && destination == id
                override suspend fun sourceIsUnchanged(source: BackupDocument, photo: StoredPhoto) =
                    sources[source.head.documentId] == source && photo.id.name == source.head.documentId
                override suspend fun targetIsUnused(photo: StoredPhoto) =
                    photo.id.documentId !in drafted && photo.id.documentId !in sources
                override suspend fun insertCopy(target: BackupDocument, photo: StoredPhoto) {
                    check(target.head.documentId == photo.id.documentId)
                    check(drafted.put(target.head.documentId, target) == null)
                }
                override suspend fun insertReceipt(receipt: PhotoCopyReceipt) {
                    check(acknowledgments.put(receipt.operationId, receipt) == null)
                }
            })
            copies = drafted
            receipts = acknowledgments
            if (loseCommitAck) {
                loseCommitAck = false
                throw IOException("injected post-commit failure")
            }
            return result
        }
    }

    @Test
    fun recoveryReconstructsTheSameTargetsFromPinnedHistoryWithoutLiveDestination() {
        val reconstructed = reconstructOrganizationPhotoCopy(plan.intent, sources.reversed())
        assertEquals(plan.photos.map { it.targetPhoto }.toSet(), reconstructed.photos.map { it.targetPhoto }.toSet())
        assertEquals(plan.destination, reconstructed.destination)
        assertThrows(PhotoCopyConflict::class.java) {
            reconstructOrganizationPhotoCopy(plan.intent, sources.map { it.copy(nodeId = id()) })
        }
    }

    @Test
    fun rejectsAGoneTargetOrChangedSourceBeforeAnyMediaWrites() = runBlocking {
        val db = Database(job.id, sources)
        val store = OrganizationPhotoCopyPublication(db, { _, _ -> error("must not prepare any medium") }, {})
        db.acceptDestination = false
        assertTrue(runCatching { store.publish(plan) }.exceptionOrNull() is PhotoCopyConflict)
        db.acceptDestination = true
        val changed = sources.last().copy(nodeId = id())
        db.sources[changed.head.documentId] = changed
        assertTrue(runCatching { store.publish(plan) }.exceptionOrNull() is PhotoCopyConflict)
        assertTrue(db.copies.isEmpty() && db.receipts.isEmpty())
    }

    @Test
    fun failureOnSecondPhotoDoesNotPublishPartOfBatchAndRetryKeepsSameIdentities() = runBlocking {
        val db = Database(job.id, sources)
        val media = linkedSetOf<UUID>()
        var fail = true
        val store = OrganizationPhotoCopyPublication(db, { source, target ->
            assertEquals(source.sha256, target.sha256)
            if (media.size == 1 && fail) throw IOException("simulated ENOSPC")
            media.add(target.mediaId)
        }, {})
        assertTrue(runCatching { store.publish(plan) }.exceptionOrNull() is IOException)
        assertEquals(1, media.size)
        assertTrue(db.copies.isEmpty() && db.receipts.isEmpty())
        fail = false
        val receipt = store.publish(plan)
        assertEquals(2, media.size)
        assertEquals(plan.photos.map { it.target.head.documentId }.toSet(), db.copies.keys)
        assertEquals(sources.associateBy { it.head.documentId }, db.sources)
        assertEquals(sources.associate { it.head.documentId to it.head.revisionId },
            receipt.origins.associate { it.sourceId to it.sourceRevision })
    }

    @Test
    fun lostCommitAcknowledgmentDoesNotDuplicateAndMismatchedReuseFails() = runBlocking {
        val db = Database(job.id, sources)
        var writes = 0
        var barriers = 0
        val store = OrganizationPhotoCopyPublication(db, { _, _ -> writes++ }, { barriers++ })
        db.loseCommitAck = true
        assertTrue(runCatching { store.publish(plan) }.exceptionOrNull() is PhotoCopyNeedsVerification)
        assertEquals(2, db.copies.size)
        assertEquals(0, barriers)

        val saved = store.publish(plan.copy(photos = plan.photos.reversed()))
        assertEquals(saved, db.receipts[operation])
        assertEquals(2, writes)
        assertEquals(1, barriers)
        val differentPlan = planOrganizationPhotoCopy(sources, job.copy(id = id()), operation)
        assertTrue(runCatching { store.publish(differentPlan) }.exceptionOrNull() is PhotoCopyConflict)
        assertEquals(2, db.copies.size)
    }

    @Test
    fun noSuccessUntilBarrierAndReadBackAgree() = runBlocking {
        val db = Database(job.id, sources)
        var fail = true
        var writes = 0
        val store = OrganizationPhotoCopyPublication(db, { _, _ -> writes++ }, {
            if (fail) throw IOException("simulated directory fsync failure")
        })
        assertTrue(runCatching { store.publish(plan) }.exceptionOrNull() is PhotoCopyNeedsVerification)
        fail = false
        db.hideReceiptRead = true
        assertTrue(runCatching { store.publish(plan) }.exceptionOrNull() is PhotoCopyNeedsVerification)
        db.hideReceiptRead = false
        assertEquals(db.receipts[operation], store.publish(plan))
        assertEquals(2, writes)
    }
}
