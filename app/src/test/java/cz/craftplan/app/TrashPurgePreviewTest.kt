package cz.craftplan.app

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class TrashPurgePreviewTest {
    private fun id() = UUID.randomUUID().toString()
    private fun node(kind: OrganizationKind, parent: OrganizationNode? = null) =
        OrganizationNode(id(), parent?.id, kind.code, kind.name, null, null, 1)
    private fun marker(node: OrganizationNode) = OrganizationTrashMarker(node.id, checkNotNull(node.parentId), id(), 1)
    private fun photo(node: OrganizationNode? = null, mediaId: UUID = UUID.randomUUID()): BackupDocument {
        val photo = StoredPhoto.synthetic.copy(id = PhotoId(id()), mediaId = mediaId)
        val bytes = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, photo))
        val h = DocumentHead(photo.id.documentId, id(), id(), null)
        return BackupDocument(h, node?.id, listOf(DocumentRevision(checkNotNull(h.revisionId), h.documentId,
            h.storageGeneration, null, id(), 1, sha256(bytes), bytes)))
    }
    private fun discard(photo: BackupDocument, original: OrganizationNode? = null) =
        PhotoTrashEntry(photo.head.documentId, original?.id, id(), 1)
    private val quiet = TrashPurgeProtection(false, false, emptySet(), emptySet(), emptySet())
    private val customer = node(OrganizationKind.CUSTOMER)
    private val job = node(OrganizationKind.JOB, customer)
    private val folder = node(OrganizationKind.FOLDER, job)
    private val other = node(OrganizationKind.JOB, customer)
    private val jobMarker = marker(job)
    private val folderMarker = marker(folder)
    private val inside = photo(folder)
    private val outside = photo(other)
    private val individuallyTrashed = photo()
    private val individualMarker = discard(individuallyTrashed, folder)
    private val cut = BackupCut(id(), id(), listOf(customer, job, folder, other),
        listOf(inside, outside, individuallyTrashed), trashEntries = listOf(individualMarker),
        organizationTrash = listOf(jobMarker))
    private fun selected(vararg roots: OrganizationTrashMarker) = TrashPurgeSelection(emptyList(), roots.toList())
    private fun refused(reason: TrashPurgeRefusal) = TrashPurgePreview.Refused(reason)

    @Test
    fun branchScopeContainsOnlySelectedSubtreeAndShowsSeparatelyTrashedPhotoThatSurvives() {
        val scope = previewTrashPurge(cut, selected(jobMarker), quiet) as TrashPurgePreview.Scope
        assertEquals(setOf(job.id, folder.id), scope.nodes.map { it.id }.toSet())
        assertEquals(listOf(inside.head), scope.documents.map { it.head })
        assertEquals(listOf(individualMarker), scope.photosKeepingMissingOriginal)
        assertEquals(inside.revisions.single().snapshotDigest, scope.documents.single().revisionDigests.single().second)
        assertEquals(3, cut.documents.size)
    }

    @Test
    fun aNestedMarkerRequiresSeparateSelectionAndExplicitOverlapIsNotDoubleCounted() {
        val nested = cut.copy(organizationTrash = listOf(folderMarker, jobMarker))
        assertEquals(refused(TrashPurgeRefusal.SEPARATE_NESTED_TRASH), previewTrashPurge(nested, selected(jobMarker), quiet))
        val scope = previewTrashPurge(nested, selected(jobMarker, folderMarker), quiet) as TrashPurgePreview.Scope
        assertEquals(2, scope.selection.branches.size)
        assertEquals(2, scope.nodes.size)
        assertEquals(1, scope.documents.size)
    }

    @Test
    fun staleTokenDuplicateSelectionAndRecoveredPhotoAreNotSelectionAuthority() {
        val recovered = individualMarker.copy(restoredToRecovery = true)
        val recoveredCut = cut.copy(trashEntries = listOf(recovered))
        for (result in listOf(
            previewTrashPurge(cut, selected(jobMarker.copy(token = id())), quiet),
            previewTrashPurge(cut, selected(jobMarker, jobMarker), quiet),
            previewTrashPurge(recoveredCut, TrashPurgeSelection(listOf(recovered), emptyList()), quiet),
            previewTrashPurge(cut, TrashPurgeSelection(listOf(discard(outside)), emptyList()), quiet),
        )) assertEquals(refused(TrashPurgeRefusal.STALE_SELECTION), result)
    }

    @Test
    fun explicitPhotoSelectionRemainsValidWhenItsFormerFolderIsMissing() {
        val missing = individualMarker.copy(originalNodeId = id())
        val scope = previewTrashPurge(cut.copy(trashEntries = listOf(missing)),
            TrashPurgeSelection(listOf(missing), emptyList()), quiet) as TrashPurgePreview.Scope
        assertTrue(scope.nodes.isEmpty())
        assertEquals(listOf(individuallyTrashed.head), scope.documents.map { it.head })
    }

    @Test
    fun pendingAndBackupAreHardStopsAndEveryExternalPinIsHonored() {
        assertEquals(refused(TrashPurgeRefusal.WORKSPACE_BUSY),
            previewTrashPurge(cut, selected(jobMarker), quiet.copy(pendingWork = true)))
        assertEquals(refused(TrashPurgeRefusal.WORKSPACE_BUSY),
            previewTrashPurge(cut, selected(jobMarker), quiet.copy(backupOrRestoreActive = true)))
        val mediaId = SnapshotCodec.decode(inside.revisions.single().snapshot).photo.mediaId
        for (protection in listOf(quiet.copy(pinnedMediaIds = setOf(mediaId)),
            quiet.copy(pinnedNodeIds = setOf(folder.id)), quiet.copy(pinnedDocumentIds = setOf(inside.head.documentId)))) {
            assertEquals(refused(TrashPurgeRefusal.PROTECTED_CONTENT), previewTrashPurge(cut, selected(jobMarker), protection))
        }
    }

    @Test
    fun liveCopyProvenanceBlocksRetirementOfItsSourceEvenWhenSourceAndOldLocationAreSelected() {
        val operationId = UUID.randomUUID()
        val intent = OrganizationPhotoCopyIntent(operationId, other.id, listOf(PhotoCopySourcePin(inside.head, folder.id)))
        val receipt = PhotoCopyReceipt(operationId, "f".repeat(64), other.id, listOf(
            PhotoCopyOrigin(outside.head.documentId, inside.head.documentId, checkNotNull(inside.head.revisionId)),
        ))
        assertEquals(refused(TrashPurgeRefusal.COPY_PROVENANCE), previewTrashPurge(
            cut.copy(copyOperations = listOf(BackupCopyOperation(intent, receipt))), selected(jobMarker), quiet))
    }

    @Test
    fun incompleteScopeCorruptRevisionAndSharedMediaFailClosed() {
        val mediaId = SnapshotCodec.decode(inside.revisions.single().snapshot).photo.mediaId
        val alias = photo(other, mediaId)
        for (unsafe in listOf(cut.copy(includesTrash = false),
            cut.copy(documents = listOf(inside, alias, individuallyTrashed)),
            cut.copy(documents = listOf(inside.copy(revisions = inside.revisions.map {
                it.copy(snapshotDigest = "0".repeat(64))
            }), outside, individuallyTrashed)))) {
            assertEquals(refused(TrashPurgeRefusal.INVALID_CATALOG), previewTrashPurge(unsafe, selected(jobMarker), quiet))
        }
    }

    @Test
    fun exactPreviewDetectsNewContentsEvenWhenSameMarkerSurvivesRecheck() {
        val initial = previewTrashPurge(cut, selected(jobMarker), quiet)
        assertEquals(initial, previewTrashPurge(cut.copy(backupId = id(), snapshotCutId = id(),
            documents = cut.documents.reversed()), selected(jobMarker), quiet))
        assertNotEquals(initial, previewTrashPurge(cut.copy(documents = cut.documents + photo(job)),
            selected(jobMarker), quiet))
    }
}
