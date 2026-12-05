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
    fun historicalSourceRelaxationNeverAdmitsARevisionAliasOrCopiedTarget() {
        val token = UUID.randomUUID()
        val media = PortableBackupArchive.verifyManifest(cut).associateBy { it.id.documentId }
        val selection = TrashPurgeSelection(listOf(individualMarker), emptyList())
        fun result(pinned: DocumentHead, target: BackupDocument = outside): TrashPurgePreview {
            val intent = OrganizationPhotoCopyIntent(token, other.id, listOf(PhotoCopySourcePin(pinned, null)))
            val receipt = PhotoCopyReceipt(token, "f".repeat(64), other.id, listOf(
                PhotoCopyOrigin(target.head.documentId, pinned.documentId, checkNotNull(pinned.revisionId)),
            ))
            return calculateVerifiedTrashPurge(cut.nodes, cut.documents, listOf(BackupCopyOperation(intent, receipt)),
                cut.trashEntries, cut.organizationTrash, media, selection, quiet, allowHistoricalCopySource = true)
        }
        assertTrue(result(individuallyTrashed.head) is TrashPurgePreview.Scope)
        assertEquals(refused(TrashPurgeRefusal.COPY_PROVENANCE),
            result(individuallyTrashed.head.copy(revisionId = inside.head.revisionId)))
        assertEquals(refused(TrashPurgeRefusal.COPY_PROVENANCE),
            result(inside.head.copy(revisionId = individuallyTrashed.head.revisionId)))
        assertEquals(refused(TrashPurgeRefusal.COPY_PROVENANCE),
            result(individuallyTrashed.head.copy(storageGeneration = inside.head.storageGeneration)))
        assertEquals(refused(TrashPurgeRefusal.COPY_PROVENANCE), result(inside.head, individuallyTrashed))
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
    @Test
    fun mixedConfirmationSeparatesSelectedRootsDescendantsContextAndPhotosStayingInTrash() {
        val extra = photo()
        val secondMarker = discard(extra)
        val mixedCut = cut.copy(documents = cut.documents + extra, trashEntries = cut.trashEntries + secondMarker,
            organizationTrash = listOf(jobMarker, folderMarker))
        val selected = TrashPurgeSelection(listOf(secondMarker), listOf(jobMarker, folderMarker))
        val owner = Any()
        val confirmation = (TrashPurgeConfirmation.fromPreview(owner, previewTrashPurge(mixedCut, selected, quiet))
            as TrashPurgeConfirmationPreview.Ready).confirmation
        val details = confirmation.details()
        assertEquals(setOf(job.id, folder.id), details.affectedFoldersAndJobs.map { it.id }.toSet())
        assertTrue(details.affectedFoldersAndJobs.all { it.explicitlySelected })
        assertEquals(listOf(customer.id), details.contextNodes.map { it.id })
        assertEquals(listOf(TrashPurgeDisplayPhoto(individuallyTrashed.head.documentId, folder.id, false)),
            details.separatelyTrashedPhotosStaying)
        assertEquals(setOf(inside.head.documentId, extra.head.documentId), details.affectedPhotos.map { it.id }.toSet())
        assertEquals(listOf(extra.head.documentId), details.affectedPhotos.filter { it.explicitlySelected }.map { it.id })

        val reordered = previewTrashPurge(mixedCut.copy(nodes = mixedCut.nodes.reversed(),
            documents = mixedCut.documents.reversed(), organizationTrash = mixedCut.organizationTrash.reversed()),
            selected.copy(branches = selected.branches.reversed()), quiet)
        assertTrue(confirmation.stillMatches(owner, reordered))
        assertFalse(confirmation.stillMatches(Any(), reordered))
        assertFalse(confirmation.stillMatches(owner, previewTrashPurge(mixedCut, selected.copy(photos = emptyList()), quiet)))
        assertFalse(confirmation.stillMatches(owner, previewTrashPurge(mixedCut,
            selected.copy(branches = listOf(jobMarker)), quiet)))
    }

    @Test
    fun mixedConfirmationRejectsRevisionMoveAncestorRenameAndNewSeparatelyTrashedPhoto() {
        val otherSelected = photo()
        val otherMarker = discard(otherSelected, other)
        val mixedCut = cut.copy(documents = cut.documents + otherSelected, trashEntries = cut.trashEntries + otherMarker)
        val selection = TrashPurgeSelection(listOf(otherMarker), listOf(jobMarker))
        val owner = Any()
        val before = previewTrashPurge(mixedCut, selection, quiet)
        val ready = (TrashPurgeConfirmation.fromPreview(owner, before) as TrashPurgeConfirmationPreview.Ready).confirmation
        val revisionId = id()
        val previous = inside.revisions.single()
        val edited = inside.copy(head = inside.head.copy(revisionId = revisionId, previousRevisionId = previous.revisionId),
            revisions = listOf(previous.copy(revisionId = revisionId, previousRevisionId = previous.revisionId,
                saveOperationId = id(), editGeneration = 2L), previous))
        val extra = photo()
        val cases = listOf(
            mixedCut.copy(documents = mixedCut.documents.map { if (it == inside) edited else it }),
            mixedCut.copy(documents = mixedCut.documents.map { if (it == inside) it.copy(nodeId = other.id) else it }),
            mixedCut.copy(nodes = mixedCut.nodes.map { if (it == customer) it.copy(name = "Přejmenováno") else it }),
            mixedCut.copy(documents = mixedCut.documents + extra, trashEntries = mixedCut.trashEntries + discard(extra, folder)),
        )
        for (case in cases) {
            val changed = previewTrashPurge(case, selection, quiet)
            assertTrue(changed.toString(), changed is TrashPurgePreview.Scope)
            assertFalse(ready.stillMatches(owner, changed))
        }
        assertFalse(ready.stillMatches(owner, previewTrashPurge(mixedCut, selection, quiet.copy(
            pinnedMediaIds = setOf(SnapshotCodec.decode(inside.revisions.single().snapshot).photo.mediaId)))))
    }

    @Test
    fun previouslyRecoveredPhotoIsNotReportedAsStillInTrash() {
        val recovered = individualMarker.copy(restoredToRecovery = true)
        val owner = Any()
        val before = previewTrashPurge(cut.copy(trashEntries = listOf(recovered)), selected(jobMarker), quiet)
        val ready = (TrashPurgeConfirmation.fromPreview(owner, before) as TrashPurgeConfirmationPreview.Ready).confirmation
        assertTrue(ready.details().separatelyTrashedPhotosStaying.isEmpty())
        assertEquals(listOf(recovered.photoId), ready.details().previouslyRecoveredPhotosStaying.map { it.id })
        assertFalse(ready.stillMatches(owner, previewTrashPurge(cut, selected(jobMarker), quiet)))
    }

    @Test
    fun contextualAncestorTrashMarkerAffectsConfirmationButIsNotATarget() {
        val nested = cut.copy(organizationTrash = listOf(folderMarker, jobMarker))
        val owner = Any()
        val initial = previewTrashPurge(nested, selected(folderMarker), quiet)
        val ready = (TrashPurgeConfirmation.fromPreview(owner, initial) as TrashPurgeConfirmationPreview.Ready).confirmation
        assertEquals(listOf(folder.id), ready.details().affectedFoldersAndJobs.map { it.id })
        assertEquals(listOf(job.id), ready.details().contextNodes.filter { it.contextHasOwnTrashMarker }.map { it.id })
        assertFalse(ready.stillMatches(owner, previewTrashPurge(
            nested.copy(organizationTrash = listOf(folderMarker)), selected(folderMarker), quiet)))
    }

    @Test
    fun stalePublicationFilesBlockWithoutCreatingOrCleaningWorkArea() {
        val parent = java.nio.file.Files.createTempDirectory("craftplan-trash-preview-").toFile()
        try {
            val scratch = java.io.File(parent, PortableBackupScratch.DIRECTORY_NAME)
            assertTrue(PortableBackupRestoreJournal.definitelyAbsentForTrashPreview(scratch))
            assertFalse(scratch.exists())
            assertTrue(scratch.mkdir())
            for (mode in PortableBackupRestoreJournal.Mode.entries) {
                val journal = java.io.File(scratch, mode.fileName)
                journal.writeText("neúplný záznam")
                assertFalse(PortableBackupRestoreJournal.definitelyAbsentForTrashPreview(scratch))
                assertEquals("neúplný záznam", journal.readText())
                assertTrue(journal.delete())
            }
            assertTrue(PortableBackupRestoreJournal.definitelyAbsentForTrashPreview(scratch))
        } finally {
            check(parent.deleteRecursively())
        }
    }

}
