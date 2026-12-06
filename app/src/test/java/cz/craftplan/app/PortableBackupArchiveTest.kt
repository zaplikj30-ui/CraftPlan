package cz.craftplan.app

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PortableBackupArchiveTest {
    @get:Rule val folder = TemporaryFolder()

    private val sample = byteArrayOf(1, 2, 3, 4)
    private fun id() = UUID.randomUUID().toString()

    private fun cut(): BackupCut {
        val customer = OrganizationNode(id(), null, OrganizationKind.CUSTOMER.code, "Cvičný", null, null, 1)
        val job = OrganizationNode(id(), customer.id, OrganizationKind.JOB.code, "Zakázka", null, null, 2)
        val folder = OrganizationNode(id(), job.id, OrganizationKind.FOLDER.code, "Složka", null, null, 3)
        return BackupCut(id(), id(), listOf(folder, customer, job), listOf(document(null), document(folder.id)))
    }

    private fun document(nodeId: String?, mediaBytes: Int = sample.size): BackupDocument {
        val photo = StoredPhoto.synthetic.copy(id = PhotoId(id()), mediaId = UUID.randomUUID(),
            size = mediaBytes, sha256 = sha256(sample))
        val generation = id()
        val old = id()
        val current = id()
        val dimension = PhotoDimension(UUID.randomUUID(), photo.id, PhotoAnchor(.1f, .2f), PhotoAnchor(.9f, .8f),
            note = "Přesné", labelT = .3f).withManualLength("1/3 in")
        val firstSnapshot = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, photo))
        val nextSnapshot = SnapshotCodec.encode(DocumentSnapshot(listOf(dimension), false, photo))
        return BackupDocument(DocumentHead(photo.id.name, generation, current, old), nodeId, listOf(
            DocumentRevision(current, photo.id.name, generation, old, id(), 2, sha256(nextSnapshot), nextSnapshot),
            DocumentRevision(old, photo.id.name, generation, null, id(), 1, sha256(firstSnapshot), firstSnapshot),
        ))
    }

    // Promote the small valid fixture's directory ending without changing its
    // entries or manifest. No large files or device storage are needed here.
    private fun zip64Fixture(cut: BackupCut, sentinels: Boolean = true): Pair<File, Int> {
        val file = folder.newFile()
        PortableBackupArchive.write(file, cut) { sample }
        val original = file.readBytes()
        val end = original.size - 22
        val classic = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN)
        val count = classic.getShort(end + 10).toLong() and 0xffffL
        val length = classic.getInt(end + 12).toLong() and 0xffffffffL
        val offset = classic.getInt(end + 16).toLong() and 0xffffffffL
        val tail = ByteBuffer.allocate(56 + 20 + 22).order(ByteOrder.LITTLE_ENDIAN)
        tail.putInt(0x06064b50).putLong(44)
        tail.putShort(45).putShort(45).putInt(0).putInt(0)
        tail.putLong(count).putLong(count).putLong(length).putLong(offset)
        tail.putInt(0x07064b50).putInt(0).putLong(end.toLong()).putInt(1)
        tail.put(original, end, 22)
        if (sentinels) {
            tail.putShort(76 + 8, (-1).toShort()).putShort(76 + 10, (-1).toShort())
            tail.putInt(76 + 12, -1).putInt(76 + 16, -1)
        }
        file.writeBytes(original.copyOf(end) + tail.array())
        return file to end
    }

    @Test
    fun organizationTrashFormatRoundTripsAndExistingRestoreRefusesItBeforeStaging() {
        val base = cut()
        val job = base.nodes.single { it.kind == OrganizationKind.JOB }
        val nested = base.nodes.single { it.kind == OrganizationKind.FOLDER }
        val markers = listOf(OrganizationTrashMarker(job.id, checkNotNull(job.parentId), id(), 10),
            OrganizationTrashMarker(nested.id, job.id, id(), 5))
        val cut = base.copy(organizationTrash = markers)
        val file = folder.newFile()
        PortableBackupArchive.writeOrganizationTrashCandidate(file, cut) { sample }
        assertEquals(4, formatVersion(file))
        assertCopyHistoryRefusedBeforeMedia(file, UnsupportedBackupCopyReason.ORGANIZATION_TRASH)
        val restored = PortableBackupArchive.readOrganizationTrashCandidate(file) { _, bytes ->
            assertArrayEquals(sample, bytes)
        }
        assertEquals(base.nodes, restored.nodes)
        assertEquals(markers, restored.organizationTrash)
        assertEquals(base.documents.map { it.head to it.nodeId }, restored.documents.map { it.head to it.nodeId })
        assertEquals(base.documents.map(::firstMeasurement), restored.documents.map(::firstMeasurement))
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.readZip64CandidateForRestore(file, { fail("Unexpected staging budget") }) { _, _ ->
                fail("Existing workspace publisher must not see V4 media")
            }
        }
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.read(file) { _, _ -> fail("Legacy reader must not stage V4") }
        }
        val blank = folder.newFile()
        assertThrows(InvalidPortableBackup::class.java) { PortableBackupArchive.write(blank, cut) { sample } }
        assertEquals(0, blank.length())
        assertEquals(UnsupportedBackupCopyReason.ORGANIZATION_TRASH,
            assertThrows(UnsupportedBackupCopy::class.java) { planPortableBackupCopy(cut) }.reason)
    }

    @Test
    fun optedInCopyPlanRemapsBothNestedTrashMarkersAndNeverMakesTheirPhotosActive() {
        val base = cut()
        val job = base.nodes.single { it.kind == OrganizationKind.JOB }
        val nested = base.nodes.single { it.kind == OrganizationKind.FOLDER }
        val jobMarker = OrganizationTrashMarker(job.id, checkNotNull(job.parentId), id(), 10)
        val nestedMarker = OrganizationTrashMarker(nested.id, job.id, id(), 5)
        val original = base.copy(organizationTrash = listOf(jobMarker, nestedMarker))
        val next = sequenceOf(UUID.fromString(jobMarker.token), UUID.fromString(nestedMarker.token))
            .plus(generateSequence { UUID.randomUUID() }).iterator()
        val plan = planPortableBackupCopy(original, next::next, allowOrganizationTrash = true).remapped
        val newJob = plan.organizationTrash.single { it.trashedAt == 10L }
        val newNested = plan.organizationTrash.single { it.trashedAt == 5L }
        assertEquals(newJob.rootId, newNested.originalParentId)
        assertTrue(plan.nodes.map { it.id }.intersect(base.nodes.map { it.id }.toSet()).isEmpty())
        assertTrue(plan.organizationTrash.map { it.token }.intersect(listOf(jobMarker.token, nestedMarker.token).toSet()).isEmpty())
        val hidden = OrganizationTrashTree.build(plan.nodes, plan.organizationTrash)
        assertEquals(setOf(newJob.rootId, newNested.rootId), hidden.hiddenIds)
        assertEquals(newNested.rootId, plan.documents.single { it.nodeId != null }.nodeId)
        val afterParentReturns = OrganizationTrashTree.build(plan.nodes,
            hidden.markersAfterRestore(newJob.rootId, newJob.token))
        assertEquals(setOf(newNested.rootId), afterParentReturns.hiddenIds)
        val zip = folder.newFile()
        PortableBackupArchive.writeOrganizationTrashCandidate(zip, original) { sample }
        val stage = folder.newFolder()
        PortableBackupPreparedCopy.prepare(stage, { Long.MAX_VALUE }, { _, _ -> },
            allowOrganizationTrash = true) { zip.inputStream() }.close()
        assertTrue(stage.listFiles()!!.isEmpty())
    }

    private fun assertCopyHistoryRefusedBeforeMedia(file: File, reason: UnsupportedBackupCopyReason) {
        assertEquals(reason, assertThrows(UnsupportedBackupCopy::class.java) {
            PortableBackupArchive.readZip64ForCopyPreparation(file,
                beforeStagingMedia = { fail("Unexpected staging budget") },
                stageMedia = { _, _ -> fail("Unsupported history must not stage media") },
                checkpoint = {})
        }.reason)
        val scratch = folder.newFolder()
        assertEquals(reason, assertThrows(UnsupportedBackupCopy::class.java) {
            PortableBackupPreparedCopy.prepare(scratch, { Long.MAX_VALUE },
                { _, _ -> fail("Unsupported history must not decode a photo") }) { file.inputStream() }
        }.reason)
        assertTrue(scratch.listFiles()!!.isEmpty())
    }

    private fun firstMeasurement(document: BackupDocument) =
        SnapshotCodec.decode(document.revisions.first().snapshot).dimensions.single().measurement

    @Test
    fun organizationTrashProjectionDropsOnlyHiddenBranchesAndSurvivesLegacyReader() {
        val base = cut()
        val job = base.nodes.single { it.kind == OrganizationKind.JOB }
        val f = base.nodes.single { it.kind == OrganizationKind.FOLDER }
        val child = f.copy(id = id(), parentId = f.id, name = "Podložka")
        val sibling = f.copy(id = id(), parentId = job.id, name = "Zůstane")
        val siblingPhoto = document(sibling.id)
        val source = base.copy(nodes = base.nodes + listOf(child, sibling),
            documents = base.documents + listOf(document(child.id), siblingPhoto),
            organizationTrash = listOf(OrganizationTrashMarker(f.id, job.id, id(), 10)))
        val projected = selectPortableBackupTrash(source, includeTrash = false)
        assertFalse(projected.includesTrash)
        assertTrue(projected.organizationTrash.isEmpty())
        assertEquals((base.nodes - f) + sibling, projected.nodes)
        assertEquals(listOf(base.documents.first(), siblingPhoto), projected.documents)
        assertEquals(4, source.documents.size)
        val zip = folder.newFile()
        PortableBackupArchive.writeOrganizationTrashCandidate(zip, projected) { sample }
        val classicReader = PortableBackupArchive.read(zip)
        assertFalse(classicReader.includesTrash)
        assertEquals(projected.documents.map { it.head to it.nodeId },
            classicReader.documents.map { it.head to it.nodeId })
    }

    @Test
    fun organizationTrashRejectsConflictingScopeWrongParentsSharedTokensAndCustomerRoots() {
        val base = cut()
        val customer = base.nodes.single { it.kind == OrganizationKind.CUSTOMER }
        val job = base.nodes.single { it.kind == OrganizationKind.JOB }
        val nested = base.nodes.single { it.kind == OrganizationKind.FOLDER }
        val marker = OrganizationTrashMarker(job.id, customer.id, id(), 10)
        val variants = listOf(base.copy(organizationTrash = listOf(marker), includesTrash = false),
            base.copy(organizationTrash = listOf(marker, marker.copy(token = id()))),
            base.copy(organizationTrash = listOf(marker.copy(originalParentId = id()))),
            base.copy(organizationTrash = listOf(marker.copy(rootId = customer.id))),
            base.copy(organizationTrash = listOf(marker, OrganizationTrashMarker(nested.id, job.id, marker.token, 1))),
            base.copy(organizationTrash = listOf(marker.copy(trashedAt = -1))),
            base.copy(organizationTrash = listOf(marker.copy(token = "bad-id"))))
        for (invalid in variants) {
            val empty = folder.newFile()
            assertThrows(InvalidPortableBackup::class.java) {
                PortableBackupArchive.writeOrganizationTrashCandidate(empty, invalid) { sample }
            }
            assertEquals(0, empty.length())
        }
    }

    @Test
    fun restoredParentDoesNotRestoreChildExplicitlyTrashedEarlier() {
        val base = cut()
        val job = base.nodes.single { it.kind == OrganizationKind.JOB }
        val folder = base.nodes.single { it.kind == OrganizationKind.FOLDER }
        val child = folder.copy(id = id(), parentId = folder.id, name = "Skrytá podsložka")
        val markers = listOf(OrganizationTrashMarker(job.id, checkNotNull(job.parentId), id(), 10),
            OrganizationTrashMarker(folder.id, job.id, id(), 5))
        val tree = OrganizationTrashTree.build(base.nodes + child, markers)
        assertEquals(setOf(job.id, folder.id, child.id), tree.hiddenIds)
        assertEquals(folder.id, tree.closestTrashedRoot(child.id))
        assertThrows(InvalidOrganizationTrash::class.java) {
            tree.markersAfterRestore(folder.id, markers.last().token)
        }
        assertThrows(InvalidOrganizationTrash::class.java) { tree.markersAfterRestore(job.id, id()) }
        val afterRoot = tree.markersAfterRestore(job.id, markers.first().token)
        assertEquals(listOf(markers.last()), afterRoot)
        val reopened = OrganizationTrashTree.build(base.nodes + child, afterRoot)
        assertEquals(setOf(folder.id, child.id), reopened.hiddenIds)
        assertTrue(reopened.markersAfterRestore(folder.id, markers.last().token).isEmpty())
    }

    @Test
    fun backupPreservesCustomerLevelCopyAndItsReceipt() {
        val base = cut()
        val customer = base.nodes.single { it.kind == OrganizationKind.CUSTOMER }
        val source = base.documents.last()
        val plan = planOrganizationPhotoCopy(listOf(source), customer)
        val copy = plan.photos.single()
        val receipt = PhotoCopyReceipt(plan.intent.operationId, sha256(sample), customer.id,
            listOf(PhotoCopyOrigin(copy.target.head.documentId, source.head.documentId,
                checkNotNull(source.head.revisionId))))
        val operation = BackupCopyOperation(plan.intent, receipt)
        val archive = folder.newFile()
        PortableBackupArchive.write(archive, base.copy(documents = base.documents + copy.target,
            copyOperations = listOf(operation))) { sample }
        val decoded = PortableBackupArchive.read(archive)
        assertEquals(listOf(operation), decoded.copyOperations)
        assertEquals(customer.id,
            decoded.documents.single { it.head == copy.target.head }.nodeId)
        assertEquals(source.nodeId, decoded.documents.single { it.head == source.head }.nodeId)
    }

    @Test
    fun candidateOrganizationTrashReaderCanStillDecodeEarlierManifestVersions() {
        val base = cut()
        val saved = base.documents.last()
        val job = base.nodes.single { it.kind == OrganizationKind.JOB }
        val plan = planOrganizationPhotoCopy(listOf(saved), job, UUID.randomUUID())
        val copy = plan.photos.single()
        val receipt = PhotoCopyReceipt(plan.intent.operationId, sha256(sample), job.id,
            listOf(PhotoCopyOrigin(copy.target.head.documentId, saved.head.documentId,
                checkNotNull(saved.head.revisionId))))
        val v2 = base.copy(documents = base.documents + copy.target,
            copyOperations = listOf(BackupCopyOperation(plan.intent, receipt)))
        val nested = base.nodes.single { it.kind == OrganizationKind.FOLDER }
        val hiddenSource = v2.copy(organizationTrash = listOf(OrganizationTrashMarker(nested.id, job.id, id(), 1)))
        assertThrows(BackupTrashSelectionConflict::class.java) {
            selectPortableBackupTrash(hiddenSource, includeTrash = false)
        }
        val v3 = v2.copy(documents = v2.documents.map {
            if (it.head.documentId == saved.head.documentId) it.copy(nodeId = null) else it
        }, trashEntries = listOf(PhotoTrashEntry(saved.head.documentId, saved.nodeId, id(), 1)))
        for (cut in listOf(base, v2, v3)) {
            val file = folder.newFile()
            PortableBackupArchive.write(file, cut) { sample }
            val decoded = PortableBackupArchive.readOrganizationTrashCandidate(file)
            assertEquals(cut.copyOperations, decoded.copyOperations)
            assertEquals(cut.trashEntries, decoded.trashEntries)
            assertTrue(decoded.organizationTrash.isEmpty())
        }
        val mixed = v3.copy(organizationTrash = hiddenSource.organizationTrash)
        val mixedZip = folder.newFile()
        PortableBackupArchive.writeOrganizationTrashCandidate(mixedZip, mixed) { sample }
        assertEquals(4, formatVersion(mixedZip))
        val decoded = PortableBackupArchive.readOrganizationTrashCandidate(mixedZip)
        assertEquals(mixed.copyOperations, decoded.copyOperations)
        assertEquals(mixed.trashEntries, decoded.trashEntries)
        assertEquals(mixed.organizationTrash, decoded.organizationTrash)
    }

    @Test
    fun organizationTrashGraphHandlesDeepBranchesAndRejectsDisconnectedCycles() {
        val root = cut()
        val f = root.nodes.single { it.kind == OrganizationKind.FOLDER }
        val branch = generateSequence(f) { p -> p.copy(id = id(), parentId = p.id) }.drop(1).take(4_000).toList()
        val anchor = OrganizationTrashMarker(f.id, checkNotNull(f.parentId), id(), 1)
        val tree = OrganizationTrashTree.build(root.nodes + branch, listOf(anchor))
        assertEquals(4_001, tree.hiddenIds.size)
        assertEquals(f.id, tree.closestTrashedRoot(branch.last().id))
        assertThrows(InvalidOrganizationTrash::class.java) {
            OrganizationTrashTree.build(root.nodes + branch.mapIndexed { i, node ->
                if (i == 0) node.copy(parentId = branch.last().id) else node
            }, listOf(anchor))
        }
    }

    @Test
    fun candidateSizeBudgetCrossesClassicAndZip64BoundariesWithoutIntegerOverflow() {
        val classic = PortableBackupArchivePolicy.CLASSIC
        val candidate = PortableBackupArchivePolicy.ZIP64_CANDIDATE
        val manifest = 513
        val photos = 180
        val overhead = manifest + 1024L * (photos + 2)
        val lastClassicPayload = classic.maxBytes - overhead
        assertEquals(classic.maxBytes, classic.checkedWriteUpperBound(lastClassicPayload, manifest, photos))
        assertThrows(InvalidPortableBackup::class.java) {
            classic.checkedWriteUpperBound(lastClassicPayload + 1, manifest, photos)
        }
        assertEquals(classic.maxBytes + 1, candidate.checkedWriteUpperBound(lastClassicPayload + 1, manifest, photos))
        val atFourGiB = 4L * 1024 * 1024 * 1024
        for (total in listOf(atFourGiB - 1, atFourGiB, atFourGiB + 1, candidate.maxBytes)) {
            assertEquals(total, candidate.checkedWriteUpperBound(total - overhead, manifest, photos))
        }
        for (payload in listOf(candidate.maxBytes - overhead + 1, Long.MAX_VALUE, -1)) {
            assertThrows(InvalidPortableBackup::class.java) {
                candidate.checkedWriteUpperBound(payload, manifest, photos)
            }
        }
        assertThrows(InvalidPortableBackup::class.java) {
            candidate.checkedWriteUpperBound(0, manifest, MAX_ZIP64_DOCUMENTS + 1)
        }
    }

    @Test
    fun zip64ExportWithFiftyGbOfDeclaredPhotosReachesCapacityCheckBeforeWriting() {
        val stage = folder.newFile()
        val previous = folder.newFile().also { it.writeBytes(sample) }
        val count = (50_000_000_000L / MAX_PHOTO_BYTES + 1).toInt()
        val payload = count.toLong() * MAX_PHOTO_BYTES
        val large = cut().copy(documents = List(count) { document(null, MAX_PHOTO_BYTES) })
        val noSpace = java.io.IOException("No test space")
        val caught = assertThrows(java.io.IOException::class.java) {
            PortableBackupArchive.writeZip64CandidateForExport(stage, large, beforeWrite = { required ->
                assertTrue(required > payload && payload > 50_000_000_000L)
                assertEquals(0, stage.length())
                throw noSpace
            }, checkpoint = {}, beforeMedia = { error("Do not start a media entry") }) {
                error("Do not read media before the space check")
            }
        }
        assertSame(noSpace, caught)
        assertEquals(0, stage.length())
        assertArrayEquals(sample, previous.readBytes())
    }

    @Test
    fun isolatedZip64RoundTripKeepsOverTwentyThousandPhotoHistories() {
        val n = 20_001
        val documents = List(n) { document(null) }
        val cut = cut().copy(documents = documents)
        val file = folder.newFile()
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.write(file, cut) { error("Legacy path cannot accept this count") }
        }
        var written = 0
        PortableBackupArchive.writeZip64Candidate(file, cut) { written++; sample }
        assertEquals(n, written)
        var read = 0
        val reopened = PortableBackupArchive.readZip64CandidateForRestore(file, beforeStagingMedia = {
            assertEquals(n * sample.size.toLong(), it)
        }) { photo, bytes ->
            assertEquals(documents[read].head.documentId, photo.id.documentId)
            assertArrayEquals(sample, bytes)
            read++
        }
        assertEquals(n, read)
        assertEquals(documents.map { it.head }, reopened.documents.map { it.head })
        assertEquals(documents.map { doc -> doc.revisions.map { it.snapshotDigest } },
            reopened.documents.map { doc -> doc.revisions.map { it.snapshotDigest } })
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.readZip64ForCopyPreparation(file, beforeStagingMedia = {
                error("Occupied copy must refuse before staging the photos")
            }, stageMedia = { _, _ -> error("No occupied copy") }, checkpoint = {})
        }
    }

    @Test
    fun hundredGbPayloadAtTwentyThousandPhotosIsValidForCapacityPlanning() {
        val n = 20_000
        val bytes = n * 5_000_000L
        val wide = PortableBackupArchivePolicy.ZIP64_CANDIDATE
        assertTrue(wide.checkedWriteUpperBound(bytes, 15 * 1024 * 1024, n) > bytes)
        val copy = PortableBackupArchivePolicy.ZIP64_COPY
        assertThrows(InvalidPortableBackup::class.java) {
            copy.checkedWriteUpperBound(bytes, 15 * 1024 * 1024, n)
        }
    }

    @Test
    fun exportRejectsInsufficientSpaceBeforeChangingStageOrLoadingPhotos() {
        val stage = folder.newFile()
        val previous = folder.newFile().also { it.writeBytes(sample) }
        val source = cut()
        val noSpace = java.io.IOException("No test space")
        val caught = assertThrows(java.io.IOException::class.java) {
            PortableBackupArchive.writeForExport(stage, source, beforeWrite = { required ->
                assertTrue(required > source.documents.size * sample.size)
                assertEquals(0, stage.length())
                throw noSpace
            }, checkpoint = {}) { error("Do not load media without sufficient space") }
        }
        assertSame(noSpace, caught)
        assertEquals(0, stage.length())
        assertArrayEquals(sample, previous.readBytes())
    }

    @Test
    fun exportChecksCancellationAgainWhileReadingFinalizedArchive() {
        val stage = folder.newFile()
        val source = cut()
        val cancelled = kotlinx.coroutines.CancellationException("Interrupted final verification")
        var written = 0
        var verification = 0
        val caught = assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            PortableBackupArchive.writeForExport(stage, source, beforeWrite = {}, checkpoint = {
                if (written == source.documents.size && ++verification == 3) throw cancelled
            }) { written++; sample }
        }
        assertSame(cancelled, caught)
        assertEquals(source.documents.size, written)
        assertEquals(3, verification)
        // The helper finalized the private stage, but reported no success.
        // PortableBackupStore, its owner, removes the stage on failure.
        assertEquals(source.snapshotCutId, PortableBackupArchive.read(stage).snapshotCutId)
    }

    @Test
    fun candidateWriterVerifiesFinalFileAndKeepsSmallBackupCompatibleWithRegularReader() {
        val source = cut()
        val file = folder.newFile()
        val oldPaths = source.documents.map { it.head.documentId }.toSet()
        val visited = mutableListOf<String>()
        PortableBackupArchive.writeZip64Candidate(file, source) {
            visited += it.id.name
            sample
        }
        assertEquals(oldPaths, visited.toSet())
        assertEquals(oldPaths.size, visited.size)
        val reopened = PortableBackupArchive.read(file)
        val candidateRead = PortableBackupArchive.readZip64Candidate(file)
        assertEquals(source.snapshotCutId, reopened.snapshotCutId)
        assertEquals(source.snapshotCutId, candidateRead.snapshotCutId)
        assertEquals(source.documents.map { it.head to it.nodeId }, reopened.documents.map { it.head to it.nodeId })
        val originalBytes = file.readBytes()
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.writeZip64Candidate(file, source) { error("Must not open an existing ZIP") }
        }
        assertArrayEquals(originalBytes, file.readBytes())
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.writeZip64Candidate(folder.newFile(), source) { sample.reversedArray() }
        }
    }

    @Test
    fun readsZip64DirectoryWithBothPlaceholderAndRepresentableClassicFields() {
        val source = cut()
        for (sentinels in listOf(true, false)) {
            val (file, _) = zip64Fixture(source, sentinels)
            assertThrows(InvalidPortableBackup::class.java) { PortableBackupArchive.read(file) }
            val seen = linkedMapOf<PhotoId, ByteArray>()
            val opened = PortableBackupArchive.readZip64Candidate(file) { photo, bytes -> seen[photo.id] = bytes }
            assertEquals(source.snapshotCutId, opened.snapshotCutId)
            assertEquals(source.nodes, opened.nodes)
            assertEquals(source.documents.map { it.head to it.nodeId }, opened.documents.map { it.head to it.nodeId })
            opened.documents.zip(source.documents).forEach { (actual, expected) ->
                actual.revisions.zip(expected.revisions).forEach { (current, original) ->
                    assertEquals(original.revisionId, current.revisionId)
                    assertArrayEquals(original.snapshot, current.snapshot)
                }
                assertArrayEquals(sample, seen.getValue(PhotoId(actual.head.documentId)))
            }
        }
    }

    @Test
    fun rejectsInconsistentOrUnsupportedZip64DirectoryBeforeStagingMedia() {
        val source = cut()
        val incompatible: List<(ByteBuffer, Int) -> Unit> = listOf(
            { b, i -> b.putLong(i + 4, 45) },
            { b, i -> b.putInt(i + 16, 1) },
            { b, i -> b.putInt(i + 56 + 16, 2) },
            { b, i -> b.putLong(i + 56 + 8, i.toLong() - 1) },
            { b, i -> b.putLong(i + 24, 2) },
            { b, i -> b.putLong(i + 40, 1024L * 1024 + 1) },
            { b, i -> b.putLong(i + 48, -1) },
            { b, i -> b.putShort(i + 76 + 10, 3) }
        )
        incompatible.forEach { change ->
            val (file, end) = zip64Fixture(source)
            val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            change(bytes, end)
            file.writeBytes(bytes.array())
            var staged = false
            assertThrows(InvalidPortableBackup::class.java) {
                PortableBackupArchive.readZip64Candidate(file) { _, _ -> staged = true }
            }
            assertFalse(staged)
        }
    }

    @Test
    fun restoreChecksDeclaredMediaSizeBeforePassingAnyPhotoToStaging() {
        val source = cut()
        val file = folder.newFile()
        PortableBackupArchive.write(file, source) { sample }
        val shortage = IllegalStateException("Test capacity refusal")
        val reported = mutableListOf<Long>()
        var staged = 0
        val error = assertThrows(IllegalStateException::class.java) {
            PortableBackupArchive.readForRestore(file, beforeStagingMedia = {
                reported += it
                throw shortage
            }) { _, _ -> staged++ }
        }
        assertSame(shortage, error)
        assertEquals(listOf(2L * sample.size), reported)
        assertEquals(0, staged)
        val restored = PortableBackupArchive.readForRestore(file, beforeStagingMedia = { reported += it }) { _, _ -> staged++ }
        assertEquals(source.snapshotCutId, restored.snapshotCutId)
        assertEquals(2, staged)
        assertEquals(listOf(2L * sample.size, 2L * sample.size), reported)
    }

    @Test
    fun roundTripRetainsActualMediaAndEveryRevision() {
        val cut = cut()
        val file = folder.newFile()
        PortableBackupArchive.write(file, cut) { sample }
        val media = mutableMapOf<PhotoId, ByteArray>()
        val restored = PortableBackupArchive.read(file) { photo, bytes -> media[photo.id] = bytes }
        assertEquals(cut.backupId, restored.backupId)
        assertEquals(cut.snapshotCutId, restored.snapshotCutId)
        assertEquals(cut.nodes, restored.nodes)
        assertEquals(cut.documents.map { it.head to it.nodeId }, restored.documents.map { it.head to it.nodeId })
        for ((expected, actual) in cut.documents.zip(restored.documents)) {
            for ((before, after) in expected.revisions.zip(actual.revisions)) {
                assertEquals(before.copy(snapshot = after.snapshot), after)
                assertArrayEquals(before.snapshot, after.snapshot)
                assertEquals(SnapshotCodec.decode(before.snapshot), SnapshotCodec.decode(after.snapshot))
            }
            assertArrayEquals(sample, media.getValue(PhotoId(expected.head.documentId)))
        }
    }

    @Test
    fun copyPlanUsesDisjointIdentitiesAndKeepsExactMeasurementsAndMedia() {
        val original = cut()
        val plan = planPortableBackupCopy(original)
        assertNotEquals(original.backupId, plan.remapped.backupId)
        assertNotEquals(original.snapshotCutId, plan.remapped.snapshotCutId)
        val allOldNodes = original.nodes.map { it.id }.toSet()
        assertTrue(plan.remapped.nodes.none { it.id in allOldNodes })
        val newByName = plan.remapped.nodes.associateBy { it.name }
        assertEquals(newByName.getValue("Zakázka").id, newByName.getValue("Složka").parentId)
        assertEquals(newByName.getValue("Cvičný").id, newByName.getValue("Zakázka").parentId)
        assertEquals(listOf(null, newByName.getValue("Složka").id), plan.remapped.documents.map { it.nodeId })
        for ((old, copied) in original.documents.zip(plan.remapped.documents)) {
            assertNotEquals(old.head.documentId, copied.head.documentId)
            assertNotEquals(old.head.storageGeneration, copied.head.storageGeneration)
            assertTrue(old.revisions.map { it.revisionId }.intersect(copied.revisions.map { it.revisionId }.toSet()).isEmpty())
            for ((before, after) in old.revisions.zip(copied.revisions)) {
                assertNotEquals(before.saveOperationId, after.saveOperationId)
                assertEquals(before.editGeneration, after.editGeneration)
                val oldSnapshot = SnapshotCodec.decode(before.snapshot)
                val newSnapshot = SnapshotCodec.decode(after.snapshot)
                assertEquals(plan.photosBySourceMediaId.getValue(oldSnapshot.photo.mediaId), newSnapshot.photo)
                assertNotEquals(oldSnapshot.photo.mediaId, newSnapshot.photo.mediaId)
                assertEquals(oldSnapshot.photo.sha256, newSnapshot.photo.sha256)
                assertEquals(oldSnapshot.showNotes, newSnapshot.showNotes)
                for ((a, b) in oldSnapshot.dimensions.zip(newSnapshot.dimensions)) {
                    assertNotEquals(a.id, b.id)
                    assertEquals(a.copy(id = b.id, photoId = b.photoId), b)
                    assertEquals(newSnapshot.photo.id, b.photoId)
                }
            }
        }
    }

    @Test
    fun copyHistoryPrototypeRetainsOriginalEvidenceWithoutAllocatingRetiredAssets() {
        val original = cut()
        val destination = original.nodes.single { it.kind == OrganizationKind.FOLDER }
        val copies = planOrganizationPhotoCopy(original.documents, destination)
        val links = copies.photos.map { row ->
            PhotoCopyOrigin(row.target.head.documentId, row.source.head.documentId,
                checkNotNull(row.source.head.revisionId))
        }.sortedBy { it.sourceId }
        val retired = links.first()
        val surviving = links.last()
        val receipt = PhotoCopyReceipt(copies.intent.operationId, sha256(sample), destination.id, links)
        val operation = BackupCopyOperation(copies.intent, receipt, setOf(retired.targetId))
        val archived = original.copy(documents = original.documents.filter { it.head.documentId == surviving.sourceId } +
            copies.photos.map { it.target }.filter { it.head.documentId == surviving.targetId },
            copyOperations = listOf(operation))
        val archive = folder.newFile()
        PortableBackupArchive.writeRetiredCopyTargetCandidate(archive, archived) { sample }
        val read = PortableBackupArchive.readRetiredCopyTargetCandidate(archive)
        val supplied = sequenceOf(UUID.fromString(retired.targetId), UUID.fromString(retired.sourceId),
            copies.intent.operationId, UUID.fromString(retired.sourceRevision))
            .plus(generateSequence { UUID.randomUUID() }).iterator()
        val digest = sha256(archive.readBytes())
        val result = planPortableBackupHistoryImport(read, digest, supplied::next)
        val remapped = result.content.remapped
        assertEquals(archived.backupId, result.archiveId)
        assertEquals(archived.snapshotCutId, result.archiveCutId)
        assertEquals(digest, result.archiveSha256)
        assertTrue(remapped.copyOperations.isEmpty())
        val audit = result.audit.single()
        assertEquals(operation, audit.archiveOperation)
        assertNotEquals(destination.id, audit.localDestinationId)
        val retiredLink = audit.links.single { it.archiveTargetId == retired.targetId }
        assertNull(retiredLink.localTargetId)
        assertNull(retiredLink.localSourceId)
        assertNull(retiredLink.localSourceRevisionId)
        val live = audit.links.single { it.archiveTargetId == surviving.targetId }
        val localSource = remapped.documents.single { it.head.documentId == live.localSourceId }
        val localTarget = remapped.documents.single { it.head.documentId == live.localTargetId }
        assertEquals(localSource.head.revisionId, live.localSourceRevisionId)
        assertNotEquals(surviving.sourceRevision, live.localSourceRevisionId)
        assertNotEquals(surviving.targetId, live.localTargetId)
        assertEquals(firstMeasurement(archived.documents.last()), firstMeasurement(localTarget))
        assertTrue(remapped.documents.none { it.head.documentId == retired.targetId || it.head.documentId == retired.sourceId })
        assertThrows(UnsupportedBackupCopy::class.java) { planPortableBackupCopy(read) }
        assertEquals(digest, sha256(archive.readBytes()))
    }

    private fun historyBackup(): BackupWithImportedHistory {
        val base = cut()
        val destination = base.nodes.single { it.kind == OrganizationKind.FOLDER }
        val copy = planOrganizationPhotoCopy(base.documents, destination)
        val links = copy.photos.map {
            PhotoCopyOrigin(it.target.head.documentId, it.source.head.documentId, checkNotNull(it.source.head.revisionId))
        }.sortedBy { it.sourceId }
        val receipt = PhotoCopyReceipt(copy.intent.operationId, sha256(sample), destination.id, links)
        val retired = links.first().targetId
        val archive = base.copy(documents = base.documents + copy.photos.map { it.target }.filter { it.head.documentId != retired },
            copyOperations = listOf(BackupCopyOperation(copy.intent, receipt, setOf(retired))))
        val imported = planPortableBackupHistoryImport(archive, sha256(sample))
        return BackupWithImportedHistory(imported.content.remapped,
            listOf(ImportedCopyHistoryEvidence.fromPlan(UUID.randomUUID(), imported)))
    }

    @Test
    fun optInV6PreservesDetachedHistoryAndRetirementWithoutNativeOperations() {
        val backup = historyBackup()
        val evidence = backup.history.single()
        val link = evidence.audit.single().links.single { it.localTargetId != null }
        val localRetired = checkNotNull(link.localTargetId)
        val trimmed = backup.copy(cut = backup.cut.copy(
            documents = backup.cut.documents.filterNot { it.head.documentId == localRetired }),
            history = listOf(evidence.copy(locallyRetiredTargets = setOf(localRetired))))
        val file = folder.newFile()
        PortableBackupArchive.writeImportedHistoryCandidate(file, trimmed) { sample }
        assertEquals(6, formatVersion(file))
        var staged = 0
        val decoded = PortableBackupArchive.readImportedHistoryCandidate(file) { _, bytes ->
            assertArrayEquals(sample, bytes)
            staged++
        }
        assertEquals(trimmed.history, decoded.history)
        assertEquals(trimmed.cut.documents.map { it.head }, decoded.cut.documents.map { it.head })
        assertEquals(trimmed.cut.documents.map(::firstMeasurement), decoded.cut.documents.map(::firstMeasurement))
        assertEquals(trimmed.cut.documents.size, staged)
        assertTrue(decoded.cut.copyOperations.isEmpty())
        assertTrue(decoded.cut.trashEntries.isEmpty())
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.readRetiredCopyTargetCandidate(file) { _, _ -> fail("Legacy reader must not stage V6 media") }
        }
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.readZip64ForCopyPreparation(file, { fail("Unexpected staging budget") },
                { _, _ -> fail("Existing copy handler must not stage V6 media") }, {}, true, true)
        }
    }

    @Test
    fun occupiedReimportRemapsCarriedAndNativeHistoryWithoutRevivingRetiredPhotos() {
        val backup = historyBackup()
        val previous = backup.history.single()
        val retired = checkNotNull(previous.audit.single().links.single { it.localTargetId != null }.localTargetId)
        val before = backup.cut.documents.filterNot { it.head.documentId == retired }
        val nested = backup.cut.nodes.single { it.kind == OrganizationKind.FOLDER }
        val job = backup.cut.nodes.single { it.kind == OrganizationKind.JOB }
        val copied = planOrganizationPhotoCopy(listOf(before.first()), nested)
        val newTarget = copied.photos.single().target
        val native = BackupCopyOperation(copied.intent, PhotoCopyReceipt(copied.intent.operationId, sha256(sample), nested.id,
            listOf(PhotoCopyOrigin(newTarget.head.documentId, before.first().head.documentId,
                checkNotNull(before.first().head.revisionId)))))
        val both = backup.copy(cut = backup.cut.copy(
            documents = before + newTarget, copyOperations = listOf(native),
            organizationTrash = listOf(OrganizationTrashMarker(nested.id, job.id, id(), 10))),
            history = listOf(previous.copy(locallyRetiredTargets = setOf(retired))))
        val file = folder.newFile()
        PortableBackupArchive.writeImportedHistoryCandidate(file, both) { sample }
        val loaded = PortableBackupArchive.readImportedHistoryCandidate(file)
        val forced = sequenceOf(retired, previous.importOperation.toString(), previous.archiveId, previous.archiveCutId,
            previous.audit.single().archiveOperation.receipt.origins.first().sourceId)
            .map(UUID::fromString).plus(generateSequence(UUID::randomUUID)).iterator()
        val planned = planPortableBackupDetachedReimport(loaded, forced::next)
        val newCut = planned.content.remapped
        assertTrue(newCut.copyOperations.isEmpty())
        assertEquals(1, newCut.organizationTrash.size)
        assertEquals(10L, newCut.organizationTrash.single().trashedAt)
        assertEquals(both.cut.documents.size, newCut.documents.size)
        assertEquals(both.cut.documents.map(::firstMeasurement), newCut.documents.map(::firstMeasurement))
        assertEquals(native, planned.nativeAudit.single().archiveOperation)
        val after = planned.carried.single()
        assertEquals(previous.archiveId, after.archiveId)
        assertEquals(previous.archiveCutId, after.archiveCutId)
        assertEquals(previous.archiveSha256, after.archiveSha256)
        assertNotEquals(previous.importOperation, after.importOperation)
        val originalAudit = previous.audit.single()
        val newAudit = after.audit.single()
        assertEquals(originalAudit.archiveOperation, newAudit.archiveOperation)
        assertNotEquals(originalAudit.localDestinationId, newAudit.localDestinationId)
        assertEquals(originalAudit.links.map { it.archiveTargetId }, newAudit.links.map { it.archiveTargetId })
        val newRetired = after.locallyRetiredTargets.single()
        assertNotEquals(retired, newRetired)
        assertTrue(newCut.documents.none { it.head.documentId in setOf(retired, newRetired) })
        val mappedSource = newCut.documents.single { it.head.documentId == newAudit.links.single { it.localTargetId == newRetired }.localSourceId }
        assertEquals(mappedSource.head.revisionId, newAudit.links.single { it.localTargetId == newRetired }.localSourceRevisionId)
        assertEquals(null, newAudit.links.single { it.archiveTargetId in originalAudit.archiveOperation.retiredTargetIds }.localTargetId)
        val normalized = folder.newFile()
        PortableBackupArchive.writeImportedHistoryCandidate(normalized, BackupWithImportedHistory(newCut, planned.carried)) { sample }
        assertEquals(planned.carried, PortableBackupArchive.readImportedHistoryCandidate(normalized).history)
    }

    @Test
    fun fullBackupAfterVerifiedRetirementKeepsChainWithoutRevivingFormerCopy() {
        val base = cut()
        val destination = base.nodes.single { it.kind == OrganizationKind.FOLDER }
        val origin = base.documents.last()
        val first = planOrganizationPhotoCopy(listOf(origin), destination)
        val middle = first.photos.single().target
        val second = planOrganizationPhotoCopy(listOf(middle), destination)
        val last = second.photos.single().target
        fun receipt(plan: OrganizationPhotoCopyPlan, from: BackupDocument, to: BackupDocument): BackupCopyOperation =
            BackupCopyOperation(plan.intent, PhotoCopyReceipt(plan.intent.operationId, sha256(sample), destination.id,
                listOf(PhotoCopyOrigin(to.head.documentId, from.head.documentId, checkNotNull(from.head.revisionId)))))
        val input = base.copy(documents = base.documents + middle + last, copyOperations =
            listOf(receipt(first, origin, middle), receipt(second, middle, last)))
        val remapped = planPortableBackupHistoryImport(input, sha256(sample))
        val earlier = ImportedCopyHistoryEvidence.fromPlan(UUID.randomUUID(), remapped)
        val middleId = checkNotNull(earlier.audit.first().links.single().localTargetId)
        val whole = remapped.content.remapped
        val after = whole.copy(documents = whole.documents.filterNot { it.head.documentId == middleId })
        assertThrows(InvalidPortableBackup::class.java) {
            projectCompletedHistoryRetirements(after, earlier, emptySet(), emptySet())
        }
        val projected = projectCompletedHistoryRetirements(after, earlier, setOf(middleId), emptySet())
        assertEquals(earlier.audit.map { it.archiveOperation }, projected.audit.map { it.archiveOperation })
        assertEquals(setOf(middleId), projected.locallyRetiredTargets)
        assertEquals(middleId, projected.audit.last().links.single().localSourceId)
        assertNull(projected.audit.last().links.single().localSourceRevisionId)
        val file = folder.newFile()
        PortableBackupArchive.writeImportedHistoryCandidate(file, BackupWithImportedHistory(after, listOf(projected))) { sample }
        val recovered = PortableBackupArchive.readImportedHistoryCandidate(file)
        assertTrue(recovered.cut.documents.none { it.head.documentId == middleId })
        assertEquals(listOf(projected), recovered.history)
        val copied = planPortableBackupDetachedReimport(recovered)
        val carried = copied.carried.single()
        assertEquals(carried.locallyRetiredTargets.single(), carried.audit.last().links.single().localSourceId)
        assertTrue(copied.content.remapped.documents.none { it.head.documentId in carried.locallyRetiredTargets })
        assertEquals(after.documents.size, copied.content.remapped.documents.size)
    }

    @Test
    fun occupiedReimportRefusesConflictingDeclarationsAndNeverUsesAnArchivedIdentity() {
        val backup = historyBackup()
        val original = backup.history.single()
        assertThrows(InvalidPortableBackup::class.java) {
            planPortableBackupDetachedReimport(backup.copy(history = listOf(original, original)))
        }
        assertThrows(InvalidPortableBackup::class.java) {
            planPortableBackupDetachedReimport(backup, nextIdentity = { original.importOperation })
        }
    }

    @Test
    fun omittedTrashDropsItsMediaAndLocalLinksWithoutRecordingDeletion() {
        val backup = historyBackup()
        val previous = backup.history.single()
        val audit = previous.audit.single()
        val link = audit.links.single { it.localTargetId != null }
        val target = checkNotNull(link.localTargetId)
        val destination = backup.cut.nodes.single { it.id == audit.localDestinationId }
        val full = backup.cut.copy(organizationTrash = listOf(
            OrganizationTrashMarker(destination.id, checkNotNull(destination.parentId), id(), 12)))
        val selected = selectPortableBackupTrash(full, includeTrash = false)
        val projection = projectHistoryWithoutTrash(full, selected, backup.history)
        val projected = projection.single()
        assertFalse(selected.includesTrash)
        assertTrue(selected.organizationTrash.isEmpty())
        assertTrue(selected.documents.none { it.head.documentId == target })
        assertTrue(selected.nodes.none { it.id == destination.id })
        assertTrue(full.documents.any { it.head.documentId == target })
        assertTrue(projected.locallyRetiredTargets.isEmpty())
        assertTrue(link.archiveTargetId in projected.omittedArchiveTargets)
        assertEquals(audit.archiveOperation, projected.audit.single().archiveOperation)
        assertNull(projected.audit.single().localDestinationId)
        assertNull(projected.audit.single().links.single { it.archiveTargetId == link.archiveTargetId }.localTargetId)

        val file = folder.newFile()
        PortableBackupArchive.writeImportedHistoryCandidate(file, BackupWithImportedHistory(selected, projection)) { sample }
        val recovered = PortableBackupArchive.readImportedHistoryCandidate(file)
        assertFalse(recovered.cut.includesTrash)
        assertEquals(projection, recovered.history)
        val copied = planPortableBackupDetachedReimport(recovered)
        assertEquals(selected.documents.map(::firstMeasurement), copied.content.remapped.documents.map(::firstMeasurement))
        assertEquals(projected.omittedArchiveTargets, copied.carried.single().omittedArchiveTargets)
        assertTrue(copied.carried.single().locallyRetiredTargets.isEmpty())
        assertTrue(copied.carried.single().audit.single().links.none { it.localTargetId != null })
    }

    @Test
    fun v6InvalidHistoryFailsBeforeWriteAndWithoutStaging() {
        val backup = historyBackup()
        val evidence = backup.history.single()
        val item = evidence.audit.single()
        val live = item.links.single { it.localTargetId != null }
        val wrongSource = backup.cut.documents.single { it.head.documentId == live.localTargetId }
        val misbound = evidence.copy(audit = listOf(item.copy(links = item.links.map {
            if (it == live) it.copy(localSourceRevisionId = wrongSource.head.revisionId) else it
        })))
        for (invalid in listOf(
            backup.copy(history = listOf(misbound)),
            backup.copy(history = listOf(evidence, evidence)),
            backup.copy(history = listOf(evidence, evidence.copy(importOperation = UUID.randomUUID()))),
            backup.copy(history = listOf(evidence.copy(locallyRetiredTargets = setOf(checkNotNull(live.localTargetId))))),
            backup.copy(history = listOf(evidence.copy(omittedArchiveTargets = setOf(live.archiveTargetId)))),
        )) {
            val blank = folder.newFile()
            assertThrows(InvalidPortableBackup::class.java) {
                PortableBackupArchive.writeImportedHistoryCandidate(blank, invalid) { fail("Unexpected media read"); sample }
            }
            assertEquals(0, blank.length())
        }
        val file = folder.newFile()
        PortableBackupArchive.writeImportedHistoryCandidate(file, backup) { sample }
        val header = ZipFile(file).use { zip -> zip.entries().nextElement().name }
        val digest = ZipFile(file).use { zip -> zip.entries().asSequence().drop(1).first().name }
        val encoded = ImportedCopyHistoryCodec.encode(evidence)
        val oldManifest = ZipFile(file).use { zip -> zip.getInputStream(zip.getEntry(header)).readBytes() }
        val bundleCountOffset = oldManifest.size - encoded.size - 4 - 16 - 2 - 64 - 4
        for (changed in listOf(
            oldManifest.copyOf().apply { ByteBuffer.wrap(this).putInt(bundleCountOffset, 257) },
            oldManifest.copyOf().apply { ByteBuffer.wrap(this).putInt(oldManifest.size - encoded.size - 4, 4 * 1024 * 1024 + 1) },
            oldManifest.copyOf(oldManifest.size - 1),
        )) {
            val invalid = rezip(file) { name, bytes ->
                when (name) {
                    header -> changed
                    digest -> sha256(changed).toByteArray(Charsets.US_ASCII)
                    else -> bytes
                }
            }
            assertThrows(InvalidPortableBackup::class.java) {
                PortableBackupArchive.readImportedHistoryCandidate(invalid) { _, _ -> fail("Unexpected media staging") }
            }
        }
    }

    @Test
    fun optInWithNoEvidenceKeepsEarlierManifestBytesAcrossAllVersions() {
        val base = cut()
        val job = base.nodes.single { it.kind == OrganizationKind.JOB }
        val source = base.documents.first()
        val plan = planOrganizationPhotoCopy(listOf(source), job)
        val target = plan.photos.single().target
        val receipt = PhotoCopyReceipt(plan.intent.operationId, sha256(sample), job.id,
            listOf(PhotoCopyOrigin(target.head.documentId, source.head.documentId, checkNotNull(source.head.revisionId))))
        val v2 = base.copy(documents = base.documents + target,
            copyOperations = listOf(BackupCopyOperation(plan.intent, receipt)))
        val v3 = v2.copy(trashEntries = listOf(PhotoTrashEntry(source.head.documentId, null, id(), 12)))
        val v4 = v3.copy(organizationTrash = listOf(OrganizationTrashMarker(job.id, checkNotNull(job.parentId), id(), 13)))
        val v5 = v4.copy(documents = base.documents, copyOperations = listOf(
            BackupCopyOperation(plan.intent, receipt, setOf(target.head.documentId))))
        for ((i, original) in listOf(base, v2, v3, v4, v5).withIndex()) {
            val old = folder.newFile()
            PortableBackupArchive.writeRetiredCopyTargetCandidate(old, original) { sample }
            val new = folder.newFile()
            PortableBackupArchive.writeImportedHistoryCandidate(new, BackupWithImportedHistory(original, emptyList())) { sample }
            fun manifest(file: File) = ZipFile(file).use { zip -> zip.getInputStream(zip.entries().nextElement()).readBytes() }
            assertEquals(i + 1, formatVersion(new))
            assertArrayEquals(manifest(old), manifest(new))
            assertTrue(PortableBackupArchive.readImportedHistoryCandidate(old).history.isEmpty())
        }
    }

    @Test
    fun copyHistoryPrototypeRejectsPresentRevisionClaimedByAnotherDocumentButPreservesAbsentRevision() {
        val original = cut()
        val destination = original.nodes.single { it.kind == OrganizationKind.FOLDER }
        val plan = planOrganizationPhotoCopy(listOf(original.documents.first()), destination)
        val copy = plan.photos.single()
        val archivedDocuments = original.documents + copy.target
        fun backupClaim(revision: String): BackupCut {
            val pin = plan.intent.sources.single()
            val intent = plan.intent.copy(sources = listOf(pin.copy(head = pin.head.copy(revisionId = revision))))
            val origin = PhotoCopyOrigin(copy.target.head.documentId, pin.head.documentId, revision)
            return original.copy(documents = archivedDocuments, copyOperations = listOf(BackupCopyOperation(
                intent, PhotoCopyReceipt(intent.operationId, sha256(sample), destination.id, listOf(origin)))))
        }
        val wrong = backupClaim(checkNotNull(original.documents.last().head.revisionId))
        assertThrows(InvalidPortableBackup::class.java) { planPortableBackupHistoryImport(wrong, sha256(sample)) }
        val historical = backupClaim(id())
        val planned = planPortableBackupHistoryImport(historical, sha256(sample))
        val audit = planned.audit.single()
        assertEquals(historical.copyOperations.single(), audit.archiveOperation)
        assertNotNull(audit.links.single().localSourceId)
        assertNull(audit.links.single().localSourceRevisionId)
        assertNotNull(audit.links.single().localTargetId)
    }

    @Test
    fun retiredCopyTargetsRoundTripWithUnchangedReceiptsAndNoRetiredMedia() {
        val original = cut()
        val destination = original.nodes.single { it.kind == OrganizationKind.FOLDER }
        val plan = planOrganizationPhotoCopy(original.documents, destination)
        val links = plan.photos.map { row ->
            PhotoCopyOrigin(row.target.head.documentId, row.source.head.documentId,
                checkNotNull(row.source.head.revisionId))
        }.sortedBy { it.sourceId }
        val receipt = PhotoCopyReceipt(plan.intent.operationId, sha256(sample), destination.id, links)
        val operation = BackupCopyOperation(plan.intent, receipt)
        for (retired in listOf(setOf(links.first().targetId), links.mapTo(hashSetOf()) { it.targetId })) {
            val surviving = plan.photos.map { it.target }.filterNot { it.head.documentId in retired }
            val source = original.copy(documents = surviving,
                copyOperations = listOf(operation.copy(retiredTargetIds = retired)))
            val file = folder.newFile()
            PortableBackupArchive.writeRetiredCopyTargetCandidate(file, source) { photo ->
                assertFalse(photo.id.documentId in retired)
                sample
            }
            assertEquals(5, formatVersion(file))
            assertCopyHistoryRefusedBeforeMedia(file, UnsupportedBackupCopyReason.COPY_PROVENANCE)
            assertEquals(UnsupportedBackupCopyReason.COPY_PROVENANCE, assertThrows(UnsupportedBackupCopy::class.java) {
                PortableBackupArchive.readZip64ForCopyPreparation(file, { fail() }, { _, _ -> fail() }, {},
                    allowOrganizationTrash = true)
            }.reason)
            val restored = PortableBackupArchive.readRetiredCopyTargetCandidate(file)
            assertEquals(source.copyOperations, restored.copyOperations)
            assertEquals(surviving.map { it.head }, restored.documents.map { it.head })
            assertEquals(surviving.map { it.nodeId }, restored.documents.map { it.nodeId })
            restored.documents.zip(surviving).forEach { (a, b) ->
                a.revisions.zip(b.revisions).forEach { (l, r) -> assertArrayEquals(r.snapshot, l.snapshot) }
            }
            assertThrows(InvalidPortableBackup::class.java) { PortableBackupArchive.read(file) }
            assertThrows(InvalidPortableBackup::class.java) { PortableBackupArchive.readOrganizationTrashCandidate(file) }
            assertEquals(UnsupportedBackupCopyReason.COPY_PROVENANCE,
                assertThrows(UnsupportedBackupCopy::class.java) { planPortableBackupCopy(restored) }.reason)
            assertThrows(InvalidPortableBackup::class.java) {
                PortableBackupArchive.writeOrganizationTrashCandidate(folder.newFile(), source) { sample }
            }
        }
        val full = original.copy(documents = plan.photos.map { it.target }, copyOperations = listOf(operation))
        val legacy = folder.newFile()
        PortableBackupArchive.writeOrganizationTrashCandidate(legacy, full) { sample }
        assertCopyHistoryRefusedBeforeMedia(legacy, UnsupportedBackupCopyReason.COPY_PROVENANCE)
        assertEquals(2, formatVersion(legacy))
        assertEquals(full.copyOperations, PortableBackupArchive.readRetiredCopyTargetCandidate(legacy).copyOperations)
    }

    @Test
    fun invalidCopyTargetRetirementCannotHideCorruptionOrStageMedia() {
        val original = cut()
        val destination = original.nodes.single { it.kind == OrganizationKind.FOLDER }
        val plan = planOrganizationPhotoCopy(original.documents.take(1), destination)
        val item = plan.photos.single()
        val target = item.target.head.documentId
        val origin = PhotoCopyOrigin(target, item.source.head.documentId, checkNotNull(item.source.head.revisionId))
        val receipt = PhotoCopyReceipt(plan.intent.operationId, sha256(sample), destination.id, listOf(origin))
        val operation = BackupCopyOperation(plan.intent, receipt, setOf(target))
        val retired = original.copy(copyOperations = listOf(operation))
        val wrongOwner = original.documents.last().head
        val alias = item.source.head.copy(revisionId = wrongOwner.revisionId,
            storageGeneration = wrongOwner.storageGeneration, previousRevisionId = wrongOwner.previousRevisionId)
        val aliased = operation.copy(intent = operation.intent.copy(sources = listOf(PhotoCopySourcePin(alias, null))),
            receipt = receipt.copy(origins = listOf(origin.copy(sourceRevision = checkNotNull(alias.revisionId)))))
        val badCuts = listOf(
            retired.copy(copyOperations = listOf(aliased)),
            retired.copy(copyOperations = listOf(operation.copy(retiredTargetIds = emptySet()))),
            retired.copy(copyOperations = listOf(operation.copy(retiredTargetIds = setOf(id())))),
            retired.copy(documents = retired.documents + item.target),
        )
        for (bad in badCuts) {
            val f = folder.newFile()
            assertThrows(InvalidPortableBackup::class.java) {
                PortableBackupArchive.writeRetiredCopyTargetCandidate(f, bad) { error("must not access media") }
            }
            assertEquals(0L, f.length())
        }
        val file = folder.newFile()
        PortableBackupArchive.writeRetiredCopyTargetCandidate(file, retired) { sample }
        val originalBytes = ZipFile(file).use { zip ->
            zip.getInputStream(zip.getEntry("craftplan-backup.bin")).use { it.readBytes() }
        }
        val needle = target.toByteArray(Charsets.UTF_8)
        val hit = (0..originalBytes.size - needle.size).single { i ->
            needle.indices.all { j -> originalBytes[i + j] == needle[j] }
        } + needle.size
        assertEquals(1, originalBytes[hit].toInt())
        for (state in listOf(0, 2)) {
            val changed = originalBytes.copyOf().apply { this[hit] = state.toByte() }
            val forged = rezip(file) { name, bytes ->
                when (name) {
                    "craftplan-backup.bin" -> changed
                    "craftplan-backup.sha256" -> sha256(changed).toByteArray(Charsets.US_ASCII)
                    else -> bytes
                }
            }
            var staged = false
            assertThrows(InvalidPortableBackup::class.java) {
                PortableBackupArchive.readRetiredCopyTargetCandidate(forged) { _, _ -> staged = true }
            }
            assertFalse(staged)
        }
    }

    @Test
    fun consumesLegacyArchiveAndRoundTripsCompletedCopyProvenanceOnlyInVersionTwo() {
        val original = cut()
        val legacy = folder.newFile()
        PortableBackupArchive.write(legacy, original) { sample }
        assertEquals(1, formatVersion(legacy))
        assertTrue(PortableBackupArchive.read(legacy) { _, _ -> }.copyOperations.isEmpty())
        assertEquals(original.backupId, PortableBackupArchive.readZip64Candidate(legacy).backupId)

        val destination = original.nodes.single { it.kind == OrganizationKind.FOLDER }
        val plan = planOrganizationPhotoCopy(original.documents, destination)
        val links = plan.photos.map { copy ->
            PhotoCopyOrigin(copy.target.head.documentId, copy.source.head.documentId,
                checkNotNull(copy.source.head.revisionId))
        }.sortedBy { it.sourceId }
        val receipt = PhotoCopyReceipt(plan.intent.operationId, sha256(sample), destination.id, links)
        val upgraded = original.copy(documents = original.documents + plan.photos.map { it.target },
            copyOperations = listOf(BackupCopyOperation(plan.intent, receipt)))
        val file = folder.newFile()
        PortableBackupArchive.write(file, upgraded) { sample }
        assertEquals(2, formatVersion(file))
        assertEquals(upgraded.copyOperations, PortableBackupArchive.readZip64Candidate(file).copyOperations)
        val media = mutableMapOf<PhotoId, ByteArray>()
        val restored = PortableBackupArchive.read(file) { photo, bytes -> media[photo.id] = bytes }
        assertEquals(upgraded.copyOperations, restored.copyOperations)
        assertEquals(UnsupportedBackupCopyReason.COPY_PROVENANCE,
            assertThrows(UnsupportedBackupCopy::class.java) { planPortableBackupCopy(restored) }.reason)
        assertEquals(upgraded.documents.map { it.head }, restored.documents.map { it.head })
        assertEquals(4, media.size)
        media.values.forEach { assertArrayEquals(sample, it) }

        val selfReference = links.first().copy(targetId = links.first().sourceId)
        val forged = upgraded.copy(copyOperations = listOf(BackupCopyOperation(plan.intent,
            receipt.copy(origins = listOf(selfReference, links.last())))))
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.write(folder.newFile(), forged) { sample }
        }
        val missingTarget = upgraded.copy(documents = original.documents)
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.write(folder.newFile(), missingTarget) { sample }
        }
    }

    @Test
    fun historicalCopySourceMayBeAbsentButItsSurvivingTargetAndReceiptRoundTrip() {
        val original = cut()
        val destination = original.nodes.single { it.kind == OrganizationKind.FOLDER }
        val plan = planOrganizationPhotoCopy(listOf(original.documents.first()), destination)
        val copy = plan.photos.single()
        val source = copy.source.head
        val origin = PhotoCopyOrigin(copy.target.head.documentId, source.documentId, checkNotNull(source.revisionId))
        val receipt = PhotoCopyReceipt(plan.intent.operationId, sha256(sample), destination.id, listOf(origin))
        val operation = BackupCopyOperation(plan.intent, receipt)
        // The source is intentionally absent. The target still owns a separate
        // document, its snapshots and its own stored media.
        val historical = original.copy(documents = listOf(copy.target), copyOperations = listOf(operation))
        val file = folder.newFile()
        PortableBackupArchive.write(file, historical) { photo ->
            assertEquals(copy.target.head.documentId, photo.id.documentId)
            sample
        }
        assertEquals(2, formatVersion(file))
        val restored = PortableBackupArchive.read(file) { photo, data ->
            assertEquals(copy.target.head.documentId, photo.id.documentId)
            assertArrayEquals(sample, data)
        }
        assertEquals(listOf(operation), restored.copyOperations)
        assertEquals(copy.target.head, restored.documents.single().head)
        assertEquals(copy.target.nodeId, restored.documents.single().nodeId)
        copy.target.revisions.zip(restored.documents.single().revisions).forEach { (expected, actual) ->
            assertArrayEquals(expected.snapshot, actual.snapshot)
        }
        assertEquals(listOf(operation), PortableBackupArchive.readZip64Candidate(file).copyOperations)

        // This is not a relaxation for a missing target, even when the source still exists.
        val missingTarget = historical.copy(documents = listOf(copy.source))
        assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.write(folder.newFile(), missingTarget) { sample }
        }
    }

    @Test
    fun versionThreeCarriesTrashedAndRecoveredPhotosWithoutDroppingCopyProvenance() {
        val original = cut()
        val destination = original.nodes.single { it.kind == OrganizationKind.FOLDER }
        val plan = planOrganizationPhotoCopy(listOf(original.documents.first()), destination)
        val copy = plan.photos.single()
        val source = copy.source.head
        val origin = PhotoCopyOrigin(copy.target.head.documentId, source.documentId, checkNotNull(source.revisionId))
        val receipt = PhotoCopyReceipt(plan.intent.operationId, sha256(sample), destination.id, listOf(origin))
        val placed = original.documents.last()
        val marked = listOf(
            PhotoTrashEntry(placed.head.documentId, placed.nodeId, id(), 12),
            PhotoTrashEntry(copy.target.head.documentId, id(), id(), 13, restoredToRecovery = true),
        )
        val withTrash = original.copy(documents = listOf(original.documents.first(), placed.copy(nodeId = null),
            copy.target.copy(nodeId = null)), copyOperations = listOf(BackupCopyOperation(plan.intent, receipt)),
            trashEntries = marked)
        val file = folder.newFile()
        PortableBackupArchive.write(file, withTrash) { sample }
        assertEquals(3, formatVersion(file))
        assertEquals(marked, PortableBackupArchive.readZip64Candidate(file).trashEntries)
        val bytes = hashSetOf<PhotoId>()
        val restored = PortableBackupArchive.read(file) { photo, data ->
            assertArrayEquals(sample, data)
            bytes.add(photo.id)
        }
        assertEquals(marked, restored.trashEntries)
        assertEquals(withTrash.copyOperations, restored.copyOperations)
        assertEquals(withTrash.documents.map { it.head }, restored.documents.map { it.head })
        assertEquals(withTrash.documents.map { PhotoId(it.head.documentId) }.toSet(), bytes)
        withTrash.documents.zip(restored.documents).forEach { (old, actual) ->
            old.revisions.zip(actual.revisions).forEach { (a, b) -> assertArrayEquals(a.snapshot, b.snapshot) }
        }

        val withoutCopy = withTrash.copy(copyOperations = emptyList())
        val noCopyFile = folder.newFile()
        PortableBackupArchive.write(noCopyFile, withoutCopy) { sample }
        assertEquals(marked, PortableBackupArchive.read(noCopyFile).trashEntries)
        assertEquals(UnsupportedBackupCopyReason.COPY_PROVENANCE,
            assertThrows(UnsupportedBackupCopy::class.java) { planPortableBackupCopy(withTrash) }.reason)

        val copyPlan = planPortableBackupCopy(withoutCopy).remapped
        val newTrash = copyPlan.trashEntries
        assertEquals(marked.map { it.trashedAt }, newTrash.map { it.trashedAt })
        assertEquals(marked.map { it.restoredToRecovery }, newTrash.map { it.restoredToRecovery })
        assertEquals(copyPlan.documents.drop(1).map { it.head.documentId }, newTrash.map { it.photoId })
        assertTrue(copyPlan.documents.drop(1).all { it.nodeId == null })
        assertEquals(copyPlan.nodes.single { it.kind == OrganizationKind.FOLDER }.id, newTrash.first().originalNodeId)
        assertTrue(newTrash.last().originalNodeId != null &&
            copyPlan.nodes.none { it.id == newTrash.last().originalNodeId })
        assertTrue(marked.map { it.token }.intersect(newTrash.map { it.token }.toSet()).isEmpty())

        val copiedFile = folder.newFile()
        PortableBackupArchive.write(copiedFile, copyPlan) { sample }
        assertEquals(newTrash, PortableBackupArchive.read(copiedFile).trashEntries)
    }

    @Test
    fun copyPlanPreservesSharedTrashEventAndMissingLocationWithoutIdentityAliasing() {
        val base = cut()
        val token = id()
        val missing = id()
        val unplaced = base.documents.map { it.copy(nodeId = null) }
        val original = unplaced.map { PhotoTrashEntry(it.head.documentId, missing, token, 25) }
        val supplied = sequenceOf(UUID.fromString(token), UUID.fromString(missing))
            .plus(generateSequence { UUID.randomUUID() }).iterator()

        val result = planPortableBackupCopy(base.copy(documents = unplaced, trashEntries = original),
            supplied::next).remapped

        val first = result.trashEntries.first()
        assertNotEquals(token, first.token)
        assertNotEquals(missing, first.originalNodeId)
        assertEquals(1, result.trashEntries.map { it.token }.distinct().size)
        assertEquals(1, result.trashEntries.map { it.originalNodeId }.distinct().size)
        assertTrue(result.nodes.none { it.id == first.originalNodeId })
        for (row in result.trashEntries) {
            assertEquals(row.copy(restoredToRecovery = true),
                planPhotoTrashRestore(row, null, row, originalExists = false).recovery)
        }
    }

    @Test
    fun conflictingOrOrphanedTrashEntriesNeverProduceAnArchive() {
        val base = cut()
        val placed = base.documents.last()
        val row = PhotoTrashEntry(placed.head.documentId, placed.nodeId, id(), 5)
        val prepared = base.copy(documents = listOf(base.documents.first(), placed.copy(nodeId = null)))
        val invalid = listOf(
            base.copy(trashEntries = listOf(row)),
            prepared.copy(trashEntries = listOf(row, row.copy(token = id()))),
            prepared.copy(trashEntries = listOf(row.copy(photoId = id()))),
            prepared.copy(trashEntries = listOf(row.copy(originalNodeId = null, restoredToRecovery = true))),
            prepared.copy(trashEntries = listOf(row.copy(trashedAt = -1))),
        )
        for (cut in invalid) {
            val file = folder.newFile()
            assertThrows(InvalidPortableBackup::class.java) { PortableBackupArchive.write(file, cut) { sample } }
            assertEquals(0L, file.length())
        }
    }

    private fun formatVersion(file: File): Int = ZipFile(file).use { zip ->
        java.io.DataInputStream(zip.getInputStream(zip.getEntry("craftplan-backup.bin"))).use { input ->
            assertEquals(0x4350424B, input.readInt())
            input.readInt()
        }
    }

    @Test
    fun twoPhotosCannotShareTheSameDimensionIdentity() {
        val cut = cut()
        val shared = SnapshotCodec.decode(cut.documents.first().revisions.first().snapshot).dimensions.single().id
        val second = cut.documents.last()
        val head = second.revisions.first()
        val decoded = SnapshotCodec.decode(head.snapshot)
        val changed = SnapshotCodec.encode(decoded.copy(dimensions = listOf(decoded.dimensions.single().copy(id = shared))))
        val forged = second.copy(revisions = listOf(head.copy(snapshot = changed, snapshotDigest = sha256(changed))) +
            second.revisions.drop(1))
        val file = folder.newFile()
        val exception = assertThrows(InvalidPortableBackup::class.java) {
            PortableBackupArchive.write(file, cut.copy(documents = listOf(cut.documents.first(), forged))) { sample }
        }
        assertEquals("Shared dimension ID", exception.message)
        assertEquals(0L, file.length())
    }

    @Test
    fun replacedMediaWithValidZipCrcStillFailsDeclaredDigest() {
        val file = folder.newFile()
        PortableBackupArchive.write(file, cut()) { sample }
        var changed = false
        val forged = rezip(file) { name, bytes ->
            if (!changed && name.startsWith("media/")) {
                changed = true
                bytes.copyOf().apply { this[0] = 9 }
            } else bytes
        }
        assertTrue(changed)
        assertThrows(InvalidPortableBackup::class.java) { PortableBackupArchive.read(forged) }
    }

    @Test
    fun incompleteExtraAndUnsupportedArchiveDataIsRejectedBeforeStaging() {
        val file = folder.newFile()
        PortableBackupArchive.write(file, cut()) { sample }
        val bytes = file.readBytes()
        val truncated = folder.newFile().also { it.writeBytes(bytes.copyOf(bytes.size - 1)) }
        val extra = rezip(file, extra = true) { _, payload -> payload }
        val compressed = rezip(file, stored = false) { _, payload -> payload }
        val badManifest = rezip(file) { name, payload ->
            if (name == "craftplan-backup.bin") payload.copyOf().apply { this[0] = 0 } else payload
        }
        for (invalid in listOf(truncated, extra, compressed, badManifest)) {
            var staged = false
            assertThrows(InvalidPortableBackup::class.java) {
                PortableBackupArchive.read(invalid) { _, _ -> staged = true }
            }
            assertFalse(staged)
        }
    }

    @Test
    fun damagedGraphAndBrokenPreviousLinkAreNotExportable() {
        val base = cut()
        val saved = base.documents.last()
        val file = folder.newFile()
        val variants = listOf(
            base.copy(documents = base.documents + saved),
            base.copy(documents = listOf(saved.copy(nodeId = id()))),
            base.copy(documents = listOf(saved.copy(revisions = saved.revisions.take(1)))),
            base.copy(nodes = base.nodes.map { if (it.kind == OrganizationKind.FOLDER) it.copy(parentId = it.id) else it }),
        )
        for (broken in variants) {
            assertThrows(InvalidPortableBackup::class.java) { PortableBackupArchive.write(file, broken) { sample } }
            assertEquals(0L, file.length())
        }
    }

    @Test
    fun copyPreflightPinsExactlyOneProviderReadAndPreservesMeasurements() = runBlocking {
        val original = cut()
        val zip = zip64Fixture(original).first
        val scratch = folder.newFolder()
        var opens = 0
        val selectedSha256 = sha256(zip.readBytes())
        val prepared = PortableBackupPreparedCopy.prepare(scratch, { Long.MAX_VALUE },
            { photo, bytes -> assertEquals(photo.sha256, sha256(bytes)) }) {
            opens++
            zip.inputStream()
        }
        assertEquals(PortableBackupCopyPreview(1, 1, 1, 2, 4, 0, true, 8,
            prepared.preview.revisionBytes), prepared.preview)
        assertTrue(prepared.preview.revisionBytes > 0)
        assertEquals(selectedSha256, prepared.archiveSha256)
        zip.writeBytes(byteArrayOf(0)) // A provider can change after the preview.
        assertEquals("published", prepared.consume { graph, files ->
            assertTrue(original.documents.map { it.head.documentId }.intersect(
                graph.documents.map { it.head.documentId }.toSet()).isEmpty())
            for (file in files.values) assertArrayEquals(sample, file.readBytes())
            assertEquals(original.documents.map { SnapshotCodec.decode(it.revisions.first().snapshot).dimensions.single().measurement },
                graph.documents.map { SnapshotCodec.decode(it.revisions.first().snapshot).dimensions.single().measurement })
            assertEquals(1, opens)
            // Closing the dialog concurrently cannot delete a claimed stage.
            prepared.close()
            assertTrue(files.values.all { it.isFile })
            "published"
        })
        try {
            prepared.consume { _, _ -> error("consumed twice") }
            fail("a second attempt must not reach its writer")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("already used"))
        }
        assertTrue(scratch.listFiles()!!.isEmpty())
    }

    @Test
    fun copyPreflightDiscardsOnCancelSpaceFailureAndExplicitClose() {
        val archive = zip64Fixture(cut()).first
        val scratch = folder.newFolder()
        val control = PortableBackupRestoreControl()
        assertThrows(BackupRestoreCancelled::class.java) {
            PortableBackupPreparedCopy.prepare(scratch, { Long.MAX_VALUE }, { _, _ ->
                assertTrue(control.requestCancellation())
            }, control) { archive.inputStream() }
        }
        assertTrue(scratch.listFiles()!!.isEmpty())
        assertThrows(PhotoSpaceUnavailable::class.java) {
            PortableBackupPreparedCopy.prepare(scratch, { 0L }, { _, _ -> fail() }) { archive.inputStream() }
        }
        assertTrue(scratch.listFiles()!!.isEmpty())
        PortableBackupPreparedCopy.prepare(scratch, { Long.MAX_VALUE }, { _, _ -> }) { archive.inputStream() }.close()
        assertTrue(scratch.listFiles()!!.isEmpty())
    }

    @Test
    fun copyPreflightDoesNotPublishAfterItsPrivateMediaChanges() = runBlocking {
        val archive = zip64Fixture(cut()).first
        val scratch = folder.newFolder()
        val prepared = PortableBackupPreparedCopy.prepare(scratch, { Long.MAX_VALUE }, { _, _ -> }) {
            archive.inputStream()
        }
        val staged = scratch.listFiles()!!.single().listFiles()!!.first()
        staged.writeBytes(byteArrayOf(5, 6, 7, 8)) // Same size, different content.
        try {
            prepared.consume { _, _ -> fail("changed stage reached writer") }
            fail("changed stage must fail")
        } catch (expected: InvalidPortableBackup) {
            assertTrue(expected.message.orEmpty().contains("stage changed"))
        }
        assertTrue(scratch.listFiles()!!.isEmpty())
    }

    private fun rezip(file: File, extra: Boolean = false, stored: Boolean = true,
        change: (String, ByteArray) -> ByteArray,
    ): File = folder.newFile().also { output ->
        ZipFile(file).use { source ->
            ZipOutputStream(output.outputStream()).use { target ->
                fun writeEntry(name: String, bytes: ByteArray) {
                    val entry = ZipEntry(name)
                    if (stored) {
                        entry.method = ZipEntry.STORED
                        entry.size = bytes.size.toLong()
                        entry.compressedSize = entry.size
                        entry.crc = CRC32().apply { update(bytes) }.value
                    }
                    target.putNextEntry(entry); target.write(bytes); target.closeEntry()
                }
                for (entry in source.entries().asSequence()) {
                    writeEntry(entry.name, change(entry.name, source.getInputStream(entry).use { it.readBytes() }))
                }
                if (extra) writeEntry("unexpected.txt", byteArrayOf(1))
            }
        }
    }
}
