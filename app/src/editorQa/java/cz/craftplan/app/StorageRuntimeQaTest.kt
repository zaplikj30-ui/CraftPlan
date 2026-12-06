package cz.craftplan.app

import android.content.Context
import android.os.Build
import android.system.Os
import androidx.room3.useReaderConnection
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.async.step
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StorageRuntimeQaTest {
    @Test
    fun isolatedTrashPracticeCanBeOpenedFromNormalMainMenu() = exerciseTrashPracticeFromNormalEntry()

    @Test
    fun isolatedM2MainTrashConfirmsOnlyNewSyntheticJob() = exerciseTrashPracticeFromNormalEntry(developmentMode = true)

    @Test
    fun galleryOnTabletAtRequestedLoad() = isolated(allowIsolatedM2Tablet = true, timeoutMs = 300_000) {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("craftplanGalleryLoadQa") == "true")
        val size = checkNotNull(args.getString("craftplanGalleryCount")?.toIntOrNull())
        check(size in setOf(10, 100, 1000))
        check(android.os.StatFs(context.cacheDir.path).availableBytes >= 1024L * 1024 * 1024)
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            val copies = if (args.getString("craftplanGalleryTransferQa") == "true") {
                OrganizationCopySession(copyStore(db), object : OrganizationCopyCheckpoint {
                    private var pending: UUID? = null
                    override fun read(): UUID? = pending
                    override fun write(id: UUID?) { pending = id }
                }) { expected ->
                    val workspace = imports.list()
                    check(expected.all { (photo, node) ->
                        photo in workspace.confirmed && workspace.placements[photo.name] == node
                    })
                }
            } else null
            val storage = DocumentStorage(repository(db), imports, organization, copies = copies)
            val bitmap = android.graphics.Bitmap.createBitmap(96, 72, android.graphics.Bitmap.Config.ARGB_8888)
            var added = 0
            try {
                while (added < size) {
                    val bytes = java.io.ByteArrayOutputStream().use { out ->
                        bitmap.eraseColor(0xff000000.toInt() or (added * 15737 and 0xffffff))
                        check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out))
                        out.toByteArray().also { check(it.size < 4096) }
                    }
                    val candidate = imports.receive(bytes.inputStream())
                    val preview = previewJpeg(candidate, bytes, null)
                    preview.bitmap.recycle()
                    imports.confirm(candidate, preview.photo)
                    added++
                }
                val first = imports.list().confirmed.first()
                val photo = imports.open(first)
                val exact = PhotoDimension(UUID.randomUUID(), first,
                    PhotoAnchor(0.1f, 0.2f), PhotoAnchor(0.8f, 0.7f)).withManualLength("1/3 in")
                assertNotNull(exact.measurement)
                val edit = DocumentSave(photo.version, size.toLong(), photo.snapshot.copy(dimensions = listOf(exact)))
                assertEquals(edit.ack, imports.save(edit))
                val firstMedia = File(dbFile.parentFile, photo.snapshot.photo.mediaFileName()).takeIf { size == 10 }
                checkGalleryDeviceLoad(storage, size, first, listOf(exact), firstMedia)
                assertEquals(edit.snapshot, imports.open(first).snapshot)
            } finally { bitmap.recycle() }
        }
    }

    @Test
    fun failedPublicationRollsBackAndReopenedDatabaseRetriesExactlyOnce() = isolated {
        val (confirmed, pending) = withDatabase { db ->
            val repo = repository(db)
            val confirmed = initialRevision(repo)
            val pending = DocumentSave(confirmed.version, 2, snapshot("0 mm"))
            db.command("""
                CREATE TRIGGER reject_qa_head BEFORE UPDATE OF revisionId ON document_head
                WHEN EXISTS (SELECT 1 FROM document_revision WHERE revisionId = NEW.revisionId)
                BEGIN SELECT RAISE(ABORT, 'qa rejects head update'); END
            """.trimIndent())
            val failure = failedSave { repo.save(pending) }
            assertEquals(StoragePhase.REVISION_WRITE, (failure.cause as StorageFailure).phase)
            assertTrue(generateSequence<Throwable>(failure) { it.cause }
                .any { it is SQLiteException && it.message.orEmpty().contains("qa rejects head update") })
            confirmed to pending
        }

        withDatabase { db ->
            assertRevision(db, confirmed, 1)
            assertAbsent(db, pending)
            db.command("DROP TRIGGER reject_qa_head")
            assertEquals(pending.ack, repository(db).save(pending))
            assertEquals(pending.ack, repository(db).save(pending))
            assertRevision(db, pending, 2)
            assertRow(db, confirmed)
        }
    }

    @Test
    fun lostAckRetriesSameOperationAndDoesNotConfirmNewerEdit() = isolated {
        val (a, b, autosave) = withDatabase { db ->
            val repo = repository(db)
            val a = initialRevision(repo)
            val autosave = DocumentAutosave(a.version)
            autosave.finishedEdit(snapshot("0 mm"))
            val b = checkNotNull(autosave.nextRequest())
            // The test drops the ACK after the real repository completes commit,
            // directory sync, readback and photo verification.
            val failure = failedSave {
                assertEquals(b.ack, repo.save(b))
                throw UncertainDocumentSave(StorageFailure(StoragePhase.ACK, IOException("QA drops ACK")))
            }
            assertFalse(autosave.recordFailure(b, failure))
            assertEquals(DocumentSaveStatus.UNCERTAIN, autosave.failureStatus)
            assertEquals(a.version, autosave.confirmedVersion)
            assertTrue(autosave.hasPendingChanges)
            Triple(a, b, autosave)
        }

        val newer = snapshot("12,5 mm")
        autosave.finishedEdit(newer)
        withDatabase { db ->
            val repo = repository(db)
            assertRevision(db, b, 2)
            assertRow(db, a)
            assertSame(b, autosave.nextRequest())
            val ack = repo.save(b)
            assertEquals(b.ack, ack)
            assertTrue(autosave.acknowledge(ack))
            assertTrue(autosave.hasPendingChanges)
            assertEquals(b.version, autosave.confirmedVersion)
            assertRevision(db, b, 2)
            val c = checkNotNull(autosave.nextRequest())
            assertEquals(newer, c.snapshot)
            assertEquals(b.version, c.base)
            assertNotEquals(b.operationId, c.operationId)
            assertNotEquals(b.targetId, c.targetId)
            assertFalse(autosave.acknowledge(ack))
            assertTrue(autosave.hasPendingChanges)
            assertTrue(autosave.acknowledge(repo.save(c)))
            assertFalse(autosave.hasPendingChanges)
            assertRevision(db, c, 3)
        }
    }

    @Test
    fun sqliteFullOnRoomWriterPreservesConfirmedRevisionAndAllowsRetry() = isolated {
        val (a, b) = withDatabase { db ->
            val a = initialRevision(repository(db))
            val template = a.snapshot.dimensions.single()
            val largeSnapshot = a.snapshot.copy(dimensions = List(4096) {
                template.copy(id = UUID.randomUUID(), note = "QA ".repeat(24))
            })
            val b = DocumentSave(a.version, 2, largeSnapshot)
            var insertFailure: SQLiteException? = null
            val base = RoomDocumentTransactions(db)
            val observing = object : DocumentTransactions by base {
                override suspend fun <T> write(block: suspend DocumentDao.() -> T): T = base.write {
                    val dao = this
                    block(object : DocumentDao by dao {
                        override suspend fun insertRevision(revision: DocumentRevision) {
                            try {
                                dao.insertRevision(revision)
                            } catch (error: SQLiteException) {
                                insertFailure = error
                                throw error
                            }
                        }
                    })
                }
            }
            db.useWriterConnection { writer ->
                suspend fun pragma(sql: String) = writer.usePrepared(sql) { check(it.step()); it.getLong(0) }
                val originalLimit = pragma("PRAGMA max_page_count")
                val pages = pragma("PRAGMA page_count")
                assertTrue(SnapshotCodec.encode(largeSnapshot).size > pages * pragma("PRAGMA page_size"))
                assertEquals(pages, pragma("PRAGMA max_page_count = $pages"))
                try {
                    // Room confines nested DAO calls to this coroutine's already acquired writer.
                    val failure = failedSave { repository(db, observing).save(b) }
                    assertEquals(StoragePhase.REVISION_WRITE, (failure.cause as StorageFailure).phase)
                    val error = checkNotNull(insertFailure) { "Revision INSERT did not report a SQLite error" }
                    // BundledSQLite 2.7.1 does not expose a numeric property on SQLiteException.
                    // Check its JNI result code, not the localized 'disk is full' text.
                    assertTrue(error.toString(), error.message.orEmpty().startsWith("Error code: 13,"))
                } finally {
                    assertEquals(originalLimit, pragma("PRAGMA max_page_count = $originalLimit"))
                }
            }
            a to b
        }

        withDatabase { db ->
            assertRevision(db, a, 1)
            assertAbsent(db, b)
            assertEquals(b.ack, repository(db).save(b))
            assertRevision(db, b, 2)
            assertRow(db, a)
        }
    }

    @Test
    fun damagedConfirmedSnapshotRecoversPreviousWithoutOverwritingHead() = isolated {
        val damaged = byteArrayOf(1, 2, 3)
        val (a, b) = withDatabase { db ->
            val repo = repository(db)
            val a = initialRevision(repo)
            val b = DocumentSave(a.version, 2, snapshot("0 mm"))
            assertEquals(b.ack, repo.save(b))
            assertRevision(db, b, 2)
            RoomDocumentTransactions(db).write {
                db.useWriterConnection { writer ->
                    writer.usePrepared("""UPDATE document_revision SET snapshot = ?
                        WHERE documentId = ? AND revisionId = ? AND saveOperationId = ?""") {
                        it.bindBlob(1, damaged)
                        it.bindText(2, SYNTHETIC_DOCUMENT_ID)
                        it.bindText(3, b.targetId)
                        it.bindText(4, b.operationId)
                        assertFalse(it.step())
                    }
                    writer.usePrepared("SELECT changes()") {
                        assertTrue(it.step())
                        assertEquals(1L, it.getLong(0))
                    }
                }
            }
            a to b
        }
        // Recreate actual Room/SQLite and repository after corrupting only B's bytes.
        withDatabase { db ->
            val repo = repository(db)
            suspend fun verifyUntouched() {
                val dao = db.documents()
                assertEquals(DocumentHead(SYNTHETIC_DOCUMENT_ID, b.base.storageGeneration,
                    b.targetId, a.targetId), dao.head(SYNTHETIC_DOCUMENT_ID))
                assertEquals(2L, dao.revisionCount(SYNTHETIC_DOCUMENT_ID))
                assertRow(db, a)
                val broken = checkNotNull(dao.operation(b.operationId))
                assertArrayEquals(damaged, broken.snapshot)
                assertEquals(sha256(SnapshotCodec.encode(b.snapshot)), broken.snapshotDigest)
            }
            val recovered = repo.open()
            assertTrue(recovered.recovered)
            assertFalse(recovered.recoveredFromMedia)
            assertEquals(a.version, recovered.version)
            assertEquals(a.snapshot, recovered.snapshot)
            assertArrayEquals(photoBytes, recovered.photoBytes)
            verifyUntouched()
            val stale = DocumentSave(a.version, 3, snapshot("12,5 mm"))
            val failure = runCatching { repo.save(stale) }.exceptionOrNull()
            // The inspected stale predecessor is a definitive conflict, not an
            // uncertain commit. Reject both a successful write and other errors.
            assertTrue("Expected a definitive DocumentConflict, got $failure", failure is DocumentConflict)
            assertAbsent(db, stale)
            verifyUntouched()
        }
    }

    @Test
    fun historicalSchemaMigratesAndPreservesBothExactRevisionsAndMedia() = isolated {
        val (a, b) = seedV1()
        withDatabase { db ->
            assertRevision(db, b, 2)
            assertRow(db, a)
            assertFalse(db.photoImports().exists(SYNTHETIC_DOCUMENT_ID))
            db.useWriterConnection { writer ->
                writer.usePrepared("PRAGMA user_version") {
                    assertTrue(it.step())
                    assertEquals(DOCUMENT_DATABASE_VERSION.toLong(), it.getLong(0))
                }
            }
        }
        withDatabase { db -> assertRevision(db, b, 2) }
    }

    @Test
    fun m2KeepsV2PhotoAndExactRevisionWhileRecoveredImportStaysInItsFolder() = isolated {
        val oldId = PhotoId(UUID.randomUUID().toString())
        val old = seedV2Photo(oldId)
        lateinit var staged: ImportCandidate
        lateinit var destination: String
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            val (customer, job) = organization.createJobWithCustomer(
                UUID.randomUUID().toString(), listOf("Cvičný zákazník", "", ""),
                UUID.randomUUID().toString(), "Cvičná zakázka", "", "",
            )
            val folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                job.id, "Cvičná složka", "", "")
            destination = folder.id
            assertEquals(listOf(oldId), imports.list().inOrganization(null))
            val opened = imports.open(oldId)
            assertFalse(opened.recovered)
            assertEquals(old.snapshot, opened.snapshot)
            assertEquals(old.version, opened.version)
            assertArrayEquals(photoBytes, opened.photoBytes)

            staged = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, destination)
            assertTrue(imports.list().inOrganization(destination).isEmpty())
            assertEquals(destination, imports.destination(staged.photoId))
            val reserved = imports.beginCaptureIn(PhotoQuality.FULL, customer.id)
            assertEquals(customer.id, imports.destination(reserved))
            assertTrue(imports.list().inOrganization(customer.id).isEmpty())
            assertTrue(runCatching {
                organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER, customer.id, "", "", "")
            }.isFailure)
            assertTrue(runCatching {
                organization.createJobWithCustomer(UUID.randomUUID().toString(), listOf("Nevznikne", "", ""),
                    "invalid-id", "", "", "")
            }.isFailure)
            assertEquals(3, organization.nodes().size)
        }
        lateinit var changed: DocumentSave
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            assertEquals(destination, imports.destination(staged.photoId))
            assertTrue(staged in imports.list().pending)
            val photo = StoredPhoto.synthetic.copy(id = staged.photoId, mediaId = UUID.randomUUID())
            val opened = imports.confirm(staged, photo)
            val dimension = snapshot("1/3 in").dimensions.single().copy(photoId = photo.id)
            changed = DocumentSave(opened.version, 2, opened.snapshot.copy(dimensions = listOf(dimension)))
            assertEquals(changed.ack, imports.save(changed))
            assertEquals(listOf(staged.photoId), imports.list().inOrganization(destination))
            assertEquals(listOf(oldId), imports.list().inOrganization(null))
        }
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            assertEquals(listOf(staged.photoId), imports.list().inOrganization(destination))
            for ((id, saved) in listOf(oldId to old, staged.photoId to changed)) {
                val reopened = imports.open(id)
                assertFalse(reopened.recovered)
                assertEquals(saved.snapshot, reopened.snapshot)
                assertEquals(saved.version, reopened.version)
                assertArrayEquals(photoBytes, reopened.photoBytes)
            }
        }
    }

    @Test
    fun m2BatchMovePreservesMediaAndExactRevisionAcrossReopen() = isolated(allowIsolatedM2Tablet = true) {
        val loose = PhotoId(UUID.randomUUID().toString())
        val original = seedV2Photo(loose)
        lateinit var placed: OpenDocument
        lateinit var source: OrganizationNode
        lateinit var destination: OrganizationNode
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            val (customer, job) = organization.createJobWithCustomer(
                UUID.randomUUID().toString(), listOf("Cvičný zákazník", "", ""),
                UUID.randomUUID().toString(), "Cvičná zakázka", "", "",
            )
            source = job
            destination = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                job.id, "Cvičná složka", "", "")
            val staged = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, source.id)
            placed = imports.confirm(staged, StoredPhoto.synthetic.copy(id = staged.photoId, mediaId = UUID.randomUUID()))
            val placedId = placed.snapshot.photo.id
            val pending = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
            assertTrue(runCatching { organization.moveConfirmedPhotos(
                mapOf(loose to null, pending.photoId to null), destination.id,
            ) }.isFailure)
            val toCustomer = mapOf(loose to null, placedId to source.id)
            organization.moveConfirmedPhotos(toCustomer, customer.id)
            organization.moveConfirmedPhotos(toCustomer, customer.id)
            assertEquals(setOf(loose, placedId), imports.list().inOrganization(customer.id).toSet())
            assertTrue(imports.list().inOrganization(source.id).isEmpty())
            assertTrue(runCatching { organization.moveConfirmedPhotos(
                mapOf(loose to customer.id, placedId to "stale"), destination.id,
            ) }.exceptionOrNull() is DocumentConflict)
            assertEquals(setOf(loose, placedId), imports.list().inOrganization(customer.id).toSet())
            assertTrue(imports.list().inOrganization(null).isEmpty())
            val selection = mapOf(loose to customer.id, placedId to customer.id)
            organization.moveConfirmedPhotos(selection, destination.id)
            organization.moveConfirmedPhotos(selection, destination.id)
        }
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            val list = imports.list()
            val placedId = placed.snapshot.photo.id
            assertEquals(setOf(loose, placedId), list.inOrganization(destination.id).toSet())
            assertTrue(list.inOrganization(null).isEmpty())
            assertTrue(list.inOrganization(source.id).isEmpty())
            val before = listOf(Triple(loose, original.snapshot, original.version),
                Triple(placedId, placed.snapshot, placed.version))
            for ((id, snapshot, version) in before) {
                val reopened = imports.open(id)
                assertFalse(reopened.recovered)
                assertEquals(snapshot, reopened.snapshot)
                assertEquals(version, reopened.version)
                assertArrayEquals(photoBytes, reopened.photoBytes)
            }
        }
    }

    @Test
    fun trashCopyThenWholeDestinationPreservesOriginalsAndExportsHistoricalIdentities() =
        isolated(allowIsolatedM2Tablet = true) {
            val first = PhotoId(UUID.randomUUID().toString())
            val firstSaved = seedV2Photo(first)
            val operation = UUID.randomUUID()
            lateinit var second: PhotoId
            lateinit var destination: OrganizationNode
            lateinit var intent: OrganizationPhotoCopyIntent
            lateinit var receipt: PhotoCopyReceipt
            lateinit var removeFirst: PhotoId
            lateinit var surviveFirst: PhotoId
            lateinit var surviveSnapshot: DocumentSnapshot
            lateinit var removedFile: File
            lateinit var keptFile: File
            withDatabase { db ->
                val (organization, imports) = organizedImports(db, guardTreeTrash = true)
                val stage = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
                second = stage.photoId
                imports.confirm(stage, StoredPhoto.synthetic.copy(id = second, mediaId = UUID.randomUUID()))
                val (_, job) = organization.createJobWithCustomer(
                    UUID.randomUUID().toString(), listOf("Cvičný", "", ""), UUID.randomUUID().toString(),
                    "Cvičná cílová zakázka", "", "",
                )
                destination = job
                val copying = copyStore(db, guardTreeTrash = true)
                intent = copying.pin(operation, mapOf(first to null, second to null), job.id)
                copying.reserve(intent)
                receipt = copying.resume(operation)
                removeFirst = PhotoId(receipt.origins.single { it.sourceId == second.name }.targetId)
                surviveFirst = PhotoId(receipt.origins.single { it.sourceId == first.name }.targetId)
                removedFile = mediaFile(imports.open(removeFirst).snapshot.photo)
                surviveSnapshot = imports.open(surviveFirst).snapshot
                keptFile = mediaFile(surviveSnapshot.photo)
                val trash = trashStore(db, guardTreeTrash = true)
                trash.trash(mapOf(removeFirst to PhotoTrashLocation(job.id)), UUID.randomUUID(), 1)
                val selection = TrashPurgeSelection(listOf(checkNotNull(db.photoTrash().find(removeFirst.name))), emptyList())
                val backup = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess(),
                        afterDurableCommit = { throw IOException("qa interrupts after durable copy target retirement") }))
                val preview = backup.prepareTrashPurgeConfirmation(selection,
                    TrashPurgeProtection(false, false, emptySet(), emptySet(), emptySet())) as TrashPurgeConfirmationPreview.Ready
                val prepared = backup.prepareQaTrashGroupRetirement(selection, UUID.randomUUID(), preview.confirmation)
                assertEquals("qa interrupts after durable copy target retirement",
                    runCatching { backup.commitQaTrashGroupRetirement(prepared, preview.confirmation) }.exceptionOrNull()?.message)
                assertTrue(db.photoCopies().hasRetiredTarget(removeFirst.name))
                assertNull(db.documents().head(removeFirst.name))
                assertArrayEquals(photoBytes, removedFile.readBytes())
                assertEquals(surviveSnapshot, imports.open(surviveFirst).snapshot)
            }
            withDatabase { db ->
                val (_, imports) = organizedImports(db, guardTreeTrash = true)
                val backup = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                // A missing historical marker may not silently turn into locally authorized unlink.
                db.command("DELETE FROM photo_copy_retired_target WHERE targetId = '${removeFirst.name}'")
                assertTrue(runCatching { backup.resumeQaConfirmedTrashGroups() }.isFailure)
                assertArrayEquals(photoBytes, removedFile.readBytes())
                db.photoCopies().insertRetiredTarget(PhotoCopyRetiredTarget(removeFirst.name))
                assertEquals(1, backup.resumeQaConfirmedTrashGroups())
                assertFalse(removedFile.exists())
                assertEquals(surviveSnapshot, imports.open(surviveFirst).snapshot)
                assertEquals(firstSaved.snapshot, imports.open(first).snapshot)
                suspend fun verifyArchive(retiredIds: Set<String>, expectedSurvivor: Boolean) {
                    val archive = backup.exportOrganizationTrashCandidateToPrivateStage()
                    try {
                        val target = newBackupTarget()
                        target.withDatabase { restored ->
                            val (_, media) = target.organizedImports(restored, guardTreeTrash = true)
                            val receiver = target.backupStore(restored, media,
                                retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                            val cut = archive.inputStream().use { receiver.restoreOrganizationTrashCleanCandidate(it) }
                            assertEquals(listOf(BackupCopyOperation(intent, receipt, retiredIds)), cut.copyOperations)
                            assertFalse(restored.trashPhotoRetirement().hasAnyRetirement())
                            assertEquals(firstSaved.snapshot, media.open(first).snapshot)
                            assertArrayEquals(photoBytes, media.open(second).photoBytes)
                            assertEquals(expectedSurvivor, restored.organization().node(destination.id) != null)
                            if (expectedSurvivor) {
                                assertEquals(surviveSnapshot, media.open(surviveFirst).snapshot)
                                assertArrayEquals(photoBytes, media.open(surviveFirst).photoBytes)
                            } else assertNull(restored.documents().head(surviveFirst.name))
                            assertNull(restored.documents().head(removeFirst.name))
                            val replay = target.copyStore(restored,
                                beforeMedia = { error("Past copies must not be recreated") })
                            assertEquals(receipt, replay.resume(operation))
                        }
                    } finally {
                        check(archive.delete())
                    }
                }
                verifyArchive(setOf(removeFirst.name), expectedSurvivor = true)
                val tx = RoomDocumentTransactions(db)
                val tree = OrganizationTreeTrashStore(tx, db.organization(), db.organizationTreeTrash(),
                    db.photoCopies(), db.photoTrash(), { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
                val marker = tree.put(destination, UUID.randomUUID(), 2)
                val selection = TrashPurgeSelection(emptyList(), listOf(marker))
                val prepared = backup.prepareQaTrashGroupRetirement(selection, UUID.randomUUID())
                val committed = backup.commitQaTrashGroupRetirement(prepared)
                assertEquals(1, committed.nodeCount)
                assertEquals(1, committed.photoCount)
                backup.cleanupQaRetiredTrashGroup(prepared)
                assertFalse(keptFile.exists())
                assertNull(db.organization().node(destination.id))
                assertTrue(db.photoCopies().hasRetiredTarget(surviveFirst.name))
                assertEquals(firstSaved.snapshot, imports.open(first).snapshot)
                assertArrayEquals(photoBytes, imports.open(second).photoBytes)
                verifyArchive(setOf(removeFirst.name, surviveFirst.name), expectedSurvivor = false)
            }
        }

    @Test
    fun retiredCopyArchiveRoomRoundTripDoesNotGrantLocalFileRemoval() =
        isolated(allowIsolatedM2Tablet = true) {
            val source = PhotoId(UUID.randomUUID().toString())
            seedV2Photo(source)
            val operation = UUID.randomUUID()
            withDatabase { db ->
                val (organization, imports) = organizedImports(db)
                val stage = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
                val second = stage.photoId
                imports.confirm(stage, StoredPhoto.synthetic.copy(id = second, mediaId = UUID.randomUUID()))
                val (_, destination) = organization.createJobWithCustomer(
                    UUID.randomUUID().toString(), listOf("Cvičný", "", ""), UUID.randomUUID().toString(),
                    "Cvičná cílová zakázka", "", "",
                )
                val copying = copyStore(db)
                val intent = copying.pin(operation, mapOf(source to null, second to null), destination.id)
                copying.reserve(intent)
                val receipt = copying.resume(operation)
                val retired = receipt.origins.single { it.sourceId == second.name }.targetId
                val survivor = PhotoId(receipt.origins.single { it.targetId != retired }.targetId)
                val expected = imports.open(survivor)
                val prior = backupStore(db, imports).exportToPrivateStage()
                val stagedV5 = File.createTempFile("retired-copy-room-", ".zip", backupDirectoryForTest())
                try {
                    val cut = PortableBackupArchive.read(prior)
                    val projection = cut.copy(documents = cut.documents.filter { it.head.documentId != retired },
                        copyOperations = listOf(BackupCopyOperation(intent, receipt, setOf(retired))))
                    PortableBackupArchive.writeRetiredCopyTargetCandidate(stagedV5, projection) { photo ->
                        assertNotEquals(retired, photo.id.documentId)
                        photoBytes
                    }
                    val isolatedTarget = newBackupTarget()
                    isolatedTarget.withDatabase { restored ->
                        val (_, restoredImports) = isolatedTarget.organizedImports(restored)
                        val standard = isolatedTarget.backupStore(restored, restoredImports)
                        assertTrue(runCatching { stagedV5.inputStream().use { standard.restoreOrganizationTrashCleanCandidate(it) } }
                            .exceptionOrNull() is InvalidPortableBackup)
                        assertFalse(restored.backupCatalog().hasNonSyntheticWork())
                        val gated = isolatedTarget.backupStore(restored, restoredImports,
                            retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                        val actual = stagedV5.inputStream().use { gated.restoreOrganizationTrashCleanCandidate(it) }
                        assertEquals(projection.copyOperations, actual.copyOperations)
                        assertTrue(RoomDocumentTransactions(restored).isRetiredPhotoIdentity(retired, null))
                        assertFalse(restored.trashPhotoRetirement().hasAnyRetirement())
                        assertTrue(restored.trashPhotoRetirement().pendingGroupOperations().isEmpty())
                        assertTrue(restored.backupCatalog().hasNonSyntheticWork())
                        assertNull(restored.documents().head(retired))
                        val retry = isolatedTarget.copyStore(restored,
                            beforeMedia = { error("Historical acknowledgement must not copy again") })
                        assertEquals(receipt, retry.resume(operation))
                        assertEquals(listOf(survivor), restoredImports.list().inOrganization(destination.id))
                        val kept = restoredImports.open(survivor)
                        assertEquals(expected.version, kept.version)
                        assertEquals(expected.snapshot, kept.snapshot)
                        assertArrayEquals(expected.photoBytes, kept.photoBytes)
                        assertTrue(runCatching { stagedV5.inputStream().use { gated.restoreOrganizationTrashCleanCandidate(it) } }
                            .exceptionOrNull() is BackupTargetNotEmpty)
                        val reexported = gated.exportOrganizationTrashCandidateToPrivateStage(includeTrash = false)
                        try {
                            val exported = PortableBackupArchive.readRetiredCopyTargetCandidate(reexported)
                            assertFalse(exported.includesTrash)
                            assertEquals(projection.copyOperations, exported.copyOperations)
                            assertEquals(projection.documents.map { it.head }, exported.documents.map { it.head })
                        } finally {
                            check(reexported.delete())
                        }
                    }
                    assertNotNull(db.documents().head(retired)) // Projection never changes the original fixture.
                } finally {
                    check(prior.delete())
                    check(stagedV5.delete())
                }
            }
        }

    @Test
    fun trashHistoricalCopySourceOnlyAfterExactSurvivingFileProofAndRestoresCopy() =
        isolated(allowIsolatedM2Tablet = true) {
            val source = PhotoId(UUID.randomUUID().toString())
            val sourceSave = seedV2Photo(source)
            val sourceFile = mediaFile(sourceSave.snapshot.photo)
            val operation = UUID.randomUUID()
            lateinit var prepared: PreparedTrashGroupRetirement
            lateinit var copy: PhotoId
            lateinit var copyBefore: OpenDocument
            lateinit var receipt: PhotoCopyReceipt
            lateinit var intent: OrganizationPhotoCopyIntent
            lateinit var targetFile: File
            val held = File(backupDirectoryForTest(), "qa-original-copy-held")
            withDatabase { db ->
                val (organization, imports) = organizedImports(db, guardTreeTrash = true)
                val (_, destination) = organization.createJobWithCustomer(
                    UUID.randomUUID().toString(), listOf("Cvičný", "", ""), UUID.randomUUID().toString(),
                    "Cvičná cílová zakázka", "", "",
                )
                val copying = copyStore(db, guardTreeTrash = true)
                intent = copying.pin(operation, mapOf(source to null), destination.id)
                copying.reserve(intent)
                receipt = copying.resume(operation)
                copy = PhotoId(receipt.origins.single().targetId)
                copyBefore = imports.open(copy)
                targetFile = mediaFile(copyBefore.snapshot.photo)
                val trash = trashStore(db, guardTreeTrash = true)
                trash.trash(mapOf(source to PhotoTrashLocation(null)), UUID.randomUUID(), 1)
                val selected = TrashPurgeSelection(listOf(checkNotNull(db.photoTrash().find(source.name))), emptyList())
                val store = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                val quiet = TrashPurgeProtection(false, false, emptySet(), emptySet(), emptySet())
                val first = store.prepareTrashPurgeConfirmation(selected, quiet) as TrashPurgeConfirmationPreview.Ready
                prepared = store.prepareQaTrashGroupRetirement(selected, UUID.randomUUID(), first.confirmation)
                Files.move(targetFile.toPath(), held.toPath())
                assertEquals(TrashPurgeConfirmationPreview.Refused(TrashPurgeRefusal.COPY_PROVENANCE),
                    store.prepareTrashPurgeConfirmation(selected, quiet))
                assertTrue(runCatching { store.commitQaTrashGroupRetirement(prepared, first.confirmation) }.isFailure)
                assertNotNull(db.documents().head(source.name))
                assertArrayEquals(photoBytes, sourceFile.readBytes())
                Files.move(held.toPath(), targetFile.toPath())
                val committed = store.commitQaTrashGroupRetirement(prepared, first.confirmation)
                assertNotNull(committed.retainedCopyProofSha256)
                assertNull(db.documents().head(source.name))
                assertArrayEquals(photoBytes, sourceFile.readBytes())
            }
            Files.move(targetFile.toPath(), held.toPath())
            targetFile.writeBytes(photoBytes) // Identical bytes but a different physical file.
            withDatabase { db ->
                val (_, imports) = organizedImports(db, guardTreeTrash = true)
                val store = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                assertTrue(runCatching { store.resumeQaConfirmedTrashGroups() }.isFailure)
                assertArrayEquals(photoBytes, sourceFile.readBytes())
                check(targetFile.delete())
                Files.move(held.toPath(), targetFile.toPath())
                val damaged = photoBytes.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
                targetFile.writeBytes(damaged)
                assertTrue(runCatching { store.resumeQaConfirmedTrashGroups() }.isFailure)
                assertArrayEquals(photoBytes, sourceFile.readBytes())
                targetFile.writeBytes(photoBytes)
                assertEquals(1, store.resumeQaConfirmedTrashGroups())
                assertFalse(sourceFile.exists())
                val survivor = imports.open(copy)
                assertEquals(copyBefore.version, survivor.version)
                assertEquals(copyBefore.snapshot, survivor.snapshot)
                assertArrayEquals(copyBefore.photoBytes, survivor.photoBytes)
                val archive = store.exportOrganizationTrashCandidateToPrivateStage()
                try {
                    val restored = newBackupTarget()
                    restored.withDatabase { destination ->
                        val (_, restoredImports) = restored.organizedImports(destination, guardTreeTrash = true)
                        val backup = restored.backupStore(destination, restoredImports)
                        val cut = archive.inputStream().use { backup.restoreOrganizationTrashCleanCandidate(it) }
                        assertEquals(listOf(BackupCopyOperation(intent, receipt)), cut.copyOperations)
                        assertNull(destination.documents().head(source.name))
                        val replay = restored.copyStore(destination,
                            beforeMedia = { error("Historical acknowledgement must not copy again") })
                        assertEquals(receipt, replay.resume(operation))
                        val recovered = restoredImports.open(copy)
                        assertEquals(copyBefore.snapshot, recovered.snapshot)
                        assertArrayEquals(copyBefore.photoBytes, recovered.photoBytes)
                    }
                } finally {
                    check(archive.delete())
                }
            }
        }

    @Test
    fun completedCopyWithHistoricalSourceRestoresAndReplaysWithoutWritingMedia() =
        isolated(allowIsolatedM2Tablet = true) {
            val source = PhotoId(UUID.randomUUID().toString())
            seedV2Photo(source)
            val operation = UUID.randomUUID()
            withDatabase { db ->
                val (organization, imports) = organizedImports(db)
                val (_, destination) = organization.createJobWithCustomer(
                    UUID.randomUUID().toString(), listOf("Cvičný", "", ""), UUID.randomUUID().toString(),
                    "Cvičná cílová zakázka", "", "",
                )
                val copying = copyStore(db)
                val intent = copying.pin(operation, mapOf(source to null), destination.id)
                copying.reserve(intent)
                val receipt = copying.resume(operation)
                val copy = PhotoId(receipt.origins.single().targetId)
                val original = imports.open(copy)
                val archive = backupStore(db, imports).exportToPrivateStage()
                val historical = File.createTempFile("historical-copy-contract-", ".zip", backupDirectoryForTest())
                try {
                    val cut = PortableBackupArchive.read(archive)
                    val projection = cut.copy(documents = cut.documents.filter { it.head.documentId != source.name })
                    assertEquals(copy.name, projection.documents.single().head.documentId)
                    assertEquals(listOf(BackupCopyOperation(intent, receipt)), projection.copyOperations)
                    PortableBackupArchive.write(historical, projection) { photo ->
                        assertEquals(copy, photo.id)
                        original.photoBytes
                    }
                    val isolatedTarget = newBackupTarget()
                    isolatedTarget.withDatabase { restored ->
                        val (_, restoredImports) = isolatedTarget.organizedImports(restored)
                        val backup = isolatedTarget.backupStore(restored, restoredImports)
                        val actual = historical.inputStream().use { backup.restoreClean(it) }
                        assertEquals(listOf(BackupCopyOperation(intent, receipt)), actual.copyOperations)
                        assertNull(restored.documents().head(source.name))
                        val replay = isolatedTarget.copyStore(restored,
                            beforeMedia = { error("Historical acknowledgement must not copy again") })
                        assertEquals(receipt, replay.resume(operation))
                        assertEquals(PhotoCopyCancellation.ALREADY_PUBLISHED, replay.cancel(operation))
                        assertEquals(listOf(copy), restoredImports.list().inOrganization(destination.id))
                        val restoredPhoto = restoredImports.open(copy)
                        assertEquals(original.version, restoredPhoto.version)
                        assertEquals(original.snapshot, restoredPhoto.snapshot)
                        assertArrayEquals(original.photoBytes, restoredPhoto.photoBytes)
                    }
                    assertNotNull(db.documents().head(source.name))
                } finally {
                    check(archive.delete())
                    if (historical.exists()) check(historical.delete())
                }
            }
        }

    @Test
    fun m2CopiesThreePhotosDirectlyToCustomerAndKeepsPlacementAfterRestore() =
        isolated(allowIsolatedM2Tablet = true) {
            val first = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(first)
            withDatabase { db ->
                val (organization, imports) = organizedImports(db)
                val customer = organization.create(UUID.randomUUID().toString(), OrganizationKind.CUSTOMER,
                    null, "Cvičný zákazník", "", "")
                val sources = listOf(first) + List(2) {
                    val staged = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
                    imports.confirm(staged, StoredPhoto.synthetic.copy(id = staged.photoId, mediaId = UUID.randomUUID()))
                    staged.photoId
                }
                val operation = UUID.randomUUID()
                val copy = copyStore(db)
                val intent = copy.pin(operation, sources.associateWith { null }, customer.id)
                copy.reserve(intent)
                val receipt = copy.resume(operation)
                assertEquals(receipt, copy.resume(operation))
                assertEquals(3, receipt.origins.size)
                val targets = receipt.origins.map { PhotoId(it.targetId) }.toSet()
                assertEquals(sources.toSet(), imports.list().inOrganization(null).toSet())
                assertEquals(targets, imports.list().inOrganization(customer.id).toSet())
                assertEquals(listOf(customer), organization.nodes())
                assertEquals(original.snapshot, imports.open(first).snapshot)
                val mapping = receipt.origins.associateBy { it.sourceId }
                val firstCopy = imports.open(PhotoId(mapping.getValue(first.documentId).targetId))
                assertArrayEquals(imports.open(first).photoBytes, firstCopy.photoBytes)
                assertEquals(original.snapshot.dimensions.size, firstCopy.snapshot.dimensions.size)
                for ((before, after) in original.snapshot.dimensions.zip(firstCopy.snapshot.dimensions)) {
                    assertEquals(before.copy(id = after.id, photoId = after.photoId), after)
                }
                val archive = backupStore(db, imports).exportToPrivateStage()
                try {
                    val target = newBackupTarget()
                    target.withDatabase { restored ->
                        val (restoredOrganization, restoredImports) = target.organizedImports(restored)
                        val cut = archive.inputStream().use { target.backupStore(restored, restoredImports).restoreClean(it) }
                        assertEquals(listOf(BackupCopyOperation(intent, receipt)), cut.copyOperations)
                        assertEquals(listOf(customer), restoredOrganization.nodes())
                        assertEquals(sources.toSet(), restoredImports.list().inOrganization(null).toSet())
                        assertEquals(targets, restoredImports.list().inOrganization(customer.id).toSet())
                        assertEquals(firstCopy.snapshot, restoredImports.open(firstCopy.snapshot.photo.id).snapshot)
                    }
                } finally { check(archive.delete()) }
            }
        }

    @Test
    fun m2CopyResumesV3MigrationAndFailuresWithoutPartialCopiesOrNewIds() = isolated(allowIsolatedM2Tablet = true) {
        val firstId = PhotoId(UUID.randomUUID().toString())
        val original = seedV2Photo(firstId, schemaVersion = 3)
        val operation = UUID.randomUUID()
        lateinit var intent: OrganizationPhotoCopyIntent
        lateinit var destination: String
        lateinit var secondId: PhotoId
        lateinit var expectedTargets: Set<String>
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            val imported = imports.open(firstId)
            assertEquals(original.snapshot, imported.snapshot)
            val (_, job) = organization.createJobWithCustomer(
                UUID.randomUUID().toString(), listOf("Cvičný zákazník", "", ""),
                UUID.randomUUID().toString(), "Cvičná cílová zakázka", "", "",
            )
            destination = job.id
            val staged = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
            secondId = staged.photoId
            imports.confirm(staged, StoredPhoto.synthetic.copy(id = secondId, mediaId = UUID.randomUUID()))
            val saved = listOf(firstId, secondId).map { id ->
                val head = checkNotNull(db.documents().head(id.documentId))
                BackupDocument(head, null, listOf(checkNotNull(db.documents().revision(checkNotNull(head.revisionId)))))
            }
            val plan = planOrganizationPhotoCopy(saved, job, operation)
            intent = plan.intent
            expectedTargets = plan.photos.map { it.target.head.documentId }.toSet()
            var mediaCalls = 0
            val copy = copyStore(db, beforeMedia = {
                if (++mediaCalls == 2) throw PhotoSpaceUnavailable()
            })
            copy.reserve(intent)
            assertTrue(runCatching { copy.resume(operation) }.exceptionOrNull() is PhotoSpaceUnavailable)
            assertEquals(2, mediaCalls)
            assertEquals(setOf(firstId, secondId), imports.list().confirmed.toSet())
            assertEquals(listOf(intent), copy.pending())
            assertTrue(runCatching { backupStore(db, imports).exportToPrivateStage() }
                .exceptionOrNull() is BackupSourceNeedsReview)
            assertFalse(hasPrivateBackupStage())
            assertTrue(db.photoCopies().origins(operation.toString()).isEmpty())
            for (id in expectedTargets) assertNull(db.documents().head(id))
        }
        withDatabase { db ->
            var barriers = 0
            val copy = copyStore(db, afterDirectorySync = {
                if (++barriers == 2) throw IOException("QA loses the response after durable commit")
            })
            assertEquals(listOf(intent), copy.pending())
            assertTrue(runCatching { copy.resume(operation) }.exceptionOrNull() is PhotoCopyNeedsVerification)
            assertEquals(expectedTargets, db.photoCopies().origins(operation.toString()).map { it.targetId }.toSet())
        }
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            val copy = copyStore(db, beforeMedia = { error("The committed operation must not touch media again") })
            assertEquals(PhotoCopyCancellation.ALREADY_PUBLISHED, copy.cancel(operation))
            val receipt = copy.resume(operation)
            assertEquals(receipt, copy.resume(operation))
            assertTrue(copy.pending().isEmpty())
            assertEquals(expectedTargets, imports.list().inOrganization(destination).map { it.name }.toSet())
            assertEquals(setOf(firstId, secondId), imports.list().inOrganization(null).toSet())
            for (origin in receipt.origins) {
                val source = imports.open(PhotoId(origin.sourceId))
                val target = imports.open(PhotoId(origin.targetId))
                assertEquals(source.version.revisionId, origin.sourceRevision)
                assertFalse(target.recovered)
                assertArrayEquals(source.photoBytes, target.photoBytes)
                assertNotEquals(source.snapshot.photo.mediaId, target.snapshot.photo.mediaId)
                assertEquals(source.snapshot.dimensions.size, target.snapshot.dimensions.size)
                for ((a, b) in source.snapshot.dimensions.zip(target.snapshot.dimensions)) {
                    assertNotEquals(a.id, b.id)
                    assertEquals(a.copy(id = b.id, photoId = b.photoId), b)
                }
            }
            assertEquals(original.version, imports.open(firstId).version)
            assertEquals(original.snapshot, imports.open(firstId).snapshot)
            val archived = backupStore(db, imports).exportToPrivateStage()
            try {
                val restored = newBackupTarget()
                restored.withDatabase { target ->
                    val (_, restoredImports) = restored.organizedImports(target)
                    val cut = archived.inputStream().use { restored.backupStore(target, restoredImports).restoreClean(it) }
                    assertEquals(listOf(BackupCopyOperation(intent, receipt)), cut.copyOperations)
                    val restoredCopy = restored.copyStore(target, beforeMedia = { error("Restored receipt must not copy again") })
                    assertEquals(receipt, restoredCopy.resume(operation))
                    assertEquals(expectedTargets, restoredImports.list().inOrganization(destination).map { it.name }.toSet())
                }
            } finally {
                check(archived.delete())
            }
            // Read the migrated schema and the index/foreign-key relationship after reopen.
            db.useWriterConnection { writer ->
                writer.usePrepared("PRAGMA user_version") {
                    assertTrue(it.step())
                    assertEquals(DOCUMENT_DATABASE_VERSION.toLong(), it.getLong(0))
                }
                writer.usePrepared("PRAGMA foreign_key_check") { assertFalse(it.step()) }
            }
        }
    }

    @Test
    fun m2CancelledCopyAfterSourceMoveCanFinishCleanupAndUnblockBackup() = isolated(allowIsolatedM2Tablet = true) {
        val first = PhotoId(UUID.randomUUID().toString())
        val original = seedV2Photo(first, schemaVersion = 3)
        val operation = UUID.randomUUID()
        lateinit var intent: OrganizationPhotoCopyIntent
        lateinit var destination: String
        lateinit var second: PhotoId
        lateinit var targetFiles: List<File>
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            val (customer, job) = organization.createJobWithCustomer(
                UUID.randomUUID().toString(), listOf("Cvičný zákazník", "", ""),
                UUID.randomUUID().toString(), "Cvičná cílová zakázka", "", "",
            )
            destination = job.id
            val other = organization.create(UUID.randomUUID().toString(), OrganizationKind.JOB,
                customer.id, "Zdrojová zakázka", "", "")
            val staged = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
            second = staged.photoId
            imports.confirm(staged, StoredPhoto.synthetic.copy(id = second, mediaId = UUID.randomUUID()))
            val pinned = listOf(first, second).map { id ->
                val head = checkNotNull(db.documents().head(id.documentId))
                BackupDocument(head, null, listOf(checkNotNull(db.documents().revision(checkNotNull(head.revisionId)))))
            }
            val plan = planOrganizationPhotoCopy(pinned, job, operation)
            intent = plan.intent
            targetFiles = plan.photos.map { mediaFile(it.targetPhoto) }
            var writes = 0
            val copy = copyStore(db, beforeMedia = { if (++writes == 2) throw PhotoSpaceUnavailable() })
            copy.reserve(intent)
            assertTrue(runCatching { copy.resume(operation) }.exceptionOrNull() is PhotoSpaceUnavailable)
            assertEquals(1, targetFiles.count { it.isFile })
            organization.moveConfirmedPhotos(mapOf(first to null), other.id)
            assertTrue(runCatching { copy.resume(operation) }.exceptionOrNull() is PhotoCopyConflict)
            assertTrue(runCatching { backupStore(db, imports).exportToPrivateStage() }
                .exceptionOrNull() is BackupSourceNeedsReview)
        }
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            var removed = false
            val copy = copyStore(db, afterDiscard = {
                if (targetFiles.none { it.exists() }) {
                    removed = true
                    throw IOException("QA interrupts cancellation after unlink")
                }
            })
            assertTrue(runCatching { copy.cancel(operation) }.exceptionOrNull() is IOException)
            assertTrue(removed)
            assertEquals(listOf(intent), copy.pending())
            assertTrue(runCatching { backupStore(db, imports).exportToPrivateStage() }
                .exceptionOrNull() is BackupSourceNeedsReview)
        }
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            val copy = copyStore(db, beforeMedia = { error("Cancellation must not prepare a copy") })
            assertEquals(PhotoCopyCancellation.CANCELLED, copy.cancel(operation))
            assertEquals(PhotoCopyCancellation.CANCELLED, copy.cancel(operation))
            assertEquals(PhotoCopyCancellation.NOT_FOUND, copy.cancel(UUID.randomUUID()))
            assertTrue(copy.pending().isEmpty())
            assertTrue(runCatching { copy.resume(operation) }.exceptionOrNull() is PhotoCopyConflict)
            assertTrue(runCatching { copy.reserve(intent) }.exceptionOrNull() is PhotoCopyConflict)
            assertTrue(targetFiles.none { it.exists() })
            assertTrue(imports.list().inOrganization(destination).isEmpty())
            assertEquals(setOf(first, second), imports.list().confirmed.toSet())
            assertEquals(original.snapshot, imports.open(first).snapshot)
            for (id in listOf(first, second)) assertArrayEquals(photoBytes, imports.open(id).photoBytes)
            val archived = backupStore(db, imports).exportToPrivateStage()
            try {
                val restored = newBackupTarget()
                restored.withDatabase { target ->
                    val (_, restoredImports) = restored.organizedImports(target)
                    val cut = archived.inputStream().use { restored.backupStore(target, restoredImports).restoreClean(it) }
                    assertTrue(cut.copyOperations.isEmpty())
                    assertEquals(setOf(first, second), restoredImports.list().confirmed.toSet())
                }
            } finally {
                check(archived.delete())
            }
        }
    }

    @Test
    fun m2GalleryCopySessionReopensLostConfirmationWithoutStartingAgain() = isolated(allowIsolatedM2Tablet = true) {
        val source = PhotoId(UUID.randomUUID().toString())
        val original = seedV2Photo(source, schemaVersion = 3)
        val checkpoint = object : OrganizationCopyCheckpoint {
            var activeId: UUID? = null
            override fun read(): UUID? = activeId
            override fun write(id: UUID?) { activeId = id }
        }
        lateinit var destination: String
        lateinit var operation: UUID
        withDatabase { db ->
            val (organization, _) = organizedImports(db)
            val (_, job) = organization.createJobWithCustomer(
                UUID.randomUUID().toString(), listOf("Cvičný zákazník", "", ""),
                UUID.randomUUID().toString(), "Cvičný cíl galerie", "", "",
            )
            destination = job.id
            var barriers = 0
            val store = copyStore(db, afterDirectorySync = {
                if (++barriers == 3) throw IOException("QA loses Gallery acknowledgement after commit")
            })
            assertTrue(runCatching { store.pin(UUID.randomUUID(), mapOf(source to destination), destination) }
                .exceptionOrNull() is PhotoCopyConflict)
            val session = OrganizationCopySession(store, checkpoint) {
                assertEquals(mapOf(source to null), it)
            }
            assertTrue(runCatching { session.start(mapOf(source to null), destination) }
                .exceptionOrNull() is PhotoCopyNeedsVerification)
            operation = checkNotNull(checkpoint.read())
        }
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            val store = copyStore(db, beforeMedia = { error("Gallery must only verify existing copy") })
            val session = OrganizationCopySession(store, checkpoint) { error("Existing receipt needs no new source") }
            assertEquals(operation, session.current()?.receipt?.operationId)
            session.retry(operation)
            session.cancel(operation)
            val target = imports.list().inOrganization(destination).single()
            assertNotEquals(source, target)
            val originalAgain = imports.open(source)
            val copied = imports.open(target)
            assertEquals(original.snapshot, originalAgain.snapshot)
            assertArrayEquals(originalAgain.photoBytes, copied.photoBytes)
            assertEquals(originalAgain.snapshot.dimensions.size, copied.snapshot.dimensions.size)
            session.acknowledge(operation)
            assertNull(session.current())
            assertEquals(2, imports.list().confirmed.size)
        }
    }

    @Test
    fun m2EditedDetailsPreserveTheSameFolderPhotosAndExactBackup() = isolated(allowIsolatedM2Tablet = true) {
        val photo = PhotoId(UUID.randomUUID().toString())
        val original = seedV2Photo(photo)
        lateinit var editedCustomer: OrganizationNode
        lateinit var editedJob: OrganizationNode
        lateinit var folder: OrganizationNode
        withDatabase { db ->
            val (organization, _) = organizedImports(db)
            val (customer, job) = organization.createJobWithCustomer(
                UUID.randomUUID().toString(), listOf("", "", ""),
                UUID.randomUUID().toString(), "Stará zakázka", "", "",
            )
            folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                job.id, "Cvičné měření", "", "")
            organization.moveConfirmedPhotos(mapOf(photo to null), folder.id)
            editedCustomer = organization.editDetails(customer, "Cvičný zákazník", "", "Doplněno")
            assertEquals(customer.copy(name = "Cvičný zákazník", note = "Doplněno"), editedCustomer)

            // Commit the change, then lose the directory confirmation on this attempt.
            val noAcknowledgement = OrganizationStore(db.organization(), RoomDocumentTransactions(db)) {
                throw IOException("QA loses organization edit acknowledgement")
            }
            assertTrue(runCatching { noAcknowledgement.editDetails(job, "Nová zakázka", "Rue de test 42", "") }.isFailure)
            editedJob = organization.editDetails(job, "Nová zakázka", "Rue de test 42", " ")
            assertEquals(job.copy(name = "Nová zakázka", address = "Rue de test 42"), editedJob)
            assertTrue(runCatching { organization.editDetails(job, "Zastaralý formulář", "", "") }
                .exceptionOrNull() is OrganizationDetailsConflict)
        }
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            assertEquals(setOf(editedCustomer, editedJob, folder), organization.nodes().toSet())
            assertEquals(listOf(photo), imports.list().inOrganization(folder.id))
            val current = imports.open(photo)
            assertEquals(original.snapshot, current.snapshot)
            assertEquals(original.version, current.version)
            assertArrayEquals(photoBytes, current.photoBytes)
            val archive = backupStore(db, imports).exportToPrivateStage()
            try {
                val restored = newBackupTarget()
                restored.withDatabase { destination ->
                    val (targetOrg, targetImports) = restored.organizedImports(destination)
                    archive.inputStream().use { restored.backupStore(destination, targetImports).restoreClean(it) }
                    assertEquals(setOf(editedCustomer, editedJob, folder), targetOrg.nodes().toSet())
                    assertEquals(listOf(photo), targetImports.list().inOrganization(folder.id))
                    val reopened = targetImports.open(photo)
                    assertEquals(original.snapshot, reopened.snapshot)
                    assertEquals(original.version, reopened.version)
                    assertArrayEquals(photoBytes, reopened.photoBytes)
                }
            } finally {
                check(archive.delete())
            }
        }
    }

    @Test
    fun m2TrashRestoresExactPhotosAndMissingFolderAfterPortableBackup() = isolated(allowIsolatedM2Tablet = true) {
        val first = PhotoId(UUID.randomUUID().toString())
        val original = seedV2Photo(first, schemaVersion = 4)
        lateinit var second: OpenDocument
        lateinit var job: OrganizationNode
        lateinit var rows: List<PhotoTrashEntry>
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            assertTrue(db.photoTrash().all().isEmpty())
            val (_, placed) = organization.createJobWithCustomer(
                UUID.randomUUID().toString(), listOf("Cvičný koš", "", ""),
                UUID.randomUUID().toString(), "Cvičná zakázka", "", "",
            )
            job = placed
            val folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                job.id, "Složka, která později chybí", "", "")
            organization.moveConfirmedPhotos(mapOf(first to null), job.id)
            val staged = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, folder.id)
            second = imports.confirm(staged, StoredPhoto.synthetic.copy(id = staged.photoId, mediaId = UUID.randomUUID()))
            val id2 = second.snapshot.photo.id
            val store = trashStore(db)
            val request = mapOf(first to PhotoTrashLocation(job.id), id2 to PhotoTrashLocation(folder.id))
            val token = UUID.randomUUID()
            assertTrue(runCatching { store.trash(request + (id2 to PhotoTrashLocation(null)), token, 123) }
                .exceptionOrNull() is PhotoTrashConflict)
            assertTrue(db.photoTrash().all().isEmpty())
            assertEquals(job.id, organization.placement(first))
            assertEquals(folder.id, organization.placement(id2))
            rows = store.trash(request, token, 123)
            assertEquals(rows, store.trash(request, token, 123))
            assertTrue(imports.list().confirmed.isEmpty())
            assertTrue(runCatching { imports.open(first) }.exceptionOrNull() is PhotoTrashConflict)
            assertTrue(runCatching { copyStore(db).pin(UUID.randomUUID(), mapOf(first to null), job.id) }
                .exceptionOrNull() is PhotoCopyConflict)
            assertTrue(runCatching { organization.moveConfirmedPhotos(mapOf(first to null), job.id) }
                .exceptionOrNull() is PhotoTrashConflict)
            // Delete only the now-empty invented folder, in the test fixture.
            db.command("DELETE FROM organization_node WHERE id = '${folder.id}'")
        }
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            assertEquals(rows.toSet(), imports.list().trashEntries.toSet())
            val zip = backupStore(db, imports).exportToPrivateStage()
            try {
                val restored = newBackupTarget()
                restored.withDatabase { db2 ->
                    val (targetOrg, targetImports) = restored.organizedImports(db2)
                    val cut = zip.inputStream().use { restored.backupStore(db2, targetImports).restoreClean(it) }
                    assertEquals(rows.toSet(), cut.trashEntries.toSet())
                    assertEquals(2, cut.documents.size)
                    assertTrue(targetImports.list().confirmed.isEmpty())
                    val store = restored.trashStore(db2)
                    assertEquals(1, store.restore(rows))
                    assertEquals(1, store.restore(rows))
                    val id2 = second.snapshot.photo.id
                    val visible = targetImports.list()
                    assertEquals(listOf(first), visible.inOrganization(job.id))
                    assertTrue(visible.inOrganization(null).isEmpty())
                    assertEquals(listOf(id2), visible.projectOrganizationPhotos(OrganizationPhotoScope.Recovered).visible)
                    val reopened = targetImports.open(first)
                    assertEquals(original.snapshot, reopened.snapshot)
                    assertEquals(original.version, reopened.version)
                    assertArrayEquals(photoBytes, reopened.photoBytes)
                    assertEquals(second.snapshot, targetImports.open(id2).snapshot)
                    assertEquals(second.version, targetImports.open(id2).version)
                    assertArrayEquals(photoBytes, targetImports.open(id2).photoBytes)
                    assertTrue(db2.photoTrash().all().single().restoredToRecovery)
                    targetOrg.moveConfirmedPhotos(mapOf(id2 to null), job.id)
                    assertTrue(db2.photoTrash().all().isEmpty())
                    assertEquals(setOf(first, id2), targetImports.list().inOrganization(job.id).toSet())
                }
            } finally {
                check(zip.delete())
            }
        }
    }

    @Test
    fun candidateBackupWithoutTrashPreservesActiveAndSourcePhotos() = isolated(allowIsolatedM2Tablet = true) {
        val activeId = PhotoId(UUID.randomUUID().toString())
        val active = seedV2Photo(activeId)
        lateinit var trashedId: PhotoId
        val archive = withDatabase { db ->
            val (_, imports) = organizedImports(db)
            val staged = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
            trashedId = imports.confirm(staged, StoredPhoto.synthetic.copy(id = staged.photoId, mediaId = UUID.randomUUID()))
                .snapshot.photo.id
            trashStore(db).trash(mapOf(trashedId to PhotoTrashLocation(null)), UUID.randomUUID(), 100)
            val zip = backupStore(db, imports).exportZip64CandidateToPrivateStage(includeTrash = false)
            assertEquals(trashedId.name, db.photoTrash().all().single().photoId)
            assertNotNull(db.documents().head(trashedId.name))
            assertEquals(active.snapshot, imports.open(activeId).snapshot)
            zip
        }
        try {
            val destination = newBackupTarget()
            destination.withDatabase { db ->
                val (_, imports) = destination.organizedImports(db)
                val restored = archive.inputStream().use { destination.backupStore(db, imports).restoreZip64CleanCandidate(it) }
                assertFalse(restored.includesTrash)
                assertEquals(listOf(activeId), imports.list().confirmed)
                assertTrue(db.photoTrash().all().isEmpty())
                assertNull(db.documents().head(trashedId.name))
                val reopened = imports.open(activeId)
                assertEquals(active.snapshot, reopened.snapshot)
                assertEquals(active.version, reopened.version)
                assertArrayEquals(photoBytes, reopened.photoBytes)
            }
        } finally {
            check(archive.delete())
        }
    }

    @Test
    fun isolatedCopyRetainsNestedJobTrashAndLeavesOccupiedTargetUnchangedOnFailure() =
        isolated(allowIsolatedM2Tablet = true, timeoutMs = 120_000) {
            val oldPhoto = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(oldPhoto)
            lateinit var sourceMarkers: List<OrganizationTrashMarker>
            lateinit var archive: File
            val operation = UUID.randomUUID()
            withDatabase { db ->
                val (organization, imports) = organizedImports(db, guardTreeTrash = true)
                val (_, job) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                    listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
                val folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                    job.id, "Cvičná podsložka", "", "")
                organization.moveConfirmedPhotos(mapOf(oldPhoto to null), folder.id)
                val tree = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                    db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                    { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
                sourceMarkers = listOf(tree.put(folder, UUID.randomUUID(), 1), tree.put(job, UUID.randomUUID(), 2))
                archive = backupStore(db, imports).exportOrganizationTrashCandidateToPrivateStage()
            }
            val digest = sha256(archive.readBytes())
            try {
                withDatabase { db ->
                    val (_, imports) = organizedImports(db, guardTreeTrash = true)
                    val oldNodes = db.organization().nodes().toSet()
                    val originalFiles = backupDirectoryForTest().list().orEmpty().filter { it.startsWith("photo-") }.toSet()
                    val store = backupStore(db, imports, organizationTrashCopyFixture = true)
                    assertTrue(runCatching {
                        backupStore(db, imports).prepareZip64CopyCandidate { archive.inputStream() }.close()
                    }.exceptionOrNull() is UnsupportedBackupCopy)
                    db.command("""
                        CREATE TRIGGER reject_imported_tree_marker BEFORE INSERT ON organization_tree_trash
                        WHEN NEW.trashedAt = 2
                        BEGIN SELECT RAISE(ABORT, 'qa rejects imported tree marker'); END
                    """.trimIndent())
                    val failure = runCatching { store.publishZip64CopyCandidate(operation,
                        store.prepareZip64CopyCandidate { archive.inputStream() }) }.exceptionOrNull()
                    assertTrue(generateSequence(failure) { it.cause }
                        .any { it.message.orEmpty().contains("qa rejects imported tree marker") })
                    assertNull(store.findZip64CopyReceipt(operation)) // Reconciles only proven orphan media.
                    assertEquals(originalFiles,
                        backupDirectoryForTest().list().orEmpty().filter { it.startsWith("photo-") }.toSet())
                    assertEquals(oldNodes, db.organization().nodes().toSet())
                    assertEquals(sourceMarkers, db.organizationTreeTrash().all())
                    db.command("DROP TRIGGER reject_imported_tree_marker")
                    val result = store.publishZip64CopyCandidate(operation,
                        store.prepareZip64CopyCandidate { archive.inputStream() })
                    assertEquals(BackupCopyReceipt(operation.toString(), digest, 1, 3), result)
                }
                withDatabase { db ->
                    val (organization, imports) = organizedImports(db, guardTreeTrash = true)
                    val tree = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                        db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                        { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
                    val copyMarkers = tree.entries() - sourceMarkers.toSet()
                    assertEquals(2, copyMarkers.size)
                    assertTrue(copyMarkers.map { it.token }.intersect(sourceMarkers.map { it.token }.toSet()).isEmpty())
                    assertTrue(copyMarkers.map { it.rootId }.intersect(sourceMarkers.map { it.rootId }.toSet()).isEmpty())
                    val newFolder = copyMarkers.single { it.trashedAt == 1L }
                    val newJob = copyMarkers.single { it.trashedAt == 2L }
                    assertEquals(newJob.rootId, newFolder.originalParentId)
                    assertTrue(imports.list().confirmed.isEmpty())
                    tree.restore(newJob)
                    assertTrue(imports.list().confirmed.isEmpty())
                    tree.restore(newFolder)
                    val copy = imports.list().confirmed.single()
                    assertNotEquals(oldPhoto, copy)
                    assertEquals(newFolder.rootId, organization.placement(copy))
                    assertEquals(sourceMarkers, tree.entries())
                    assertEquals(sourceMarkers.first().rootId, organization.placement(oldPhoto))
                    val reopened = imports.open(copy)
                    assertEquals(original.snapshot.dimensions.single().measurement,
                        reopened.snapshot.dimensions.single().measurement)
                    assertArrayEquals(photoBytes, reopened.photoBytes)
                    assertEquals(digest, sha256(archive.readBytes()))
                }
            } finally { check(archive.delete()) }
        }

    @Test
    fun isolatedImportedHistorySharesRoomCommitAndCannotReplayGallery() =
        isolated(allowIsolatedM2Tablet = true, timeoutMs = 120_000) {
            val existing = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(existing, schemaVersion = 13)
            val source = newBackupTarget()
            val sourcePhoto = PhotoId(UUID.randomUUID().toString())
            val seeded = source.seedV2Photo(sourcePhoto)
            val galleryOperation = UUID.randomUUID()
            lateinit var sourceEvidence: BackupCopyOperation
            val archive = source.withDatabase { db ->
                val (organization, imports) = source.organizedImports(db)
                val (_, destination) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                    listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičné kopie", "", "")
                val copy = source.copyStore(db)
                val intent = copy.pin(galleryOperation, mapOf(sourcePhoto to null), destination.id)
                copy.reserve(intent)
                sourceEvidence = BackupCopyOperation(intent, copy.resume(galleryOperation))
                source.backupStore(db, imports).exportZip64CandidateToPrivateStage()
            }
            val digest = sha256(archive.readBytes())
            val operation = UUID.randomUUID()
            try {
                withDatabase { db ->
                    val (_, imports) = organizedImports(db)
                    val store = backupStore(db, imports, copyHistoryFixture = true)
                    assertFalse(db.backupImportHistory().hasHistory())
                    assertEquals(original.version, imports.open(existing).version)
                    assertTrue(runCatching { backupStore(db, imports).prepareZip64CopyCandidate {
                        archive.inputStream()
                    }.close() }.exceptionOrNull() is UnsupportedBackupCopy)
                    db.command("""
                        CREATE TRIGGER reject_imported_copy_history BEFORE INSERT ON backup_import_history
                        BEGIN SELECT RAISE(ABORT, 'qa rejects imported history'); END
                    """.trimIndent())
                    val failure = runCatching { store.publishZip64CopyCandidate(operation,
                        store.prepareZip64CopyCandidate { archive.inputStream() }) }.exceptionOrNull()
                    assertTrue(generateSequence(failure) { it.cause }
                        .any { it.message.orEmpty().contains("qa rejects imported history") })
                    assertNull(store.findZip64CopyReceipt(operation))
                    assertNull(store.findImportedCopyHistoryForFixture(operation))
                    assertEquals(listOf(existing), imports.list().confirmed)
                    assertEquals(1, backupDirectoryForTest().list().orEmpty().count { it.startsWith("photo-") })
                    assertTrue(db.organization().nodes().isEmpty())
                    db.command("DROP TRIGGER reject_imported_copy_history")
                    val interrupted = backupStore(db, imports, copyHistoryFixture = true, publication = {
                        if (it == PortableBackupStore.CandidatePublicationPoint.AFTER_DATABASE_COMMIT)
                            throw IOException("qa lost imported history acknowledgement")
                    })
                    assertTrue(runCatching { interrupted.publishZip64CopyCandidate(operation,
                        interrupted.prepareZip64CopyCandidate { archive.inputStream() }) }
                        .exceptionOrNull() is BackupPublicationUncertain)
                }
                withDatabase { db ->
                    val (organization, imports) = organizedImports(db)
                    val store = backupStore(db, imports, copyHistoryFixture = true)
                    val receipt = checkNotNull(store.findZip64CopyReceipt(operation))
                    val evidence = checkNotNull(store.findImportedCopyHistoryForFixture(operation))
                    assertEquals(BackupCopyReceipt(operation.toString(), digest, 2, 2), receipt)
                    assertEquals(digest, evidence.archiveSha256)
                    assertEquals(sourceEvidence, evidence.audit.single().archiveOperation)
                    val audit = evidence.audit.single()
                    assertEquals(null, db.photoCopies().operation(galleryOperation.toString()))
                    assertTrue(db.photoCopies().completed().isEmpty())
                    assertFalse(db.trashPhotoRetirement().hasAnyRetirement())
                    val mapped = audit.links.single()
                    val copied = PhotoId(checkNotNull(mapped.localTargetId))
                    val mappedSource = PhotoId(checkNotNull(mapped.localSourceId))
                    assertEquals(setOf(existing, copied, mappedSource), imports.list().confirmed.toSet())
                    assertEquals(audit.localDestinationId, organization.placement(copied))
                    assertEquals(original.version, imports.open(existing).version)
                    assertEquals(imports.open(mappedSource).version.revisionId, mapped.localSourceRevisionId)
                    assertArrayEquals(photoBytes, imports.open(copied).photoBytes)
                    assertEquals(seeded.snapshot.dimensions.single().measurement,
                        imports.open(copied).snapshot.dimensions.single().measurement)
                    assertEquals(receipt, store.publishZip64CopyCandidate(operation,
                        store.prepareZip64CopyCandidate { archive.inputStream() }))
                    assertEquals(evidence, store.findImportedCopyHistoryForFixture(operation))
                    assertEquals(3, imports.list().confirmed.size)
                    assertTrue(runCatching { backupStore(db, imports).exportZip64CandidateToPrivateStage() }
                        .exceptionOrNull() is BackupImportedHistoryExportUnsupported)
                    assertFalse(hasPrivateBackupStage())
                    assertEquals(digest, sha256(archive.readBytes()))

                    val portable = store.exportImportedHistoryFixture()
                    val recovered = newBackupTarget()
                    try {
                        val validated = PortableBackupArchive.readImportedHistoryCandidate(portable)
                        assertEquals(listOf(evidence), validated.history)
                        assertTrue(validated.cut.copyOperations.isEmpty())
                        recovered.withDatabase { destinationDb ->
                            val (_, targetImports) = recovered.organizedImports(destinationDb)
                            val targetStore = recovered.backupStore(destinationDb, targetImports, copyHistoryFixture = true)
                            assertTrue(runCatching {
                                portable.inputStream().use { targetStore.restoreZip64CleanCandidate(it) }
                            }.exceptionOrNull() is InvalidPortableBackup)
                            assertTrue(targetImports.list().confirmed.isEmpty())
                            destinationDb.command("""
                                CREATE TRIGGER reject_archived_copy_history BEFORE INSERT ON backup_archived_history
                                BEGIN SELECT RAISE(ABORT, 'qa rejects archived history'); END
                            """.trimIndent())
                            val failure = runCatching {
                                portable.inputStream().use { targetStore.restoreImportedHistoryFixture(it) }
                            }.exceptionOrNull()
                            assertTrue(generateSequence(failure) { it.cause }
                                .any { it.message.orEmpty().contains("qa rejects archived history") })
                            targetStore.reconcileZip64CandidatePublication()
                            assertTrue(targetImports.list().confirmed.isEmpty())
                            assertFalse(destinationDb.backupImportHistory().hasArchived())
                            assertTrue(destinationDb.organization().nodes().isEmpty())
                            assertEquals(0, recovered.backupDirectoryForTest().list().orEmpty().count { it.startsWith("photo-") })
                            destinationDb.command("DROP TRIGGER reject_archived_copy_history")
                            portable.inputStream().use { targetStore.restoreImportedHistoryFixture(it) }
                        }
                        recovered.withDatabase { destinationDb ->
                            val (targetOrganization, targetImports) = recovered.organizedImports(destinationDb)
                            val targetStore = recovered.backupStore(destinationDb, targetImports, copyHistoryFixture = true)
                            assertEquals(setOf(existing, copied, mappedSource), targetImports.list().confirmed.toSet())
                            assertEquals(audit.localDestinationId, targetOrganization.placement(copied))
                            for (id in listOf(existing, copied, mappedSource)) {
                                val expected = imports.open(id)
                                val actual = targetImports.open(id)
                                assertArrayEquals(expected.photoBytes, actual.photoBytes)
                                assertEquals(expected.version, actual.version)
                                assertEquals(expected.snapshot.dimensions.single().measurement,
                                    actual.snapshot.dimensions.single().measurement)
                            }
                            assertEquals(evidence, ImportedCopyHistoryCodec.decode(
                                checkNotNull(destinationDb.backupImportHistory().archivedEvidence(operation.toString())),
                                operation, digest))
                            assertFalse(destinationDb.backupImportHistory().hasHistory())
                            assertNull(targetStore.findZip64CopyReceipt(operation))
                            assertTrue(destinationDb.photoCopies().completed().isEmpty())
                            assertFalse(destinationDb.trashPhotoRetirement().hasAnyRetirement())
                            assertTrue(runCatching {
                                portable.inputStream().use { targetStore.restoreImportedHistoryFixture(it) }
                            }.exceptionOrNull() is BackupTargetNotEmpty)
                            val second = targetStore.exportImportedHistoryFixture()
                            try {
                                assertEquals(listOf(evidence), PortableBackupArchive.readImportedHistoryCandidate(second).history)
                            } finally { check(second.delete()) }
                        }

                        val occupiedOperation = UUID.randomUUID()
                        val sourceDigest = sha256(portable.readBytes())
                        val prior = imports.list().confirmed.toSet()
                        db.command("""
                            CREATE TRIGGER reject_carried_history BEFORE INSERT ON backup_archived_history
                            BEGIN SELECT RAISE(ABORT, 'qa rejects carried history'); END
                        """.trimIndent())
                        val rejectedCarry = runCatching { store.publishZip64CopyCandidate(occupiedOperation,
                            store.prepareZip64CopyCandidate { portable.inputStream() }) }.exceptionOrNull()
                        assertTrue(generateSequence(rejectedCarry) { it.cause }
                            .any { it.message.orEmpty().contains("qa rejects carried history") })
                        assertNull(store.findZip64CopyReceipt(occupiedOperation))
                        assertEquals(prior, imports.list().confirmed.toSet())
                        assertEquals(3, backupDirectoryForTest().list().orEmpty().count { it.startsWith("photo-") })
                        assertFalse(db.backupImportHistory().hasArchived())
                        db.command("DROP TRIGGER reject_carried_history")
                        val interrupt = backupStore(db, imports, copyHistoryFixture = true, publication = {
                            if (it == PortableBackupStore.CandidatePublicationPoint.AFTER_DATABASE_COMMIT) {
                                throw IOException("qa lost carried history acknowledgement")
                            }
                        })
                        assertTrue(runCatching { interrupt.publishZip64CopyCandidate(occupiedOperation,
                            interrupt.prepareZip64CopyCandidate { portable.inputStream() }) }
                            .exceptionOrNull() is BackupPublicationUncertain)
                        val committed = checkNotNull(store.findZip64CopyReceipt(occupiedOperation))
                        assertEquals(sourceDigest, committed.archiveSha256)
                        val after = imports.list().confirmed.toSet()
                        val newlyAdded = after - prior
                        assertTrue(after.containsAll(prior))
                        assertEquals(3, newlyAdded.size)
                        assertEquals(committed, store.publishZip64CopyCandidate(occupiedOperation,
                            store.prepareZip64CopyCandidate { portable.inputStream() }))
                        assertEquals(after, imports.list().confirmed.toSet())
                        val archivedBinding = db.backupImportHistory().archivedBindings().single()
                        val carried = ImportedCopyHistoryCodec.decode(
                            checkNotNull(db.backupImportHistory().archivedEvidence(archivedBinding.operationId)),
                            UUID.fromString(archivedBinding.operationId), archivedBinding.archiveSha256)
                        assertEquals(evidence.archiveId, carried.archiveId)
                        assertEquals(evidence.archiveCutId, carried.archiveCutId)
                        assertEquals(evidence.archiveSha256, carried.archiveSha256)
                        assertEquals(sourceEvidence, carried.audit.single().archiveOperation)
                        val carriedTarget = carried.audit.single().links.single().localTargetId
                        assertTrue(PhotoId(checkNotNull(carriedTarget)) in newlyAdded)
                        val exactCopy = imports.open(PhotoId(carriedTarget))
                        assertArrayEquals(photoBytes, exactCopy.photoBytes)
                        assertEquals(seeded.snapshot.dimensions.single().measurement, exactCopy.snapshot.dimensions.single().measurement)
                        assertEquals(original.version, imports.open(existing).version)
                        assertEquals(sourceDigest, sha256(portable.readBytes()))
                        assertTrue(db.photoCopies().completed().isEmpty())
                        assertFalse(db.trashPhotoRetirement().hasAnyRetirement())
                        val combined = store.exportImportedHistoryFixture()
                        try {
                            assertEquals(setOf(evidence, carried), PortableBackupArchive.readImportedHistoryCandidate(combined).history.toSet())
                        } finally { check(combined.delete()) }

                        val photoToRemove = PhotoId(carriedTarget)
                        val selectedStore = backupStore(db, imports, copyHistoryFixture = true,
                            retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                        trashStore(db).trash(mapOf(photoToRemove to PhotoTrashLocation(carried.audit.single().localDestinationId)),
                            UUID.randomUUID(), 1)
                        val omitted = selectedStore.exportImportedHistoryFixture(includeTrash = false)
                        try {
                            val omission = PortableBackupArchive.readImportedHistoryCandidate(omitted)
                            assertFalse(omission.cut.includesTrash)
                            assertEquals(after - photoToRemove, omission.cut.documents.map { PhotoId(it.head.documentId) }.toSet())
                            assertTrue(omission.cut.trashEntries.none { it.photoId == photoToRemove.name })
                            val archived = omission.history.single { it.importOperation == carried.importOperation }
                            assertEquals(setOf(carried.audit.single().links.single().archiveTargetId), archived.omittedArchiveTargets)
                            assertTrue(archived.locallyRetiredTargets.isEmpty())
                            assertArrayEquals(photoBytes, mediaFile(exactCopy.snapshot.photo).readBytes())
                            assertNotNull(db.photoTrash().find(photoToRemove.name))
                            assertFalse(db.trashPhotoRetirement().hasAnyRetirement())
                            val clean = newBackupTarget()
                            clean.withDatabase { cleanDb ->
                                val (_, cleanImports) = clean.organizedImports(cleanDb)
                                val cleanStore = clean.backupStore(cleanDb, cleanImports, copyHistoryFixture = true)
                                val restored = omitted.inputStream().use { cleanStore.restoreImportedHistoryFixture(it) }
                                assertFalse(restored.includesTrash)
                                assertEquals(after - photoToRemove, cleanImports.list().confirmed.toSet())
                                assertEquals(original.version, cleanImports.open(existing).version)
                                assertFalse(cleanDb.trashPhotoRetirement().hasAnyRetirement())
                            }
                        } finally { check(omitted.delete()) }
                        val preparedDeletion = selectedStore.prepareQaTrashPhotoRetirement(
                            checkNotNull(db.photoTrash().find(photoToRemove.name)), UUID.randomUUID())
                        assertEquals(TRASH_MEDIA_PENDING, selectedStore.commitQaTrashPhotoRetirement(preparedDeletion).cleanupPhase)
                        assertTrue(runCatching { selectedStore.exportImportedHistoryFixture() }.exceptionOrNull() is InvalidPortableBackup)
                        val deletion = selectedStore.cleanupQaRetiredTrashPhoto(preparedDeletion)
                        assertEquals(TRASH_MEDIA_COMPLETE, deletion.cleanupPhase)
                        assertFalse(mediaFile(exactCopy.snapshot.photo).exists())
                        val afterDeletion = selectedStore.exportImportedHistoryFixture()
                        try {
                            val workspace = newBackupTarget()
                            workspace.withDatabase { cleanDb ->
                                val (_, cleanImports) = workspace.organizedImports(cleanDb)
                                val cleanStore = workspace.backupStore(cleanDb, cleanImports, copyHistoryFixture = true)
                                val result = afterDeletion.inputStream().use { cleanStore.restoreImportedHistoryFixture(it) }
                                assertEquals(after - photoToRemove, cleanImports.list().confirmed.toSet())
                                assertArrayEquals(photoBytes, cleanImports.open(existing).photoBytes)
                                assertTrue(result.documents.none { it.head.documentId == photoToRemove.name })
                                val projected = PortableBackupArchive.readImportedHistoryCandidate(afterDeletion).history
                                    .single { it.importOperation == carried.importOperation }
                                assertEquals(setOf(photoToRemove.name), projected.locallyRetiredTargets)
                                assertEquals(carried.audit.single().archiveOperation, projected.audit.single().archiveOperation)
                                assertFalse(cleanDb.trashPhotoRetirement().hasAnyRetirement())
                            }
                        } finally { check(afterDeletion.delete()) }
                    } finally { check(portable.delete()) }
                }
            } finally { check(archive.delete()) }
        }

    @Test
    fun isolatedJobTrashCopyUsesTouchConfirmationAndBlocksPendingPermanentDeletion() =
        isolated(allowIsolatedM2Tablet = true, timeoutMs = 120_000) {
            val existing = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(existing)
            withDatabase { db ->
                val (organization, imports) = organizedImports(db, guardTreeTrash = true)
                val (_, job) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                    listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
                val folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER, job.id,
                    "Cvičná podsložka", "", "")
                organization.moveConfirmedPhotos(mapOf(existing to null), folder.id)
                val tree = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                    db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                    { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
                val existingMarker = tree.put(job, UUID.randomUUID(), 1)
                val store = backupStore(db, imports, organizationTrashCopyFixture = true)
                val archive = store.exportOrganizationTrashCandidateToPrivateStage()
                try {
                    val prepared = store.prepareZip64CopyCandidate { archive.inputStream() }
                    val cleanup = UUID.randomUUID().toString()
                    // Private synthetic receipt only. No unlink is run, and the IDs
                    // are unrelated to the two branches under test.
                    val receipt = TrashPhotoRetirementReceipt(cleanup, UUID.randomUUID().toString(),
                        sha256(photoBytes), sha256(photoBytes), UUID.randomUUID().toString(),
                        UUID.randomUUID().toString(), sha256(photoBytes), photoBytes.size,
                        cleanupPhase = TRASH_MEDIA_PENDING)
                    db.trashPhotoRetirement().record(receipt)
                    val refusedOperation = UUID.randomUUID()
                    assertTrue(runCatching {
                        store.publishZip64CopyCandidate(refusedOperation, prepared)
                    }.exceptionOrNull() is BackupCopyTrashCleanupPending)
                    assertNull(store.findZip64CopyReceipt(refusedOperation))
                    assertEquals(3, db.organization().nodes().size)
                    assertEquals(listOf(existingMarker), tree.entries())
                    assertEquals(1, db.trashPhotoRetirement().advanceCleanup(cleanup,
                        TRASH_MEDIA_PENDING, TRASH_MEDIA_COMPLETE))

                    val checkpoint = PortableBackupCopyAttempt(dbFile.parentFile!!, ::syncPrivateDirectory)
                    val storage = DocumentStorage(repository(db), imports, organization, store,
                        backupStartup = PortableBackupStartup { store.reconcileZip64CandidatePublication() })
                    exerciseWideBackupCopyTouch(storage, checkpoint, archive, expectedTreeTrash = true) {
                        val added = (tree.entries() - existingMarker).single()
                        assertNotEquals(existingMarker.rootId, added.rootId)
                        assertTrue(imports.list().confirmed.isEmpty())
                        assertEquals(folder.id, organization.placement(existing))
                        tree.restore(added)
                        val copy = imports.list().confirmed.single()
                        assertNotEquals(existing, copy)
                        assertArrayEquals(photoBytes, imports.open(copy).photoBytes)
                        assertEquals(original.snapshot.dimensions.single().measurement,
                            imports.open(copy).snapshot.dimensions.single().measurement)
                    }
                    assertNull(checkpoint.read())
                    assertEquals(listOf(existingMarker), tree.entries())
                } finally { check(archive.delete()) }
            }
        }

    @Test
    fun candidateCopyPreviewLeavesExistingRoomDocumentsUntouched() = isolated(allowIsolatedM2Tablet = true) {
        val existingId = PhotoId(UUID.randomUUID().toString())
        val saved = seedV2Photo(existingId)
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            val backup = backupStore(db, imports)
            val zip = backup.exportZip64CandidateToPrivateStage()
            try {
                var opens = 0
                backup.prepareZip64CopyCandidate {
                    opens++
                    zip.inputStream()
                }.use { prepared ->
                    assertEquals(1, prepared.preview.photos)
                    assertEquals(1, prepared.preview.revisions)
                    assertEquals(photoBytes.size.toLong(), prepared.preview.mediaBytes)
                    assertTrue(prepared.preview.includesTrash)
                    assertEquals(listOf(existingId), imports.list().confirmed)
                    prepared.consume { graph, files ->
                        val candidate = graph.documents.single()
                        assertNotEquals(existingId.name, candidate.head.documentId)
                        assertArrayEquals(photoBytes, files.values.single().readBytes())
                        assertEquals(saved.snapshot.dimensions.map { it.measurement },
                            SnapshotCodec.decode(candidate.revisions.single().snapshot).dimensions.map { it.measurement })
                        assertEquals(1, opens)
                        assertNull(db.documents().head(candidate.head.documentId))
                    }
                }
                val reopened = imports.open(existingId)
                assertEquals(saved.version, reopened.version)
                assertEquals(saved.snapshot, reopened.snapshot)
                assertArrayEquals(photoBytes, reopened.photoBytes)
                assertEquals(listOf(existingId), imports.list().confirmed)
            } finally {
                check(zip.delete())
            }
        }
    }

    @Test
    fun copyPublicationRecoversBesideExistingRoomWork() = isolated(allowIsolatedM2Tablet = true) {
        val existingId = PhotoId(UUID.randomUUID().toString())
        val saved = seedV2Photo(existingId)
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            val customer = organization.create(UUID.randomUUID().toString(), OrganizationKind.CUSTOMER, null,
                "Cvičný zákazník", "", "")
            val job = organization.create(UUID.randomUUID().toString(), OrganizationKind.JOB, customer.id,
                "Cvičná zakázka", "", "")
            organization.moveConfirmedPhotos(mapOf(existingId to null), job.id)
            val healthy = backupStore(db, imports)
            val journal = PortableBackupRestoreJournal(backupDirectoryForTest(), ::syncPrivateDirectory,
                PortableBackupRestoreJournal.Mode.COPY)
            val zip = healthy.exportZip64CandidateToPrivateStage()
            try {
                healthy.prepareZip64CopyCandidate { zip.inputStream() }.use { prepared ->
                    try {
                        backupStore(db, imports).publishZip64CopyCandidate(UUID.randomUUID(), prepared)
                        fail("a different store must not publish the prepared copy")
                    } catch (expected: IllegalStateException) {
                        assertTrue(expected.message.orEmpty().contains("different workspace"))
                    }
                    assertEquals(listOf(existingId), imports.list().confirmed)
                }
                var freeBytes = Long.MAX_VALUE
                val shortOnSpace = backupStore(db, imports, available = { freeBytes })
                val pending = shortOnSpace.prepareZip64CopyCandidate { zip.inputStream() }
                freeBytes = 0L
                pending.use {
                    try {
                        shortOnSpace.publishZip64CopyCandidate(UUID.randomUUID(), it)
                        fail("space exhaustion during publication must not write")
                    } catch (_: PhotoSpaceUnavailable) {
                        assertNull(journal.read())
                        assertEquals(listOf(existingId), imports.list().confirmed)
                        assertEquals(2, organization.nodes().size)
                    }
                }
                for (phase in PortableBackupStore.CandidatePublicationPoint.entries) {
                    var faultCalled = false
                    val faulted = backupStore(db, imports, publication = {
                        if (phase == it) {
                            faultCalled = true
                            throw IOException("test copy interruption")
                        }
                    })
                    val operation = UUID.randomUUID()
                    try {
                        faulted.publishZip64CopyCandidate(operation,
                            faulted.prepareZip64CopyCandidate { zip.inputStream() })
                        fail("Expected ambiguous copy after known fault")
                    } catch (expected: BackupPublicationUncertain) {
                        assertEquals("test copy interruption", expected.cause?.message)
                    }
                    assertTrue(faultCalled)
                    val record = checkNotNull(journal.read()).media.single()
                    val copiedId = PhotoId(record.documentId)
                    assertNotEquals(existingId, copiedId)
                    val committed = phase == PortableBackupStore.CandidatePublicationPoint.AFTER_DATABASE_COMMIT
                    assertEquals(committed, db.photoImports().exists(copiedId.name))
                    healthy.reconcileZip64CandidatePublication()
                    assertNull(journal.read())
                    healthy.reconcileZip64CandidatePublication() // Repeated recovery must be a no-op.
                    assertEquals(committed, File(backupDirectoryForTest(), record.canonicalName).isFile)
                    val ids = imports.list().confirmed.toSet()
                    assertEquals(if (committed) setOf(existingId, copiedId) else setOf(existingId), ids)
                    assertEquals(if (committed) 4 else 2, organization.nodes().size)
                    val original = imports.open(existingId)
                    assertEquals(saved.version, original.version)
                    assertEquals(saved.snapshot, original.snapshot)
                    assertArrayEquals(photoBytes, original.photoBytes)
                    assertEquals(job.id, organization.placement(existingId))
                    val receipt = healthy.findZip64CopyReceipt(operation)
                    assertEquals(committed, receipt != null)
                    if (committed) {
                        assertEquals(BackupCopyReceipt(operation.toString(), sha256(zip.readBytes()), 1, 2), receipt)
                        assertEquals(receipt, healthy.publishZip64CopyCandidate(operation,
                            healthy.prepareZip64CopyCandidate { zip.inputStream() }))
                        assertEquals(ids, imports.list().confirmed.toSet())
                        assertEquals(4, organization.nodes().size)
                        val copied = imports.open(copiedId)
                        assertArrayEquals(photoBytes, copied.photoBytes)
                        assertEquals(saved.snapshot.dimensions.single().measurement,
                            copied.snapshot.dimensions.single().measurement)
                        assertNotEquals(saved.snapshot.dimensions.single().id, copied.snapshot.dimensions.single().id)
                        val copiedJob = checkNotNull(organization.placement(copiedId))
                        assertNotEquals(job.id, copiedJob)
                        assertNotEquals(customer.id, db.organization().node(copiedJob)?.parentId)
                    }
                }
            } finally {
                check(zip.delete())
            }
        }
    }

    @Test
    fun copyReceiptMigrationKeepsV5PhotoIntact() = isolated(allowIsolatedM2Tablet = true) {
        val originalId = PhotoId(UUID.randomUUID().toString())
        val old = seedV2Photo(originalId, schemaVersion = 5)
        val operation = UUID.randomUUID()
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            val store = backupStore(db, imports)
            assertNull(store.findZip64CopyReceipt(operation))
            val opened = imports.open(originalId)
            assertEquals(old.snapshot, opened.snapshot)
            assertEquals(old.version, opened.version)
            assertArrayEquals(photoBytes, opened.photoBytes)
            db.useWriterConnection { writer ->
                writer.usePrepared("PRAGMA user_version") {
                    assertTrue(it.step())
                    assertEquals(DOCUMENT_DATABASE_VERSION.toLong(), it.getLong(0))
                }
                writer.usePrepared("PRAGMA foreign_key_check") { assertFalse(it.step()) }
            }
        }
        withDatabase { db ->
            assertNull(db.backupCopyReceipts().find(operation.toString()))
            assertEquals(old.version, organizedImports(db).second.open(originalId).version)
        }
    }

    @Test
    fun copyReceiptSurvivesReopenWithoutMediaJournalAndDistinguishesIntent() = isolated(allowIsolatedM2Tablet = true) {
        val operation = UUID.randomUUID()
        lateinit var archive: File
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            organization.create(UUID.randomUUID().toString(), OrganizationKind.CUSTOMER, null,
                "Cvičný zákazník", "", "")
            val store = backupStore(db, imports)
            archive = store.exportZip64CandidateToPrivateStage()
            val interrupted = backupStore(db, imports, publication = {
                if (it == PortableBackupStore.CandidatePublicationPoint.AFTER_DATABASE_COMMIT) {
                    throw IOException("test acknowledgement lost without media")
                }
            })
            try {
                interrupted.publishZip64CopyCandidate(operation,
                    interrupted.prepareZip64CopyCandidate { archive.inputStream() })
                fail("expected lost acknowledgement")
            } catch (_: BackupPublicationUncertain) {}
            assertNull(PortableBackupRestoreJournal(backupDirectoryForTest(), ::syncPrivateDirectory,
                PortableBackupRestoreJournal.Mode.COPY).read())
        }
        try {
            withDatabase { db ->
                val (organization, imports) = organizedImports(db)
                val store = backupStore(db, imports)
                val saved = store.findZip64CopyReceipt(operation)
                assertEquals(BackupCopyReceipt(operation.toString(), sha256(archive.readBytes()), 0, 1), saved)
                assertEquals(saved, store.publishZip64CopyCandidate(operation,
                    store.prepareZip64CopyCandidate { archive.inputStream() }))
                assertEquals(2, organization.nodes().size)
                val different = store.exportZip64CandidateToPrivateStage()
                try {
                    store.publishZip64CopyCandidate(operation,
                        store.prepareZip64CopyCandidate { different.inputStream() })
                    fail("cannot rebind an operation to different archive bytes")
                } catch (_: BackupCopyOperationConflict) {
                    assertEquals(2, organization.nodes().size)
                } finally {
                    check(different.delete())
                }
                val intentional = store.publishZip64CopyCandidate(UUID.randomUUID(),
                    store.prepareZip64CopyCandidate { archive.inputStream() })
                assertNotEquals(checkNotNull(saved).operationId, intentional.operationId)
                assertEquals(saved.archiveSha256, intentional.archiveSha256)
                assertEquals(3, organization.nodes().size)
            }
        } finally {
            check(archive.delete())
        }
    }

    @Test
    fun copyConfirmationStateReadsSystemSelectionAndReportsLostAcknowledgement() =
        isolated(allowIsolatedM2Tablet = true, timeoutMs = 90_000) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val existing = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(existing)
            withDatabase { db ->
                val (_, imports) = organizedImports(db)
                val source = backupStore(db, imports)
                var commitCalls = 0
                val fault = backupStore(db, imports, publication = {
                    if (it == PortableBackupStore.CandidatePublicationPoint.AFTER_DATABASE_COMMIT) {
                        ++commitCalls
                        throw IOException("test lost user-facing acknowledgement")
                    }
                })
                val startup = PortableBackupStartup { source.reconcileZip64CandidatePublication() }
                val directory = Files.createTempDirectory(dbFile.parentFile!!.toPath(), "copy-ui-receipt").toFile()
                fun checkpoint() = PortableBackupCopyAttempt(directory, ::syncPrivateDirectory)
                fun state(scope: CoroutineScope) = PortableBackupUiState(context, scope, { fault }, { true },
                    pausePhotoRefresh = {}, operationEnded = {}, wideCandidate = true, startupGate = { startup },
                    hasCopyOption = true, copyCheckpointOverride = checkpoint())
                suspend fun waitFor(predicate: () -> Boolean) = withContext(Dispatchers.Main) {
                    withTimeout(10_000) { while (!predicate()) delay(20) }
                }
                val archive = source.exportZip64CandidateToPrivateStage()
                val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
                val recreatedScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
                val first = state(firstScope)
                try {
                    withContext(Dispatchers.Main) { first.checkPreviousCopy() }
                    waitFor { first.copyChecked }
                    withWideBackupFromSystemPicker(context, archive) { chosen ->
                        withContext(Dispatchers.Main) { first.prepareCopySelected(chosen) }
                        waitFor { first.copyPreview != null && !first.busy }
                        assertEquals(listOf(existing), imports.list().confirmed)
                        assertNull(checkpoint().read())
                        withContext(Dispatchers.Main) {
                            assertEquals(1, first.copyPreview?.photos)
                            first.confirmCopy()
                            first.confirmCopy()
                        }
                        waitFor { first.copyResult != null && !first.busy }
                    }
                    val result = checkNotNull(withContext(Dispatchers.Main) { first.copyResult })
                    val copy = (imports.list().confirmed.toSet() - existing).single()
                    assertEquals(1, result.receipt?.photoCount)
                    assertEquals(original.snapshot.dimensions.single().measurement,
                        imports.open(copy).snapshot.dimensions.single().measurement)
                    firstScope.cancel()
                    val recreated = state(recreatedScope)
                    withContext(Dispatchers.Main) { recreated.checkPreviousCopy() }
                    waitFor { recreated.copyChecked }
                    assertEquals(result, withContext(Dispatchers.Main) { recreated.copyResult })
                    assertEquals(setOf(existing, copy), imports.list().confirmed.toSet())
                    withContext(Dispatchers.Main) { recreated.acknowledgePreviousCopy() }
                    waitFor { recreated.copyResult == null && !recreated.copyChecking }
                    assertNull(checkpoint().read())
                    assertEquals(1, commitCalls)
                    assertEquals(original.version, imports.open(existing).version)
                } finally {
                    withContext(Dispatchers.Main) { first.discardCopyPreview() }
                    firstScope.cancel()
                    recreatedScope.cancel()
                    check(archive.delete())
                }
            }
        }

    @Test
    fun copyPickerInSecondOpenWindowMustRecheckTheFirstImport() =
        isolated(allowIsolatedM2Tablet = true, timeoutMs = 90_000) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val existing = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(existing)
            withDatabase { db ->
                val (_, imports) = organizedImports(db)
                val store = backupStore(db, imports)
                val startup = PortableBackupStartup { store.reconcileZip64CandidatePublication() }
                val directory = Files.createTempDirectory(dbFile.parentFile!!.toPath(), "copy-two-windows").toFile()
                fun checkpoint() = PortableBackupCopyAttempt(directory, ::syncPrivateDirectory)
                fun state(scope: CoroutineScope) = PortableBackupUiState(context, scope, { store }, { true },
                    pausePhotoRefresh = {}, operationEnded = {}, wideCandidate = true, startupGate = { startup },
                    hasCopyOption = true, copyCheckpointOverride = checkpoint())
                suspend fun waitFor(predicate: () -> Boolean) = withContext(Dispatchers.Main) {
                    withTimeout(10_000) { while (!predicate()) delay(20) }
                }
                val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
                val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
                val first = state(firstScope)
                val second = state(secondScope)
                val archive = store.exportZip64CandidateToPrivateStage()
                try {
                    withContext(Dispatchers.Main) {
                        first.checkPreviousCopy()
                        second.checkPreviousCopy()
                    }
                    waitFor { first.copyChecked && second.copyChecked }
                    withWideBackupFromSystemPicker(context, archive) { chosen ->
                        withContext(Dispatchers.Main) {
                            first.prepareCopySelected(chosen)
                            assertTrue(second.openPicker())
                        }
                        waitFor { first.copyPreview != null && !first.busy }
                        withContext(Dispatchers.Main) { first.confirmCopy() }
                        waitFor { first.copyResult != null && !first.busy }

                        // The second picker returns after the first window writes.
                        withContext(Dispatchers.Main) { second.prepareCopySelected(chosen) }
                        waitFor { !second.busy }
                        withContext(Dispatchers.Main) {
                            assertNull(second.copyPreview)
                            assertFalse("A stale picker must show the recheck action, not start another import",
                                second.copyChecked)
                            assertEquals(R.string.backup_import_copy_needs_review, second.notice)
                            second.checkPreviousCopy()
                        }
                        waitFor { second.copyChecked }
                        withContext(Dispatchers.Main) {
                            assertEquals(first.copyResult, second.copyResult)
                            first.acknowledgePreviousCopy()
                        }
                        waitFor { first.copyResult == null && !first.copyChecking }
                        withContext(Dispatchers.Main) { second.acknowledgePreviousCopy() }
                        waitFor { !second.copyChecking }
                        withContext(Dispatchers.Main) { assertFalse(second.copyChecked) }
                    }
                    assertNull(checkpoint().read())
                    val copy = (imports.list().confirmed.toSet() - existing).single()
                    assertEquals(original.version, imports.open(existing).version)
                    assertArrayEquals(photoBytes, imports.open(copy).photoBytes)
                    assertEquals(original.snapshot.dimensions.single().measurement,
                        imports.open(copy).snapshot.dimensions.single().measurement)
                } finally {
                    withContext(Dispatchers.Main) {
                        first.discardCopyPreview()
                        second.discardCopyPreview()
                    }
                    firstScope.cancel()
                    secondScope.cancel()
                    check(archive.delete())
                }
            }
        }

    @Test
    fun standardBackupRestoresThroughRealMainActivityAndRefusesReplacement() =
        isolated(allowStandardM2Tablet = true, timeoutMs = 90_000) {
            val storage = AppDocumentStorage.get(context)
            val backup = checkNotNull(storage.backup)
            assertFalse(backup.canConfirmFixtureTrashPurge)
            assertNotNull(storage.treeTrash)
            check(checkNotNull(storage.treeTrash).entries().isEmpty())
            check(storage.imports.list().confirmed.isEmpty()) { "Expected a new standard QA application workspace" }
            val id = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(id)
            val (archive, job) = withDatabase { db ->
                val (organization, imports) = organizedImports(db, guardTreeTrash = true)
                val (_, placement) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                    listOf("Ověření na tabletu", "", ""), UUID.randomUUID().toString(), "Ověření zálohy", "", "")
                organization.moveConfirmedPhotos(mapOf(id to null), placement.id)
                backupStore(db, imports).exportZip64CandidateToPrivateStage() to placement
            }
            try {
                val digest = sha256(archive.readBytes())
                val checkpoint = PortableBackupCopyAttempt(context.filesDir, ::syncPrivateDirectory)
                exerciseWideBackupCopyTouch(storage, checkpoint, archive, useRealMainActivity = true,
                    expectedRestoreNotice = R.string.backup_restored,
                    expectedRepeatRestoreNotice = R.string.backup_target_not_empty,
                    beforeRestore = { assertTrue(storage.imports.list().confirmed.isEmpty()) }) {
                    val reopened = storage.imports.open(id)
                    assertArrayEquals(photoBytes, reopened.photoBytes)
                    assertEquals(original.version, reopened.version)
                    assertEquals(original.snapshot, reopened.snapshot)
                    assertEquals(job.id, checkNotNull(storage.organization).placement(id))
                    assertEquals(listOf(id), storage.imports.list().confirmed)
                    assertNull(checkpoint.read())
                }
                assertEquals(digest, sha256(archive.readBytes()))
            } finally { check(archive.delete()) }
        }

    @Test
    fun standardBackupCopiesWithoutReplacingWorkThroughRealMainActivity() =
        isolated(allowStandardM2Tablet = true, timeoutMs = 90_000) {
            val storage = AppDocumentStorage.get(context)
            val imports = storage.imports
            val existing = imports.list().confirmed.single()
            val active = imports.open(existing)
            val id = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(id)
            val archive = withDatabase { db ->
                val (_, sourceImports) = organizedImports(db)
                backupStore(db, sourceImports).exportZip64CandidateToPrivateStage()
            }
            try {
                val checkpoint = PortableBackupCopyAttempt(context.filesDir, ::syncPrivateDirectory)
                exerciseWideBackupCopyTouch(storage, checkpoint, archive, useRealMainActivity = true,
                    beforeCopy = { assertEquals(listOf(existing), imports.list().confirmed) }) {
                    val copied = (imports.list().confirmed.toSet() - existing).single()
                    val reopened = imports.open(copied)
                    assertNotEquals(id, copied)
                    assertArrayEquals(photoBytes, reopened.photoBytes)
                    assertEquals(original.snapshot.dimensions.single().measurement,
                        reopened.snapshot.dimensions.single().measurement)
                    assertEquals(active.version, imports.open(existing).version)
                    assertEquals(active.snapshot, imports.open(existing).snapshot)
                }
                assertNull(checkpoint.read())
            } finally { check(archive.delete()) }
        }

    @Test
    fun standardBackupSavesVerifiedZipAndKeepsReversibleTrash() =
        isolated(allowStandardM2Tablet = true, timeoutMs = 90_000) {
            val storage = AppDocumentStorage.get(context)
            val imports = storage.imports
            val organization = checkNotNull(storage.organization)
            val tree = checkNotNull(storage.treeTrash)
            val placed = imports.list().confirmed.single { organization.placement(it) != null }
            val placement = checkNotNull(organization.placement(placed))
            val node = organization.nodes().single { it.id == placement }
            val original = imports.open(placed)
            val visible = imports.list().confirmed.toSet() - placed
            check(visible.size == 1) { "Run the empty restore and occupied-copy checks first." }
            val marker = tree.put(node, UUID.randomUUID(), 1)
            assertFalse(checkNotNull(storage.backup).canConfirmFixtureTrashPurge)
            try {
                assertEquals(listOf(marker), tree.entries())
                val checkpoint = PortableBackupCopyAttempt(context.filesDir, ::syncPrivateDirectory)
                exerciseWideBackupCopyTouch(storage, checkpoint, archive = null, useRealMainActivity = true,
                    saveAndInspect = { file ->
                        val cut = PortableBackupArchive.readImportedHistoryCandidate(file).cut
                        assertFalse(cut.includesTrash)
                        assertTrue(cut.organizationTrash.isEmpty())
                        assertEquals(visible.map { it.documentId }, cut.documents.map { it.head.documentId })
                    }) {
                    assertEquals(listOf(marker), tree.entries())
                }
            } finally { tree.restore(marker) }
            assertTrue(tree.entries().isEmpty())
            val reopened = imports.open(placed)
            assertEquals(original.version, reopened.version)
            assertEquals(original.snapshot, reopened.snapshot)
            assertEquals(placement, organization.placement(placed))
        }

    @Test
    fun slowAndroidBackupPickerCancelLeavesEmptyWorkspace() =
        isolated(allowStandardM2Tablet = true, timeoutMs = 65_000) {
            withDatabase { db ->
                val (_, imports) = organizedImports(db)
                val backup = backupStore(db, imports)
                assertFalse(db.backupCatalog().hasNonSyntheticWork())
                checkSlowRestoreFromAndroidPicker(backup)
                assertFalse(db.backupCatalog().hasNonSyntheticWork())
                assertFalse(imports.hasBackupDrafts())
                assertFalse(hasRestoredMedia())
                assertTrue(restoreStageNames().isEmpty())
                assertNull(backup.directRestoreResult())
            }
        }

    @Test
    fun cancelledBlockedBackupProviderReleasesRestoreWorkspaceWithoutPublishing() =
        isolated(allowStandardM2Tablet = true, timeoutMs = 45_000) {
            val photo = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(photo)
            val source = withDatabase { db ->
                val (_, imports) = organizedImports(db)
                backupStore(db, imports).exportToPrivateStage()
            }
            val target = newBackupTarget()
            try {
                target.withDatabase { db ->
                    val (_, imports) = target.organizedImports(db)
                    val backup = target.backupStore(db, imports)
                    val gate = PortableBackupProviderRead()
                    val control = PortableBackupRestoreControl()
                    val entered = java.util.concurrent.CountDownLatch(1)
                    val release = java.util.concurrent.CountDownLatch(1)
                    val closed = java.util.concurrent.CountDownLatch(1)
                    val archive = source.readBytes()
                    kotlinx.coroutines.coroutineScope {
                        val pending = async(Dispatchers.IO) {
                            runCatching {
                                backup.restoreFromDocument(control) {
                                    gate.open(control::checkpoint) {
                                        entered.countDown()
                                        check(release.await(12, java.util.concurrent.TimeUnit.SECONDS))
                                        PortableBackupSizedSource(object : java.io.ByteArrayInputStream(archive) {
                                            override fun close() { closed.countDown() }
                                        }, archive.size.toLong())
                                    }
                                }
                            }.exceptionOrNull()
                        }
                        try {
                            assertTrue(entered.await(4, java.util.concurrent.TimeUnit.SECONDS))
                            assertTrue(control.requestCancellation())
                            assertTrue(withTimeout(4_000) { pending.await() } is BackupRestoreCancelled)
                            assertFalse(db.backupCatalog().hasNonSyntheticWork())
                            assertFalse(target.hasRestoredMedia())
                            assertTrue(target.restoreStageNames().isEmpty())
                            assertEquals(1L, closed.count)

                            // Real Room and the same store can restore an
                            // independent local source while the provider still waits.
                            withTimeout(4_000) { archive.inputStream().use { backup.restoreClean(it) } }
                            assertEquals(listOf(photo), imports.list().confirmed)
                            assertEquals(original.snapshot, imports.open(photo).snapshot)
                            assertEquals(1L, closed.count)
                        } finally {
                            release.countDown()
                        }
                        assertTrue(closed.await(3, java.util.concurrent.TimeUnit.SECONDS))
                        assertEquals(listOf(photo), imports.list().confirmed)
                        assertArrayEquals(photoBytes, imports.open(photo).photoBytes)
                        assertTrue(target.restoreStageNames().isEmpty())
                    }
                }
            } finally { check(source.delete()) }
        }

    @Test
    fun legacyPhotoTrashWaitsForAnotherEditorUsingTheSameWorkspace() =
        isolated(allowStandardM2Tablet = true, timeoutMs = 45_000) {
            // Gate the device/package through isolated(...) before emulating
            // the ordinary feature switches. This never opens ordinary app data.
            val noTrial = object : android.app.Application() {
                init { attachBaseContext(context) }
                override fun getPackageName() = "cz.craftplan.app"
            }
            val id = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(id)
            withDatabase { db ->
                val (organization, imports) = organizedImports(db)
                val storage = DocumentStorage(repository(db), imports, organization,
                    trash = trashStore(db))
                withContext(Dispatchers.Main) {
                    val owners = androidx.lifecycle.ViewModelStore()
                    val editor = PhotoEditorState(noTrial, storage.synthetic, storage)
                    val browser = PhotoEditorState(noTrial, storage.synthetic, storage)
                    owners.put("isolated-legacy-editor", editor)
                    owners.put("isolated-legacy-browser", browser)
                    suspend fun awaitState(label: String, ready: () -> Boolean) {
                        repeat(250) {
                            if (ready()) return
                            delay(20)
                        }
                        error("Timed out waiting for $label; editor=${editor.storageDiagnostic}, browser=${browser.photoListStatus}")
                    }
                    try {
                        assertFalse(editor.treeTrashEnabled)
                        assertFalse(browser.treeTrashEnabled)
                        editor.openPhoto(id)
                        browser.refreshImports()
                        awaitState("legacy editor and photo catalog") {
                            !editor.openingPhoto && browser.photoListStatus == PhotoListStatus.READY
                        }
                        assertNotNull(editor.photo)
                        editor.editGesture(true)
                        val blocked = kotlinx.coroutines.CompletableDeferred<Boolean>()
                        browser.trashOrganizationPhotos(setOf(id)) { blocked.complete(it) }
                        assertFalse("Legacy photo Trash accepted while another editor was active", withTimeout(5_000) { blocked.await() })
                        assertTrue(browser.organizationTrashBlockedByEditor)
                        assertTrue(imports.list().trashEntries.isEmpty())
                        assertEquals(original.version, imports.open(id).version)
                        editor.editGesture(false)
                        editor.closePhoto()
                        val accepted = kotlinx.coroutines.CompletableDeferred<Boolean>()
                        browser.trashOrganizationPhotos(setOf(id)) { accepted.complete(it) }
                        assertTrue(withTimeout(5_000) { accepted.await() })
                        awaitState("catalog includes the trashed photo") {
                            browser.importedPhotos.trashEntries.any { it.photoId == id.documentId }
                        }
                        browser.restoreOrganizationPhotos(browser.importedPhotos.trashEntries.filter { it.photoId == id.documentId })
                        awaitState("photo restored to catalog") { id in browser.importedPhotos.confirmed }
                        val restored = imports.open(id)
                        assertArrayEquals(photoBytes, restored.photoBytes)
                        assertEquals(original.version, restored.version)
                        assertEquals(original.snapshot, restored.snapshot)
                    } finally { owners.clear() }
                }
            }
        }

    @Test
    fun ordinaryStyleCandidateRoundTripsBackupAndCopiesBesideMigratedWork() =
        ordinaryStyleCandidateBackupAndCopy(openInPicker = true)

    @Test
    fun ordinaryStyleCandidateBackupAndCopyFromExactSavedAndroidUri() =
        ordinaryStyleCandidateBackupAndCopy(openInPicker = false)

    private fun ordinaryStyleCandidateBackupAndCopy(openInPicker: Boolean) =
        isolated(allowStartupOnlyTablet = true, timeoutMs = 120_000) {
            check(context.isolatedM2BackupCandidateQaEnabled() && context.backupStartupProtectionEnabled() &&
                context.backupSingleWritableWindowEnabled() && context.backupDirectRestoreEvidenceEnabled() &&
                !context.wideBackupEnabled() && !BuildConfig.USE_LEGACY_EDITOR_DEFAULTS)
            val args = InstrumentationRegistry.getArguments()
            check(args.getString(if (openInPicker) "craftplanCopyTouchQa" else "craftplanWideSystemSaveQa") == "true")
            val storage = AppDocumentStorage.get(context)
            val backup = checkNotNull(storage.backup)
            val organization = checkNotNull(storage.organization)
            check(!backup.canConfirmFixtureTrashPurge && storage.treeTrash?.entries()?.isEmpty() == true)
            val imports = storage.imports
            val existing = imports.list().confirmed.single()
            val active = imports.open(existing)
            check(active.snapshot.dimensions.single().measurement == ManualLengthMeasurement.parse("1/3 in"))
            assertArrayEquals(photoBytes, active.photoBytes)
            check(!imports.hasBackupDrafts())
            val nodesBefore = organization.nodes()
            val job = if (nodesBefore.isEmpty()) {
                check(organization.placement(existing) == null)
                val (_, created) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                    listOf("Cvičný zákazník", "", ""), UUID.randomUUID().toString(), "Cvičné měření", "", "")
                organization.moveConfirmedPhotos(mapOf(existing to null), created.id)
                created
            } else {
                // Retry only our precisely identified fixture from an earlier preflight.
                // Never restart if the import may already have published anything.
                check(args.getString("craftplanIntegratedRetryFixtureQa") == "true" && nodesBefore.size == 2)
                val customer = nodesBefore.single { it.kind == OrganizationKind.CUSTOMER && it.name == "Cvičný zákazník" }
                nodesBefore.single {
                    it.kind == OrganizationKind.JOB && it.name == "Cvičné měření" &&
                        it.parentId == customer.id && organization.placement(existing) == it.id
                }
            }
            val archive = File(backupDirectoryForTest(), "round-trip.zip")
            check(!archive.exists())
            val checkpoint = PortableBackupCopyAttempt(context.filesDir, ::syncPrivateDirectory)
            fun assertOriginal(reopened: OpenDocument) {
                assertEquals(active.version, reopened.version)
                assertEquals(active.snapshot, reopened.snapshot)
                assertArrayEquals(photoBytes, reopened.photoBytes)
            }
            suspend fun assertCopy(): PhotoId {
                val copied = (imports.list().confirmed.toSet() - existing).single()
                val imported = imports.open(copied)
                assertArrayEquals(photoBytes, imported.photoBytes)
                assertEquals(active.snapshot.dimensions.single().measurement, imported.snapshot.dimensions.single().measurement)
                val copiedJobId = checkNotNull(organization.placement(copied))
                assertNotEquals(job.id, copiedJobId)
                val nodes = organization.nodes().associateBy { it.id }
                val copiedJob = checkNotNull(nodes[copiedJobId])
                val copiedCustomer = checkNotNull(nodes[copiedJob.parentId])
                assertNotEquals(job.parentId, copiedCustomer.id)
                assertEquals("Cvičné měření", copiedJob.name)
                assertEquals("Cvičný zákazník", copiedCustomer.name)
                assertOriginal(imports.open(existing))
                assertEquals(job.id, organization.placement(existing))
                return copied
            }
            val copy: PhotoId
            if (openInPicker) {
                val localBackup = QaLocalBackupFile()
                var published: PhotoId? = null
                localBackup.createDirectory()
                try {
                    exerciseWideBackupCopyTouch(storage, checkpoint, archive = null, useRealMainActivity = true,
                        retainedLocalBackup = localBackup,
                        saveAndInspect = { selected ->
                            Files.copy(selected.toPath(), archive.toPath())
                            val verified = PortableBackupArchive.readImportedHistoryCandidate(archive).cut
                            assertEquals(2, verified.nodes.size)
                            assertEquals(listOf(existing.documentId), verified.documents.map { it.head.documentId })
                        }) {
                        assertOriginal(imports.open(existing))
                        assertEquals(listOf(existing), imports.list().confirmed)
                    }
                    val hash = sha256(archive.readBytes())
                    exerciseWideBackupCopyTouch(storage, checkpoint, archive = archive, useRealMainActivity = true,
                        retainedLocalBackup = localBackup,
                        expectedRestoreNotice = R.string.backup_target_not_empty) {
                        assertOriginal(imports.open(existing))
                        assertEquals(listOf(existing), imports.list().confirmed)
                        assertEquals(job.id, organization.placement(existing))
                    }
                    exerciseWideBackupCopyTouch(storage, checkpoint, archive = archive, useRealMainActivity = true,
                        retainedLocalBackup = localBackup,
                        expectedCounts = listOf(1, 1, 0, 1, 1), beforeCopy = {
                            assertEquals(listOf(existing), imports.list().confirmed)
                        }) {
                        published = assertCopy()
                    }
                    assertEquals(hash, localBackup.shell("sha256sum ${localBackup.path}").substringBefore(' '))
                } finally { localBackup.cleanUp() }
                copy = checkNotNull(published)
            } else {
                // Use the exact document Android granted to CreateDocument. This
                // deliberately does not claim coverage of the OpenDocument UI.
                val documents = PortableBackupAndroidDocuments(context)
                val exported = backup.exportOrganizationTrashCandidateToPrivateStage()
                val operation = UUID.randomUUID()
                var published: PhotoId? = null
                try {
                    val hash = sha256(exported.readBytes())
                    val verified = PortableBackupArchive.readImportedHistoryCandidate(exported).cut
                    assertEquals(2, verified.nodes.size)
                    assertEquals(listOf(existing.documentId), verified.documents.map { it.head.documentId })
                    val saved = saveWideBackupToSystemDocument(context, exported) { exactDocument ->
                        try {
                            documents.restoreOrganizationTrashCandidateFromDocument(
                                backup, exactDocument, PortableBackupRestoreControl(), recordOutcome = true)
                            fail("Direct restore must refuse an occupied workspace")
                        } catch (_: BackupTargetNotEmpty) {
                            assertEquals(listOf(existing), imports.list().confirmed)
                            assertOriginal(imports.open(existing))
                            assertEquals(job.id, organization.placement(existing))
                        }
                        val receipt = withContext(Dispatchers.IO) {
                            documents.prepareZip64CopyFromDocument(
                                backup, exactDocument, PortableBackupRestoreControl()).use { prepared ->
                                assertEquals(hash, prepared.archiveSha256)
                                assertEquals(listOf(existing), imports.list().confirmed)
                                backup.publishZip64CopyCandidate(operation, prepared)
                            }
                        }
                        published = assertCopy()
                        assertEquals(hash, receipt.archiveSha256)
                        assertEquals(receipt, backup.findZip64CopyReceipt(operation))
                        withContext(Dispatchers.IO) {
                            documents.prepareZip64CopyFromDocument(
                                backup, exactDocument, PortableBackupRestoreControl()).use {
                                assertEquals(receipt, backup.publishZip64CopyCandidate(operation, it))
                            }
                        }
                        assertEquals(published, assertCopy())
                        assertEquals(hash, checkNotNull(context.contentResolver.openInputStream(exactDocument))
                            .use { sha256(it.readBytes()) })
                    }
                    assertEquals(hash, saved.sha256)
                } finally { check(exported.delete()) }
                copy = checkNotNull(published)
            }
            assertNull(checkpoint.read())
            val inst = InstrumentationRegistry.getInstrumentation()
            val home = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
            try {
                StandardBackupRestartUi(inst.uiAutomation, context).await(R.string.organization_menu)
                assertEquals(setOf(existing, copy), imports.list().confirmed.toSet())
                assertOriginal(imports.open(existing))
                assertNull(checkpoint.read())
            } finally { inst.runOnMainSync { home.finish() } }
            println("CRAFTPLAN_M2_INTEGRATED_CANDIDATE_ROUNDTRIP_OK openPicker=$openInPicker")
        }

    /** New instrumentation process, read-only check of the fixture already
     * committed by the exact-document test. Never import or clean it again. */
    @Test
    fun ordinaryStyleCandidateRetainsExactlyOneCopyAfterFreshProcess() =
        isolated(allowStartupOnlyTablet = true, timeoutMs = 65_000) {
            check(context.isolatedM2BackupCandidateQaEnabled() &&
                InstrumentationRegistry.getArguments().getString("craftplanIntegratedVerifyPersistedQa") == "true")
            val inst = InstrumentationRegistry.getInstrumentation()
            val home = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
            try {
                StandardBackupRestartUi(inst.uiAutomation, context).await(R.string.organization_menu)
                val storage = AppDocumentStorage.get(context)
                val imports = storage.imports
                val organization = checkNotNull(storage.organization)
                val photos = imports.list().confirmed
                assertEquals(2, photos.size)
                assertFalse(imports.hasBackupDrafts())
                val nodes = organization.nodes().associateBy { it.id }
                assertEquals(4, nodes.size)
                val parents = photos.map { id ->
                    val opened = imports.open(id)
                    assertArrayEquals(photoBytes, opened.photoBytes)
                    assertEquals(ManualLengthMeasurement.parse("1/3 in"), opened.snapshot.dimensions.single().measurement)
                    val job = checkNotNull(nodes[organization.placement(id)])
                    assertEquals(OrganizationKind.JOB, job.kind)
                    assertEquals("Cvičné měření", job.name)
                    val customer = checkNotNull(nodes[job.parentId])
                    assertEquals(OrganizationKind.CUSTOMER, customer.kind)
                    assertEquals("Cvičný zákazník", customer.name)
                    job.id to customer.id
                }
                assertEquals(2, parents.map { it.first }.toSet().size)
                assertEquals(2, parents.map { it.second }.toSet().size)
                assertNull(PortableBackupCopyAttempt(context.filesDir, ::syncPrivateDirectory).read())
                println("CRAFTPLAN_M2_PERSISTED_ONE_COPY photos=2 jobs=2 customers=2")
            } finally { inst.runOnMainSync { home.finishAndRemoveTask() } }
        }

    @Test
    fun ordinaryStyleCandidateSelectsZipInAndroidAndConfirmsCopy() =
        isolated(allowStartupOnlyTablet = true, timeoutMs = 100_000) {
            val inst = InstrumentationRegistry.getInstrumentation()
            val app = context.applicationContext as android.app.Application
            check(app.isolatedM2BackupCandidateQaEnabled() && Build.MODEL == "SM-X936B" &&
                InstrumentationRegistry.getArguments().getString("craftplanIntegratedPickerQa") == "true")
            val automation = inst.uiAutomation
            val priorFlags = automation.serviceInfo.flags
            val ui = StandardBackupRestartUi(automation, app)
            val storage = AppDocumentStorage.get(app)
            val imports = storage.imports
            val organization = checkNotNull(storage.organization)
            val backup = checkNotNull(storage.backup)
            val checkpoint = PortableBackupCopyAttempt(app.filesDir, ::syncPrivateDirectory)
            val ids = imports.list().confirmed.toSet()
            val nodes = organization.nodes().associateBy { it.id }
            val versions = ids.associateWith { imports.open(it) }
            val placements = ids.associateWith { organization.placement(it) }
            check(ids.size == 2 && nodes.size == 4 && placements.values.filterNotNull().toSet().size == 2 &&
                nodes.values.all { it.name in setOf("Cvičné měření", "Cvičný zákazník") } &&
                versions.values.all { it.photoBytes.contentEquals(photoBytes) &&
                    it.snapshot.dimensions.single().measurement == ManualLengthMeasurement.parse("1/3 in") })
            check(checkpoint.read() == null && !imports.hasBackupDrafts())

            suspend fun verifyPhotos() {
                assertEquals(ids, imports.list().confirmed.toSet())
                for (id in ids) {
                    val before = versions.getValue(id)
                    val after = imports.open(id)
                    assertEquals(before.version, after.version)
                    assertEquals(before.snapshot, after.snapshot)
                    assertArrayEquals(before.photoBytes, after.photoBytes)
                    assertEquals(placements[id], organization.placement(id))
                }
            }

            val home = inst.startActivitySync(android.content.Intent(app, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
            fun chooseArchive(button: Int) {
                ui.await(button, enabled = true)
                ui.click(button)
                val picker = QaLocalDocumentPicker(app)
                picker.selectExactProviderDocument("CraftPlan QA ZIP source", "CraftPlan-QA-picker-fixture.zip")
            }
            try {
                automation.serviceInfo = automation.serviceInfo.apply {
                    this.flags = priorFlags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                }
                ui.click(R.string.organization_menu)
                ui.click(R.string.editor_settings)
                ui.click(R.string.backup_settings)
                chooseArchive(R.string.backup_restore)
                ui.await(R.string.backup_restore_confirmation_title)
                ui.click(R.string.backup_restore_now)
                ui.await(R.string.backup_target_not_empty)
                verifyPhotos()
                assertEquals(nodes, organization.nodes().associateBy { it.id })
                println("CRAFTPLAN_M2_PICKER_OCCUPIED_REFUSED")

                chooseArchive(R.string.backup_import_copy)
                ui.await(app.getString(R.string.backup_import_copy_summary, 1, 0, 0, 0, 0))
                ui.click(android.R.string.cancel)
                ui.await(R.string.backup_import_copy, enabled = true)
                ui.assertAbsent(R.string.backup_import_copy_confirm)
                assertNull(checkpoint.read())
                verifyPhotos()
                assertEquals(nodes, organization.nodes().associateBy { it.id })
                println("CRAFTPLAN_M2_PICKER_PREVIEW_CANCELLED")

                chooseArchive(R.string.backup_import_copy)
                ui.await(app.getString(R.string.backup_import_copy_summary, 1, 0, 0, 0, 0))
                ui.click(R.string.backup_import_copy_confirm)
                ui.await(app.getString(R.string.backup_import_copy_done, 0, 1))
                val attempt = checkNotNull(checkpoint.read())
                val receipt = checkNotNull(backup.findZip64CopyReceipt(attempt.id))
                assertEquals(attempt.archiveSha256, receipt.archiveSha256)
                assertEquals(0, receipt.photoCount)
                assertEquals(1, receipt.organizationNodeCount)
                val after = organization.nodes().associateBy { it.id }
                assertEquals(nodes, after.filterKeys { it in nodes })
                val imported = (after.keys - nodes.keys).single()
                assertNotEquals("1e45df8e-8ab3-41e7-aaaf-a95d647b9900", imported)
                assertEquals("QA Android Picker Fixture", after.getValue(imported).name)
                verifyPhotos()
                ui.click(R.string.backup_import_copy_acknowledge)
                ui.await(R.string.backup_import_copy, enabled = true)
                assertNull(checkpoint.read())
                assertEquals(receipt, backup.findZip64CopyReceipt(attempt.id))
                println("CRAFTPLAN_M2_PICKER_CONFIRMED acknowledged=true newNodes=1 protectedPhotos=2")
            } finally {
                automation.serviceInfo = automation.serviceInfo.apply { this.flags = priorFlags }
                inst.runOnMainSync { home.finishAndRemoveTask() }
            }
        }

    @Test
    fun recoveryOnlyCandidateKeepsReceiptAndBlocksUnreconciledWrites() =
        isolated(allowStartupOnlyTablet = true, timeoutMs = 80_000) {
            check(context.isolatedM2BackupRecoveryOnlyQaEnabled() &&
                InstrumentationRegistry.getArguments().getString("craftplanRecoveryOnlyQa") == "true")
            val root = context.filesDir
            val store = AppDocumentStorage.get(context)
            val backup = checkNotNull(store.backup)
            val catalog = checkNotNull(store.organization)
            val ids = store.imports.list().confirmed.toSet()
            val nodes = catalog.nodes().associateBy { it.id }
            val placement = ids.associateWith { catalog.placement(it) }
            val opened = ids.associateWith { store.imports.open(it) }
            check(ids.size == 2 && nodes.size == 5 && nodes.values.count { it.name == "QA Android Picker Fixture" } == 1 &&
                opened.values.all { it.photoBytes.contentEquals(photoBytes) &&
                    it.snapshot.dimensions.single().measurement == ManualLengthMeasurement.parse("1/3 in") })
            val receiptAttempt = openDocumentDatabase(context, File(root, "m1-documents.db")).let { db ->
                try {
                    db.useReaderConnection { reader ->
                        reader.usePrepared("SELECT operationId, archiveSha256 FROM backup_copy_receipt WHERE photoCount = 0 AND organizationNodeCount = 1") { row ->
                            check(row.step())
                            val attempt = BackupCopyAttempt(UUID.fromString(row.getText(0)), row.getText(1))
                            check(!row.step())
                            attempt
                        }
                    }
                } finally { db.close() }
            }
            val receipt = checkNotNull(backup.findZip64CopyReceipt(receiptAttempt.id))
            val checkpoint = PortableBackupCopyAttempt(root, ::syncPrivateDirectory)
            check(checkpoint.read() == null)
            checkpoint.persist(receiptAttempt) // Re-present the exact known synthetic, committed outcome.

            val journalDir = File(root, PortableBackupScratch.DIRECTORY_NAME).also { check(it.isDirectory) }
            val journal = File(journalDir, PortableBackupRestoreJournal.Mode.COPY.fileName)
            val broken = byteArrayOf(0x43, 0x50, 0x43, 0x31)
            val inst = InstrumentationRegistry.getInstrumentation()
            val ui = StandardBackupRestartUi(inst.uiAutomation, context)
            var key: Any? = null
            var activity: MainActivity? = null
            fun fileKey() = Files.readAttributes(journal.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
                java.nio.file.LinkOption.NOFOLLOW_LINKS).fileKey()
            fun removeOwnedJournal() {
                key?.let { owned ->
                    check(fileKey() == owned && journal.readBytes().contentEquals(broken))
                    Files.delete(journal.toPath())
                    syncPrivateDirectory(journalDir)
                    key = null
                }
            }
            try {
                Files.write(journal.toPath(), broken, java.nio.file.StandardOpenOption.CREATE_NEW,
                    java.nio.file.StandardOpenOption.WRITE)
                key = checkNotNull(fileKey())
                java.nio.channels.FileChannel.open(journal.toPath(), java.nio.file.StandardOpenOption.WRITE).use { it.force(true) }
                syncPrivateDirectory(journalDir)
                val window = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
                activity = window
                ui.await(R.string.backup_startup_failed)
                ui.assertAbsent(R.string.organization_menu, R.string.organization_add, R.string.backup_recovery_results)
                assertArrayEquals(broken, journal.readBytes())
                assertEquals(receiptAttempt, checkpoint.read())
                removeOwnedJournal()
                ui.click(R.string.backup_startup_retry)
                ui.await(R.string.organization_menu)
                inst.runOnMainSync {
                    val state = androidx.lifecycle.ViewModelProvider(window)[PhotoEditorState::class.java].portableBackup
                    check(state.hasCopyReview && state.hasDirectRestoreReceipt && !state.hasCopyOption &&
                        !state.openPicker() && !state.openDirectRestorePicker())
                    state.prepare()
                    check(!state.busy && !state.prepared)
                }
                ui.click(R.string.organization_menu)
                ui.click(R.string.editor_settings)
                ui.assertAbsent(R.string.backup_settings)
                ui.click(R.string.backup_recovery_results)
                ui.await(context.getString(R.string.backup_import_copy_done, 0, 1))
                ui.assertAbsent(R.string.backup_prepare, R.string.backup_restore, R.string.backup_import_copy,
                    R.string.backup_save, R.string.backup_share)
                ui.click(R.string.backup_import_copy_acknowledge)
                val deadline = android.os.SystemClock.uptimeMillis() + 8_000
                while (checkpoint.read() != null && android.os.SystemClock.uptimeMillis() < deadline) delay(50)
                assertNull(checkpoint.read())
                assertEquals(receipt, backup.findZip64CopyReceipt(receiptAttempt.id))
                assertEquals(ids, store.imports.list().confirmed.toSet())
                assertEquals(nodes, catalog.nodes().associateBy { it.id })
                for (id in ids) {
                    val after = store.imports.open(id)
                    assertEquals(opened.getValue(id).version, after.version)
                    assertEquals(opened.getValue(id).snapshot, after.snapshot)
                    assertArrayEquals(photoBytes, after.photoBytes)
                    assertEquals(placement[id], catalog.placement(id))
                }
                println("CRAFTPLAN_M2_RECOVERY_ONLY_VERIFIED blocked=true receipt=true photos=2")
            } finally {
                inst.runOnMainSync { activity?.finishAndRemoveTask() }
                removeOwnedJournal()
            }
        }

    @Test
    fun ordinaryStyleStartupProtectionMigratesWorkAndKeepsNewFeaturesDisabled() =
        isolated(allowStartupOnlyTablet = true, timeoutMs = 65_000) {
            val inst = InstrumentationRegistry.getInstrumentation()
            val ui = StandardBackupRestartUi(inst.uiAutomation, context)
            check(context.isolatedM2StartupQaEnabled() && context.backupStartupProtectionEnabled() &&
                context.backupSingleWritableWindowEnabled() && !context.portableBackupTrialEnabled() &&
                !context.wideBackupEnabled() && !BuildConfig.USE_LEGACY_EDITOR_DEFAULTS)
            val photo = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(photo)
            val root = context.filesDir
            // This run requires a clean isolated target. Never replace a database
            // or media already present, even in the test package.
            check(root.listFiles().orEmpty().none {
                it.name.startsWith("m1-documents.db") || it.name.startsWith("photo-") ||
                    it.name == PortableBackupScratch.DIRECTORY_NAME
            })
            val dbFile = File(root, "m1-documents.db")
            val mediaName = original.snapshot.photo.mediaFileName()
            val media = File(root, mediaName)
            fun installOwned(from: File, to: File) {
                Files.copy(from.toPath(), to.toPath())
                java.nio.channels.FileChannel.open(to.toPath(), java.nio.file.StandardOpenOption.WRITE).use { it.force(true) }
            }
            installOwned(this@isolated.dbFile, dbFile)
            installOwned(File(backupDirectoryForTest(), mediaName), media)
            syncPrivateDirectory(root)
            fun newWindow(): MainActivity = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
            fun close(window: MainActivity) {
                inst.runOnMainSync { window.finish() }
                val deadline = android.os.SystemClock.uptimeMillis() + 8_000
                var destroyed = false
                while (!destroyed && android.os.SystemClock.uptimeMillis() < deadline) {
                    inst.runOnMainSync { destroyed = window.isDestroyed }
                    if (!destroyed) android.os.SystemClock.sleep(40)
                }
                check(destroyed)
            }
            var owner: MainActivity? = null
            var second: MainActivity? = null
            var ownedJournal: Pair<File, Any>? = null
            val broken = byteArrayOf(0x43, 0x50, 0x43, 0x31)
            fun journalKey(file: File): Any = checkNotNull(Files.readAttributes(file.toPath(),
                java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                .also { check(it.isRegularFile) }.fileKey())
            fun removeOwnedJournal() {
                ownedJournal?.let { (file, key) ->
                    check(journalKey(file) == key && file.readBytes().contentEquals(broken))
                    Files.delete(file.toPath())
                    syncPrivateDirectory(checkNotNull(file.parentFile))
                    ownedJournal = null
                }
            }

            try {
                val window = newWindow()
                owner = window
                ui.await(R.string.organization_menu)
                lateinit var state: PhotoEditorState
                inst.runOnMainSync { state = androidx.lifecycle.ViewModelProvider(window)[PhotoEditorState::class.java] }
                check(!state.treeTrashEnabled && !state.fixtureTrashToolsEnabled && !state.portableBackup.hasTrashOption &&
                    !state.portableBackup.hasCopyOption && !state.portableBackup.hasDirectRestoreReceipt)
                ui.click(R.string.organization_menu)
                ui.click(R.string.editor_settings)
                ui.await(R.string.editor_settings)
                ui.assertAbsent(R.string.backup_settings)
                val storage = AppDocumentStorage.get(context)
                check(storage.treeTrash == null && storage.backup?.canConfirmFixtureTrashPurge == false)
                val reopened = storage.imports.open(photo)
                assertEquals(original.targetId, reopened.version.revisionId)
                assertEquals(original.snapshot, reopened.snapshot)
                assertArrayEquals(photoBytes, reopened.photoBytes)
                val blocked = newWindow()
                second = blocked
                assertNotEquals(window.taskId, blocked.taskId)
                ui.await(R.string.backup_workspace_window_title)
                ui.click(R.string.backup_workspace_window_close)
                close(blocked)
                second = null
                close(window)
                owner = null

                val hashes = listOf(dbFile, media).associateWith { sha256(it.readBytes()) }
                val directory = File(root, PortableBackupScratch.DIRECTORY_NAME).also { check(it.isDirectory) }
                val file = File(directory, PortableBackupRestoreJournal.Mode.COPY.fileName)
                Files.write(file.toPath(), broken, java.nio.file.StandardOpenOption.CREATE_NEW,
                    java.nio.file.StandardOpenOption.WRITE)
                ownedJournal = file to journalKey(file)
                java.nio.channels.FileChannel.open(file.toPath(), java.nio.file.StandardOpenOption.WRITE).use { it.force(true) }
                syncPrivateDirectory(directory)

                owner = newWindow()
                ui.await(R.string.backup_startup_failed)
                ui.assertAbsent(R.string.organization_menu, R.string.organization_add, R.string.backup_settings)
                assertArrayEquals(broken, file.readBytes())
                for ((witness, hash) in hashes) assertEquals(hash, sha256(witness.readBytes()))
                removeOwnedJournal()
                ui.click(R.string.backup_startup_retry)
                ui.await(R.string.organization_menu)
                assertEquals(original.snapshot, storage.imports.open(photo).snapshot)
                println("CRAFTPLAN_ORDINARY_STARTUP_ONLY_PROFILE_OK")
            } finally {
                inst.runOnMainSync { second?.finish(); owner?.finish() }
                removeOwnedJournal()
            }
        }

    @Test
    fun standardBackupRejectsCorruptRestoreAndCopyJournalsWithoutChangingWork() =
        isolated(allowStandardM2Tablet = true, timeoutMs = 65_000) {
            val inst = InstrumentationRegistry.getInstrumentation()
            val ui = StandardBackupRestartUi(inst.uiAutomation, context)
            val root = context.filesDir
            val database = File(root, "m1-documents.db")
            val media = root.listFiles().orEmpty().filter {
                it.isFile && it.name.startsWith("photo-") && it.name.endsWith(".jpg")
            }
            check(database.isFile && media.size == 3 && media.all {
                it.length() == photoBytes.size.toLong() && sha256(it.readBytes()) == sha256(photoBytes)
            }) { "Expected seeded isolated test photos" }
            val witnesses = (media + database).associateWith { sha256(it.readBytes()) }
            fun assertUnchanged() {
                for ((file, expected) in witnesses) assertEquals(expected, sha256(file.readBytes()))
            }

            val owned = linkedMapOf<File, Pair<Any, ByteArray>>()
            fun key(file: File): Any = checkNotNull(Files.readAttributes(file.toPath(),
                java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                .also { check(it.isRegularFile) }.fileKey())
            fun removeOnlyOwned(file: File) {
                val (createdKey, contents) = checkNotNull(owned[file])
                check(key(file) == createdKey && file.readBytes().contentEquals(contents))
                Files.delete(file.toPath())
                syncPrivateDirectory(checkNotNull(file.parentFile))
                owned.remove(file)
            }
            var activity: MainActivity? = null
            try {
                // Both broken records are new; never replace any pending real journal.
                // Keep the genuine file names and recognizable header but truncate the payload.
                val files = PortableBackupScratch.acquire(root).use { lease ->
                    PortableBackupRestoreJournal.Mode.entries.associateWith { mode ->
                        val file = File(lease.directory, mode.fileName)
                        val contents = java.nio.ByteBuffer.allocate(9).putInt(mode.magic)
                            .putInt(0x5A5AA5A5).put(mode.ordinal.toByte()).array()
                        java.nio.channels.FileChannel.open(file.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS).use { out ->
                            val buffer = java.nio.ByteBuffer.wrap(contents)
                            while (buffer.hasRemaining()) check(out.write(buffer) > 0)
                            out.force(true)
                        }
                        owned[file] = key(file) to contents
                        syncPrivateDirectory(lease.directory)
                        file
                    }
                }
                fun assertBlocked() {
                    ui.await(R.string.backup_startup_failed)
                    ui.assertAbsent(R.string.organization_menu, R.string.organization_add, R.string.backup_settings)
                    for ((file, state) in owned) {
                        assertEquals(state.first, key(file))
                        assertArrayEquals(state.second, file.readBytes())
                    }
                    assertUnchanged()
                }
                fun newWindow(): MainActivity = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
                val first = newWindow()
                activity = first
                assertBlocked()

                // Copy is checked first. Retire only our copy fixture and let
                // a fresh Activity prove the direct journal independently.
                removeOnlyOwned(files.getValue(PortableBackupRestoreJournal.Mode.COPY))
                inst.runOnMainSync { first.finish() }
                val deadline = android.os.SystemClock.uptimeMillis() + 8_000
                var destroyed = false
                while (!destroyed && android.os.SystemClock.uptimeMillis() < deadline) {
                    inst.runOnMainSync { destroyed = first.isDestroyed }
                    if (!destroyed) android.os.SystemClock.sleep(40)
                }
                check(destroyed)
                val second = newWindow()
                activity = second
                assertNotSame(first, second)
                assertBlocked()

                removeOnlyOwned(files.getValue(PortableBackupRestoreJournal.Mode.RESTORE))
                ui.click(R.string.backup_startup_retry)
                ui.await(R.string.organization_menu)
                val storage = AppDocumentStorage.get(context)
                val photos = storage.imports.list().confirmed
                assertEquals(3, photos.size)
                for (id in photos) assertArrayEquals(photoBytes, storage.imports.open(id).photoBytes)
                println("CRAFTPLAN_CORRUPT_JOURNALS_BLOCK_WRITES_OK")
            } finally {
                inst.runOnMainSync { activity?.finish() }
                for (file in owned.keys.toList()) removeOnlyOwned(file)
            }
        }

    @Test
    fun standardBackupStartupGateSurvivesRecreationAndCompetingTask() =
        isolated(allowStandardM2Tablet = true, timeoutMs = 65_000) {
            val inst = InstrumentationRegistry.getInstrumentation()
            val app = context.applicationContext as android.app.Application
            val ui = StandardBackupRestartUi(inst.uiAutomation, context)
            val root = context.filesDir
            val database = File(root, "m1-documents.db")
            check(database.isFile) { "Expected seeded isolated test workspace" }
            val media = root.listFiles().orEmpty().filter {
                it.isFile && it.name.startsWith("photo-") && it.name.endsWith(".jpg")
            }
            check(media.size == 3 && media.all { it.length() == photoBytes.size.toLong() })
            val witnesses = (media + database).associateWith { sha256(it.readBytes()) }
            fun assertUnchanged() {
                for ((file, hash) in witnesses) assertEquals(hash, sha256(file.readBytes()))
            }

            val resumed = java.util.concurrent.LinkedBlockingQueue<MainActivity>()
            val callbacks = object : android.app.Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) = Unit
                override fun onActivityStarted(activity: android.app.Activity) = Unit
                override fun onActivityPaused(activity: android.app.Activity) = Unit
                override fun onActivityStopped(activity: android.app.Activity) = Unit
                override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) = Unit
                override fun onActivityDestroyed(activity: android.app.Activity) = Unit
                override fun onActivityResumed(activity: android.app.Activity) {
                    if (activity is MainActivity) resumed.add(activity)
                }
            }
            fun newWindow(): MainActivity = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
            fun waitResumed(differentFrom: MainActivity): MainActivity {
                val deadline = android.os.SystemClock.uptimeMillis() + 8_000
                while (android.os.SystemClock.uptimeMillis() < deadline) {
                    val activity = resumed.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    if (activity !== differentFrom) return activity
                }
                error("Expected recreation of the isolated workspace Activity")
            }
            fun assertClosedGate() {
                ui.await(R.string.backup_startup_failed)
                ui.assertAbsent(R.string.organization_menu, R.string.organization_add, R.string.backup_settings)
                assertUnchanged()
            }

            val blocker = PortableBackupScratch.acquire(root)
            var released = false
            var first: MainActivity? = null
            var recreated: MainActivity? = null
            var second: MainActivity? = null
            app.registerActivityLifecycleCallbacks(callbacks)
            try {
                first = newWindow()
                assertClosedGate()
                val original = checkNotNull(first)
                val originalTask = original.taskId
                inst.runOnMainSync { original.recreate() }
                val owner = waitResumed(original)
                recreated = owner
                assertEquals(originalTask, owner.taskId)
                assertClosedGate()

                second = newWindow()
                assertNotEquals(owner.taskId, second.taskId)
                ui.await(R.string.backup_workspace_window_title)
                ui.assertAbsent(R.string.organization_menu, R.string.organization_add, R.string.backup_settings)
                ui.click(R.string.backup_workspace_window_close)
                assertClosedGate()

                blocker.close()
                released = true
                ui.click(R.string.backup_startup_retry)
                ui.await(R.string.organization_menu)
                val storage = AppDocumentStorage.get(context)
                val photos = storage.imports.list().confirmed
                assertEquals(3, photos.size)
                for (id in photos) assertArrayEquals(photoBytes, storage.imports.open(id).photoBytes)
                println("CRAFTPLAN_STARTUP_RECREATION_STAYED_CLOSED_OK")
            } finally {
                if (!released) blocker.close()
                app.unregisterActivityLifecycleCallbacks(callbacks)
                inst.runOnMainSync { second?.finish(); recreated?.finish(); first?.finish() }
            }
        }

    @Test
    fun standardBackupSecondWindowCannotOpenSameWorkspace() =
        checkStandardBackupSecondWindow(activeFlows = false)

    @Test
    fun standardBackupSecondWindowCannotOpenDuringEditorAndCamera() =
        checkStandardBackupSecondWindow(activeFlows = true)

    private fun checkStandardBackupSecondWindow(activeFlows: Boolean) =
        isolated(allowStandardM2Tablet = true, timeoutMs = 65_000) {
            val inst = InstrumentationRegistry.getInstrumentation()
            val ui = StandardBackupRestartUi(inst.uiAutomation, context)
            val storage = AppDocumentStorage.get(context)
            val beforeList = storage.imports.list()
            val before = beforeList.confirmed.toSet()
            val hadDrafts = storage.imports.hasBackupDrafts()
            check(before.size == 3 && (!hadDrafts || activeFlows &&
                beforeList.captures.size == 1 && beforeList.captures.toSet() == beforeList.emptyCaptureOnly &&
                beforeList.pending.isEmpty() && beforeList.unconfirmedPublications.isEmpty())) {
                "Expected only isolated restart test photos and at most one previously observed empty draft"
            }
            val original = before.associateWith { storage.imports.open(it) }
            for (opened in original.values) assertArrayEquals(photoBytes, opened.photoBytes)
            val prefs = context.getSharedPreferences("editor_preferences", Context.MODE_PRIVATE)
            val priorCameraChoice = if (activeFlows) prefs.getString("photo_camera", null) else null
            if (activeFlows) {
                check(context.checkSelfPermission(android.Manifest.permission.CAMERA) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED) { "Isolated camera permission not granted" }
            }
            fun newWindow(): MainActivity = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
            fun waitForDestroy(activity: MainActivity) {
                val deadline = android.os.SystemClock.uptimeMillis() + 8_000
                var destroyed = false
                while (!destroyed && android.os.SystemClock.uptimeMillis() < deadline) {
                    inst.runOnMainSync { destroyed = activity.isDestroyed }
                    if (!destroyed) android.os.SystemClock.sleep(40)
                }
                check(destroyed) { "Isolated Activity did not close" }
            }
            val first = newWindow()
            var second: MainActivity? = null
            var later: MainActivity? = null
            try {
                ui.await(R.string.organization_menu)
                fun verifyBlockedWindow(activeLabel: Int) {
                    val other = newWindow()
                    second = other
                    assertNotSame(first, other)
                    assertNotEquals(first.taskId, other.taskId)
                    ui.await(R.string.backup_workspace_window_title)
                    ui.assertAbsent(R.string.organization_menu, R.string.organization_add, R.string.backup_settings)
                    ui.click(R.string.backup_workspace_window_close)
                    waitForDestroy(other)
                    second = null
                    ui.await(activeLabel, enabled = true)
                }
                if (activeFlows) {
                    lateinit var state: PhotoEditorState
                    inst.runOnMainSync {
                        state = androidx.lifecycle.ViewModelProvider(first)[PhotoEditorState::class.java]
                        state.openPhoto(before.first())
                    }
                    ui.await(R.string.document_saved)
                    verifyBlockedWindow(R.string.document_saved)
                    inst.runOnMainSync {
                        check(state.currentPhoto?.id == before.first())
                        state.closePhoto()
                        state.choosePhotoCamera(PhotoCamera.CRAFTPLAN)
                    }
                    ui.await(R.string.organization_menu)
                    ui.click(R.string.organization_add)
                    ui.click(R.string.photo_camera_shoot)
                    ui.await(R.string.camera_x_shutter, enabled = true)
                    var canceledId: PhotoId? = null
                    inst.runOnMainSync { canceledId = state.captureInFlight }
                    val reserved = CameraCaptureStore.outputFile(context.filesDir, checkNotNull(canceledId))
                    check(reserved.isFile && reserved.length() == 0L)
                    try {
                        verifyBlockedWindow(R.string.camera_x_shutter)
                    } finally {
                        second?.let { unwanted ->
                            inst.runOnMainSync { unwanted.finish() }
                            waitForDestroy(unwanted)
                        }
                        ui.click(R.string.camera_x_close)
                    }
                    ui.await(R.string.organization_menu)
                    val settledBy = android.os.SystemClock.uptimeMillis() + 8_000
                    var settled = false
                    while (!settled && android.os.SystemClock.uptimeMillis() < settledBy) {
                        inst.runOnMainSync { settled = !state.importBusy && state.captureInFlight == null }
                        if (!settled) android.os.SystemClock.sleep(40)
                    }
                    check(settled && !reserved.exists()) { "Unused built-in camera output was not removed" }
                } else {
                    verifyBlockedWindow(R.string.organization_menu)
                }
                ui.click(R.string.organization_menu)
                ui.click(R.string.editor_settings)
                ui.click(R.string.backup_settings)
                ui.await(R.string.backup_prepare)
                inst.runOnMainSync { first.finish() }
                waitForDestroy(first)
                later = newWindow()
                ui.await(R.string.organization_menu)
                assertEquals(before, storage.imports.list().confirmed.toSet())
                for ((id, previous) in original) {
                    val reopened = storage.imports.open(id)
                    assertEquals(previous.version, reopened.version)
                    assertEquals(previous.snapshot, reopened.snapshot)
                    assertArrayEquals(previous.photoBytes, reopened.photoBytes)
                }
                assertEquals(beforeList.captures.toSet(), storage.imports.list().captures.toSet())
                assertEquals(hadDrafts, storage.imports.hasBackupDrafts())
                println(if (activeFlows) "CRAFTPLAN_STANDARD_EDITOR_CAMERA_WINDOW_GUARD_OK"
                    else "CRAFTPLAN_STANDARD_SECOND_WINDOW_GUARD_OK")
            } finally {
                inst.runOnMainSync { later?.finish(); second?.finish(); first.finish() }
                if (activeFlows) check(prefs.edit().putString("photo_camera", priorCameraChoice).commit())
            }
        }

    /** Run only in the isolated standard package after the three standard
     * UI checks. Use its real filesDir/database; no application test hook. */
    @Test
    fun killStandardCopyAtPublicationBoundary(): Unit = runBlocking {
        val (context, root, phase) = standardCopyRestartRoot(create = true)
        val inst = InstrumentationRegistry.getInstrumentation()
        val source = Fixture(context, inst.context, File(root, "source").apply { check(mkdir()) })
        val originalId = PhotoId(UUID.randomUUID().toString())
        source.seedV2Photo(originalId)
        val zip = source.withDatabase { db ->
            val (_, imports) = source.organizedImports(db)
            source.backupStore(db, imports).exportZip64CandidateToPrivateStage()
        }
        // Only the two synthetic photos seeded by the previous tablet tests may
        // be present. Abort rather than changing a different workspace.
        val storage = AppDocumentStorage.get(context)
        val existing = storage.imports.list().confirmed.sortedBy { it.name }
        check(existing.size == 2 && !storage.imports.hasBackupDrafts())
        val originals = existing.map { id ->
            val opened = storage.imports.open(id)
            check(opened.photoBytes.contentEquals(source.photoBytes))
            check(opened.snapshot.dimensions.single().measurement ==
                snapshot("1/3 in").dimensions.single().measurement)
            "${id.name} ${opened.version.revisionId} ${sha256(SnapshotCodec.encode(opened.snapshot))}"
        }
        val scratch = PortableBackupScratch.acquire(context.filesDir)
        val journal = PortableBackupRestoreJournal(scratch.directory, ::syncPrivateDirectory,
            PortableBackupRestoreJournal.Mode.COPY)
        val checkpoint = PortableBackupCopyAttempt(context.filesDir, ::syncPrivateDirectory)
        check(journal.read() == null && checkpoint.read() == null)
        val op = UUID.randomUUID()
        val digest = sha256(zip.readBytes())
        val expected = if (phase == "before") PortableBackupStore.CandidatePublicationPoint.AFTER_MEDIA_RENAME
            else PortableBackupStore.CandidatePublicationPoint.AFTER_DATABASE_COMMIT
        val db = openDocumentDatabase(context, File(context.filesDir, "m1-documents.db"))
        val store = PortableBackupStore(context.filesDir, ::syncPrivateDirectory,
            { staged, final -> Os.rename(staged.absolutePath, final.absolutePath) }, RoomDocumentTransactions(db),
            db.organization(), db.photoImports(), db.backupCatalog(), db.photoCopies(), db.photoTrash(),
            db.backupCopyReceipts(), db.organizationTreeTrash(), { !storage.imports.hasBackupDrafts() },
            scratchDirectory = { scratch.directory }, publicationJournalDirectory = scratch.directory,
            allowOrganizationTrashCopy = true, allowCopyHistoryForFixture = true,
            candidateCheckpoint = { point ->
                if (point == expected) {
                    val record = checkNotNull(journal.read()).media.single()
                    check(checkpoint.read() == BackupCopyAttempt(op, digest))
                    File(root, "expected").outputStream().use { out ->
                        out.write((listOf(phase, android.os.Process.myPid().toString(), op.toString(),
                            record.canonicalName) + originals).joinToString("\n").toByteArray())
                        out.fd.sync()
                    }
                    syncPrivateDirectory(root)
                    println("CRAFTPLAN_STANDARD_COPY_KILL phase=$phase pid=${android.os.Process.myPid()}")
                    System.out.flush()
                    android.os.Process.killProcess(android.os.Process.myPid())
                    Thread.sleep(2_000)
                    error("QA process did not stop at publication boundary")
                }
            },
        ) { photo, bytes ->
            previewJpeg(ImportCandidate(photo.id, photo.sha256), bytes, photo).bitmap.recycle()
        }
        val prepared = store.prepareZip64CopyCandidate { zip.inputStream() }
        checkpoint.persist(BackupCopyAttempt(op, digest))
        store.publishZip64CopyCandidate(op, prepared)
        error("Expected process termination did not occur")
    }

    @Test
    fun standardMainActivityRecoversCopyAfterProcessDeath(): Unit = runBlocking {
        val (context, root, phase) = standardCopyRestartRoot(create = false)
        val inst = InstrumentationRegistry.getInstrumentation()
        val lines = File(root, "expected").readLines()
        check(lines.size == 6 && lines[0] == phase)
        check(lines[1].toInt() != android.os.Process.myPid()) { "Verifier must be a new process" }
        val op = UUID.fromString(lines[2])
        val journal = PortableBackupRestoreJournal(File(context.filesDir, PortableBackupScratch.DIRECTORY_NAME),
            ::syncPrivateDirectory, PortableBackupRestoreJournal.Mode.COPY)
        val pending = checkNotNull(journal.read())
        val record = pending.media.single()
        assertEquals(lines[3], record.canonicalName)
        val media = File(context.filesDir, record.canonicalName)
        assertTrue(media.isFile)
        val confirmation = PortableBackupCopyAttempt(context.filesDir, ::syncPrivateDirectory)
        assertEquals(op, confirmation.read()?.id)
        val committed = phase == "after"
        // Only MainActivity is allowed to perform recovery. Hold the real
        // scratch lease until the closed gate has been observed on screen.
        val blocker = PortableBackupScratch.acquire(context.filesDir)
        var leaseHeld = true
        var activity: MainActivity? = null
        try {
            activity = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val ui = StandardBackupRestartUi(inst.uiAutomation, context)
            ui.await(R.string.backup_startup_failed)
            ui.assertAbsent(R.string.organization_menu, R.string.organization_add)
            assertEquals(pending, journal.read())
            assertTrue(media.isFile)
            blocker.close()
            leaseHeld = false
            ui.click(R.string.backup_startup_retry)
            ui.await(R.string.organization_menu)
            // MainActivity returned to Home before the test asks any backup
            // API for a receipt; receipt reads can independently recover.
            assertNull(journal.read())
            assertEquals(committed, media.isFile)
            val storage = AppDocumentStorage.get(context)
            val originals = lines.drop(4).map { line ->
                val (name, revision, digest) = line.split(' ')
                PhotoId(name).also { id ->
                    val reopened = storage.imports.open(id)
                    assertEquals(revision, reopened.version.revisionId)
                    assertEquals(digest, sha256(SnapshotCodec.encode(reopened.snapshot)))
                }
            }.toSet()
            val active = storage.imports.list().confirmed.toSet()
            assertTrue(active.containsAll(originals))
            assertEquals(if (committed) 3 else 2, active.size)
            val receipt = checkNotNull(storage.backup).findZip64CopyReceipt(op)
            assertEquals(committed, receipt != null)
            if (committed) {
                val reopened = storage.imports.open((active - originals).single())
                assertEquals(record.documentId, reopened.snapshot.photo.id.documentId)
                assertEquals(record.sha256, sha256(reopened.photoBytes))
                assertEquals(snapshot("1/3 in").dimensions.single().measurement,
                    reopened.snapshot.dimensions.single().measurement)
            }
            ui.click(R.string.organization_menu)
            ui.click(R.string.editor_settings)
            ui.click(R.string.backup_settings)
            if (committed) ui.await(context.getString(R.string.backup_import_copy_done, 1, 0))
            else ui.await(R.string.backup_import_copy_not_done)
            ui.click(R.string.backup_import_copy_acknowledge)
            ui.await(R.string.backup_import_copy)
            assertNull(confirmation.read())
            assertEquals(active, storage.imports.list().confirmed.toSet())
            println("CRAFTPLAN_STANDARD_COPY_RECOVERED phase=$phase oldPid=${lines[1]} newPid=${android.os.Process.myPid()}")
            check(root.deleteRecursively())
        } finally {
            if (leaseHeld) blocker.close()
            inst.runOnMainSync { activity?.finish() }
        }
    }

    private fun standardCopyRestartRoot(create: Boolean): Triple<Context, File, String> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        check(context.portableBackupTrialEnabled() && !context.wideBackupEnabled() &&
            !BuildConfig.ENABLE_STRESS_TOOLS && Build.MODEL == "SM-X936B" &&
            args.getString("craftplanStandardTabletQa") == "true")
        val phase = checkNotNull(args.getString("craftplanStandardRestartPhase"))
        check(phase in setOf("before", "after"))
        val nonce = checkNotNull(args.getString("craftplanStandardRestartNonce"))
        check(nonce.matches(Regex("[a-f0-9]{32}")))
        val root = File(context.cacheDir, "standard-copy-restart-$nonce")
        check(if (create) root.mkdir() else root.isDirectory)
        syncPrivateDirectory(context.cacheDir)
        return Triple(context, root, phase)
    }

    @Test
    fun v6CopyWithoutTrashFromHomeThroughSettingsAndSystemPicker() = v6BackupThroughMenu(save = false)

    @Test
    fun v6SaveWithoutTrashFromHomeThroughSettingsAndSystemPicker() = v6BackupThroughMenu(save = true)

    private fun v6BackupThroughMenu(save: Boolean) =
        isolated(allowIsolatedM2Tablet = true, timeoutMs = 90_000) {
            val existing = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(existing)
            val source = newBackupTarget()
            val photo = PhotoId(UUID.randomUUID().toString())
            val seeded = source.seedV2Photo(photo)
            val native = source.withDatabase { db ->
                val (organization, imports) = source.organizedImports(db)
                val (_, job) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                    listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičné", "", "")
                val copy = source.copyStore(db)
                val operation = UUID.randomUUID()
                copy.reserve(copy.pin(operation, mapOf(photo to null), job.id))
                copy.resume(operation)
                source.backupStore(db, imports).exportZip64CandidateToPrivateStage()
            }
            val carrier = newBackupTarget()
            try {
                val v6 = carrier.withDatabase { db ->
                    val (_, imports) = carrier.organizedImports(db)
                    val store = carrier.backupStore(db, imports, copyHistoryFixture = true)
                    val operation = UUID.randomUUID()
                    store.publishZip64CopyCandidate(operation, store.prepareZip64CopyCandidate { native.inputStream() })
                    val copy = checkNotNull(store.findImportedCopyHistoryForFixture(operation)).audit.single()
                    val copiedPhoto = PhotoId(checkNotNull(copy.links.single().localTargetId))
                    carrier.trashStore(db).trash(mapOf(copiedPhoto to PhotoTrashLocation(copy.localDestinationId)),
                        UUID.randomUUID(), 1)
                    if (save) {
                        val (organization, _) = carrier.organizedImports(db)
                        val checkpoint = PortableBackupCopyAttempt(carrier.dbFile.parentFile!!, ::syncPrivateDirectory)
                        val storage = DocumentStorage(carrier.repository(db), imports, organization, store,
                            backupStartup = PortableBackupStartup { store.reconcileZip64CandidatePublication() })
                        val live = (imports.list().confirmed.toSet() - copiedPhoto).single()
                        val active = imports.open(live)
                        val placement = organization.placement(live)
                        val originalTrash = db.photoTrash().all()
                        assertEquals(1, originalTrash.size)
                        exerciseWideBackupCopyTouch(storage, checkpoint, archive = null, saveAndInspect = { file ->
                            var mediaCount = 0
                            val saved = PortableBackupArchive.readImportedHistoryCandidate(file, stageMedia = { _, bytes ->
                                assertArrayEquals(photoBytes, bytes)
                                mediaCount++
                            })
                            assertEquals(1, mediaCount)
                            assertFalse(saved.cut.includesTrash)
                            assertTrue(saved.cut.trashEntries.isEmpty())
                            val only = saved.cut.documents.single()
                            assertEquals(live.documentId, only.head.documentId)
                            assertEquals(active.version.revisionId, only.head.revisionId)
                            assertEquals(active.snapshot, SnapshotCodec.decode(only.revisions.first().snapshot))
                            assertEquals(placement, only.nodeId)
                            assertEquals(1, saved.history.single().omittedArchiveTargets.size)
                        }) {
                            assertEquals(originalTrash, db.photoTrash().all())
                            val reopened = imports.open(live)
                            assertArrayEquals(active.photoBytes, reopened.photoBytes)
                            assertEquals(active.version, reopened.version)
                            assertEquals(active.snapshot, reopened.snapshot)
                            assertNull(checkpoint.read())
                        }
                        return@withDatabase null
                    }
                    // Same route as the Settings export button.
                    store.exportOrganizationTrashCandidateToPrivateStage(includeTrash = false)
                } ?: return@isolated
                try {
                    val archive = PortableBackupArchive.readImportedHistoryCandidate(v6)
                    assertFalse(archive.cut.includesTrash)
                    assertEquals(1, archive.cut.documents.size)
                    assertEquals(1, archive.history.single().omittedArchiveTargets.size)

                    // Direct restore is deliberately different from import-as-copy.
                    // It may keep IDs only when the isolated workspace is empty.
                    val clean = newBackupTarget()
                    val originalDocument = archive.cut.documents.single()
                    val restoredId = PhotoId(originalDocument.head.documentId)
                    val archiveDigest = sha256(v6.readBytes())
                    clean.withDatabase { db ->
                        val (organization, imports) = clean.organizedImports(db)
                        val store = clean.backupStore(db, imports, copyHistoryFixture = true)
                        val checkpoint = PortableBackupCopyAttempt(clean.dbFile.parentFile!!, ::syncPrivateDirectory)
                        val storage = DocumentStorage(clean.repository(db), imports, organization, store,
                            backupStartup = PortableBackupStartup { store.reconcileZip64CandidatePublication() })
                        suspend fun verifyExactRestoredWork() {
                            assertEquals(listOf(restoredId), imports.list().confirmed)
                            val opened = imports.open(restoredId)
                            assertArrayEquals(photoBytes, opened.photoBytes)
                            assertEquals(originalDocument.head.revisionId, opened.version.revisionId)
                            assertEquals(seeded.snapshot.dimensions.single().measurement,
                                opened.snapshot.dimensions.single().measurement)
                            assertEquals(originalDocument.nodeId, organization.placement(restoredId))
                            assertEquals(1L, db.backupImportHistory().archivedCount())
                            assertTrue(db.photoTrash().all().isEmpty())
                            assertNull(checkpoint.read())
                        }
                        exerciseWideBackupCopyTouch(storage, checkpoint, v6, expectedWithoutTrash = true,
                            expectedRestoreNotice = R.string.backup_restored_without_trash,
                            expectedRepeatRestoreNotice = R.string.backup_target_not_empty,
                            beforeRestore = {
                                assertTrue(imports.list().confirmed.isEmpty())
                                assertFalse(db.backupImportHistory().hasArchived())
                            }) { verifyExactRestoredWork() }
                        assertEquals(archiveDigest, sha256(v6.readBytes()))
                    }

                    withDatabase { db ->
                        val (organization, imports) = organizedImports(db)
                        val store = backupStore(db, imports, copyHistoryFixture = true)
                        val checkpoint = PortableBackupCopyAttempt(dbFile.parentFile!!, ::syncPrivateDirectory)
                        val storage = DocumentStorage(repository(db), imports, organization, store,
                            backupStartup = PortableBackupStartup { store.reconcileZip64CandidatePublication() })
                        exerciseWideBackupCopyTouch(storage, checkpoint, v6, expectedCounts =
                            listOf(1, 1, 0, 1, 1), expectedWithoutTrash = true) {
                            val imported = (imports.list().confirmed.toSet() - existing).single()
                            assertArrayEquals(photoBytes, imports.open(imported).photoBytes)
                            assertEquals(seeded.snapshot.dimensions.single().measurement,
                                imports.open(imported).snapshot.dimensions.single().measurement)
                            assertEquals(original.version, imports.open(existing).version)
                            assertEquals(1, db.backupImportHistory().archivedBindings().size)
                            assertTrue(db.photoTrash().all().isEmpty())
                        }
                        assertNull(checkpoint.read())
                    }
                } finally { check(v6.delete()) }
            } finally { check(native.delete()) }
        }

    @Test
    fun copyConfirmationFromHomeThroughSettingsAndSystemPicker() =
        isolated(allowIsolatedM2Tablet = true, timeoutMs = 90_000) {
            check(InstrumentationRegistry.getArguments().getString("craftplanCopyTouchQa") == "true")
            val existing = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(existing)
            withDatabase { db ->
                val (organization, imports) = organizedImports(db)
                val store = backupStore(db, imports)
                val checkpoint = PortableBackupCopyAttempt(dbFile.parentFile!!, ::syncPrivateDirectory)
                val storage = DocumentStorage(repository(db), imports, organization, store,
                    backupStartup = PortableBackupStartup { store.reconcileZip64CandidatePublication() })
                val archive = store.exportZip64CandidateToPrivateStage()
                try {
                    exerciseWideBackupCopyTouch(storage, checkpoint, archive) {
                        val copied = (imports.list().confirmed.toSet() - existing).single()
                        val saved = imports.open(copied)
                        assertArrayEquals(photoBytes, saved.photoBytes)
                        assertEquals(original.snapshot.dimensions.single().measurement,
                            saved.snapshot.dimensions.single().measurement)
                        assertEquals(original.version, imports.open(existing).version)
                    }
                    assertNull(checkpoint.read())
                    assertEquals(2, imports.list().confirmed.size)
                } finally {
                    check(archive.delete())
                }
            }
        }

    @Test
    fun organizationTreeTrashMigratesAndKeepsNestedMarkersAndOriginalPhoto() =
        isolated(allowIsolatedM2Tablet = true) {
            val photo = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(photo, schemaVersion = 6)
            val rootToken = UUID.randomUUID()
            val nestedToken = UUID.randomUUID()
            lateinit var job: OrganizationNode
            lateinit var nested: OrganizationNode
            lateinit var nestedMarker: OrganizationTrashMarker
            lateinit var jobMarker: OrganizationTrashMarker
            withDatabase { db ->
                val (organization, imports) = organizedImports(db)
                val (_, created) = organization.createJobWithCustomer(
                    UUID.randomUUID().toString(), listOf("Cvičný", "", ""),
                    UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
                job = created
                nested = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                    job.id, "Cvičná složka", "", "")
                val semantic = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                    db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                    { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
                assertTrue(semantic.entries().isEmpty())
                db.useWriterConnection { writer ->
                    writer.usePrepared("PRAGMA user_version") {
                        assertTrue(it.step())
                        assertEquals(DOCUMENT_DATABASE_VERSION.toLong(), it.getLong(0))
                    }
                    writer.usePrepared("PRAGMA foreign_key_check") { assertFalse(it.step()) }
                }
                organization.moveConfirmedPhotos(mapOf(photo to null), nested.id)
                val pending = PhotoId(UUID.randomUUID().toString())
                organization.reserve(pending, nested.id)
                assertTrue(runCatching { semantic.put(job, rootToken, 2) }
                    .exceptionOrNull() is OrganizationTreeTrashConflict)
                assertTrue(semantic.entries().isEmpty())
                RoomDocumentTransactions(db).write { assertEquals(1, db.organization().deletePlacement(pending.name)) }
                db.command("""
                    CREATE TRIGGER reject_qa_tree_trash BEFORE INSERT ON organization_tree_trash
                    BEGIN SELECT RAISE(ABORT, 'qa rejects tree trash'); END
                """.trimIndent())
                assertTrue(generateSequence(runCatching { semantic.put(nested, nestedToken, 1) }.exceptionOrNull()) {
                    it.cause
                }.any { it.message.orEmpty().contains("qa rejects tree trash") })
                assertTrue(semantic.entries().isEmpty())
                assertEquals(nested.id, organization.placement(photo))
                db.command("DROP TRIGGER reject_qa_tree_trash")
                val backup = backupStore(db, imports)
                val archive = backup.exportZip64CandidateToPrivateStage()
                try {
                    nestedMarker = semantic.put(nested, nestedToken, 1)
                    val prepared = backup.prepareZip64CopyCandidate { archive.inputStream() }
                    val copyId = UUID.randomUUID()
                    prepared.use {
                        assertTrue(runCatching { backup.publishZip64CopyCandidate(copyId, it) }
                            .exceptionOrNull() is BackupOrganizationTrashNeedsSupport)
                    }
                    assertNull(backup.findZip64CopyReceipt(copyId))
                    assertEquals(listOf(photo), imports.list().confirmed)
                    assertEquals(nested.id, organization.placement(photo))
                } finally { check(archive.delete()) }
                val lostAck = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                    db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                    { !imports.hasBackupDrafts() }, { throw IOException("qa lost tree trash acknowledgement") })
                assertEquals("qa lost tree trash acknowledgement",
                    runCatching { lostAck.put(job, rootToken, 2) }.exceptionOrNull()?.message)
                jobMarker = semantic.put(job, rootToken, 2)
                assertEquals(jobMarker, semantic.put(job, rootToken, 2))
                assertEquals(setOf(job.id, nested.id), semantic.hiddenNodes())
                assertEquals(nested.id, organization.placement(photo))
                assertTrue(runCatching { semantic.restore(nestedMarker) }
                    .exceptionOrNull() is OrganizationTreeTrashConflict)
                assertTrue(runCatching { backup.exportToPrivateStage() }
                    .exceptionOrNull() is BackupOrganizationTrashNeedsSupport)
                assertTrue(runCatching { backup.exportZip64CandidateToPrivateStage(false) }
                    .exceptionOrNull() is BackupOrganizationTrashNeedsSupport)
                assertFalse(hasPrivateBackupStage())
            }
            withDatabase { db ->
                val (organization, imports) = organizedImports(db)
                val semantic = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                    db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                    { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
                assertEquals(listOf(nestedMarker, jobMarker), semantic.entries())
                assertTrue(runCatching { semantic.restore(jobMarker.copy(token = UUID.randomUUID().toString())) }
                    .exceptionOrNull() is OrganizationTreeTrashConflict)
                semantic.restore(jobMarker)
                assertEquals(listOf(nestedMarker), semantic.entries())
                assertEquals(setOf(nested.id), semantic.hiddenNodes())
                semantic.restore(nestedMarker)
                assertTrue(semantic.entries().isEmpty())
                assertTrue(semantic.hiddenNodes().isEmpty())
                val opened = imports.open(photo)
                assertEquals(original.version, opened.version)
                assertEquals(original.snapshot, opened.snapshot)
                assertArrayEquals(photoBytes, opened.photoBytes)
                assertEquals(nested.id, organization.placement(photo))
                val exported = backupStore(db, imports).exportZip64CandidateToPrivateStage()
                try {
                    assertEquals(nested.id, PortableBackupArchive.readZip64Candidate(exported).documents.single().nodeId)
                } finally { check(exported.delete()) }
            }
        }

    @Test
    fun organizationTreeTrashSelectionAndRestoreFromTheSharedMenu() = touchSharedTrash(confirm = false)

    @Test
    fun isolatedTrashPurgeNeedsExplicitTouchAndKeepsUnselectedBranch() = touchSharedTrash(confirm = true)

    @Test
    fun isolatedTrashPurgeTouchResumesOwnCommittedBatch() = touchSharedTrash(confirm = true, resume = true)

    @Test
    fun isolatedEmptyTrashPreviewsAllAndRequiresExplicitTouch() = touchSharedTrash(confirm = true, emptyAll = true)

    private fun touchSharedTrash(confirm: Boolean, resume: Boolean = false, emptyAll: Boolean = false) =
        isolated(allowIsolatedM2Tablet = true) {
        check(context.wideBackupEnabled())
        val protectedPhoto = PhotoId(UUID.randomUUID().toString())
        seedV2Photo(protectedPhoto)
        withDatabase { db ->
            val tx = RoomDocumentTransactions(db)
            val (organization, imports) = organizedImports(db, guardTreeTrash = true)
            val (customer, first) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                listOf("Cvičný zákazník Koš", "", ""), UUID.randomUUID().toString(), "Cvičná první zakázka", "", "")
            val second = organization.create(UUID.randomUUID().toString(), OrganizationKind.JOB,
                customer.id, "Cvičná druhá zakázka", "", "")
            organization.moveConfirmedPhotos(mapOf(protectedPhoto to null), first.id)
            val tree = OrganizationTreeTrashStore(tx, db.organization(), db.organizationTreeTrash(),
                db.photoCopies(), db.photoTrash(), { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
            val session = OrganizationCopySession(copyStore(db, guardTreeTrash = true), object : OrganizationCopyCheckpoint {
                private var token: UUID? = null
                override fun read(): UUID? = token
                override fun write(id: UUID?) { token = id }
            }) { error("Tree Trash touch QA never copies photos") }
            val editors = TrashEditorAccess()
            var interruptUnlink = resume
            val backup = backupStore(db, imports,
                retirementQa = if (confirm) TrashPhotoRetirementQa.forFixture(context, editors, afterMediaUnlink = {
                    if (interruptUnlink) {
                        interruptUnlink = false
                        throw IOException("qa interrupts dialog cleanup")
                    }
                }) else null)
            val standalone = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null).also { stage ->
                imports.confirm(stage, StoredPhoto.synthetic.copy(id = stage.photoId, mediaId = UUID.randomUUID()))
            }.photoId
            trashStore(db, guardTreeTrash = true).trash(
                mapOf(standalone to PhotoTrashLocation(null)), UUID.randomUUID(), 1)
            val media = listOf(protectedPhoto, standalone).map {
                val catalog = checkNotNull(db.photoImports().find(it.name))
                mediaFile(SnapshotCodec.decode(catalog.metadata).photo)
            }
            val storage = DocumentStorage(repository(db), imports, organization, backup, session,
                trashStore(db, guardTreeTrash = true),
                PortableBackupStartup { backup.reconcileZip64CandidatePublication() }, tree, editors)
            exerciseTreeTrashUserControls(context, storage, customer, first, second, protectedPhoto,
                previewMixed = true, confirmMixed = confirm, resumeMixed = resume, emptyAll = emptyAll)
            if (confirm) {
                assertEquals(if (emptyAll) emptyList() else listOf(second.id), tree.entries().map { it.rootId })
                assertEquals(emptyAll, db.organization().node(second.id) == null)
                assertEquals(customer, db.organization().node(customer.id))
                assertNull(db.organization().node(first.id))
                assertNull(db.documents().head(protectedPhoto.name))
                assertNull(db.documents().head(standalone.name))
                assertTrue(media.all { Files.notExists(it.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) })
                return@withDatabase
            }
            assertNull(db.photoTrash().find(standalone.name))
            assertArrayEquals(photoBytes, mediaFile(checkNotNull(db.photoImports().find(standalone.name)).let {
                SnapshotCodec.decode(it.metadata).photo
            }).readBytes())
            assertEquals(listOf(second.id), tree.entries().map { it.rootId })
            assertEquals(first.id, organization.placement(protectedPhoto))
            val restored = imports.open(protectedPhoto)
            assertEquals("597 mm", restored.snapshot.dimensions.single().measurement?.originalInput)
            assertArrayEquals(photoBytes, restored.photoBytes)
        }
    }

    @Test
    fun manualTrashPreviewIsReadOnlyAndRechecksTheMarkerInRoom() = isolated(allowIsolatedM2Tablet = true) {
        val photo = PhotoId(UUID.randomUUID().toString())
        val original = seedV2Photo(photo)
        withDatabase { db ->
            val tx = RoomDocumentTransactions(db)
            val (organization, imports) = organizedImports(db, guardTreeTrash = true)
            val (_, job) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
            organization.moveConfirmedPhotos(mapOf(photo to null), job.id)
            val tree = OrganizationTreeTrashStore(tx, db.organization(), db.organizationTreeTrash(),
                db.photoCopies(), db.photoTrash(), { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
            val marker = tree.put(job, UUID.randomUUID(), 1)
            val selection = TrashPurgeSelection(emptyList(), listOf(marker))
            val quiet = TrashPurgeProtection(false, false, emptySet(), emptySet(), emptySet())
            val archiveReadingMedia = kotlinx.coroutines.CompletableDeferred<Unit>()
            val allowArchiveToFinish = java.util.concurrent.CountDownLatch(1)
            val preview = backupStore(db, imports, verify = { stored, bytes ->
                archiveReadingMedia.complete(Unit)
                check(allowArchiveToFinish.await(10, java.util.concurrent.TimeUnit.SECONDS))
                previewJpeg(ImportCandidate(stored.id, stored.sha256), bytes, stored).bitmap.recycle()
            })
            kotlinx.coroutines.coroutineScope {
                val exporting = async(Dispatchers.IO) { preview.exportOrganizationTrashCandidateToPrivateStage() }
                try {
                    withTimeout(10_000) { archiveReadingMedia.await() }
                    assertEquals(TrashPurgePreview.Refused(TrashPurgeRefusal.WORKSPACE_BUSY),
                        preview.previewTrashPurgeFromWorkspace(selection, quiet))
                } finally {
                    allowArchiveToFinish.countDown()
                }
                val archive = exporting.await()
                try {
                    val decoded = PortableBackupArchive.readOrganizationTrashCandidate(archive)
                    assertEquals(listOf(marker), decoded.organizationTrash)
                } finally { check(archive.delete()) }
            }
            val result = preview.previewTrashPurgeFromWorkspace(selection, quiet) as TrashPurgePreview.Scope
            assertEquals(listOf(job.id), result.nodes.map { it.id })
            assertEquals(listOf(photo.name), result.documents.map { it.head.documentId })
            assertEquals(listOf(marker), tree.entries())
            assertEquals(job.id, organization.placement(photo))
            assertTrue(imports.list().confirmed.isEmpty())
            assertFalse(hasPrivateBackupStage())
            tree.restore(marker)
            assertEquals(TrashPurgePreview.Refused(TrashPurgeRefusal.STALE_SELECTION),
                preview.previewTrashPurgeFromWorkspace(selection, quiet))
            val opened = imports.open(photo)
            assertEquals(original.snapshot, opened.snapshot)
            assertArrayEquals(photoBytes, opened.photoBytes)
        }
    }

    @Test
    fun isolatedTrashCatalogRetirementRollsBackAndAcknowledgesSameReceiptAfterReopen() =
        isolated(allowIsolatedM2Tablet = true) {
            check(context.wideBackupEnabled())
            val photo = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(photo)
            val operation = UUID.randomUUID()
            lateinit var prepared: PreparedTrashPhotoRetirement
            lateinit var live: PhotoId
            val media = File(backupDirectoryForTest(), original.snapshot.photo.mediaFileName())
            withDatabase { db ->
                val (_, imports) = organizedImports(db, guardTreeTrash = true)
                val staged = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
                live = staged.photoId
                imports.confirm(staged, StoredPhoto.synthetic.copy(id = live, mediaId = UUID.randomUUID()))
                val editors = TrashEditorAccess()
                val qa = TrashPhotoRetirementQa.forFixture(context, editors,
                    afterDurableCommit = { throw IOException("qa lost retirement acknowledgement") })
                val store = backupStore(db, imports, retirementQa = qa)
                val trash = trashStore(db, guardTreeTrash = true)
                trash.trash(mapOf(photo to PhotoTrashLocation(null)), UUID.randomUUID(), 1)
                val marker = checkNotNull(db.photoTrash().find(photo.name))
                val old = store.prepareQaTrashPhotoRetirement(marker, UUID.randomUUID())
                editors.openEditor().use {
                    assertTrue(runCatching { store.commitQaTrashPhotoRetirement(old) }
                        .exceptionOrNull() is TrashPhotoRetirementConflict)
                }
                trash.restore(listOf(marker))
                assertTrue(runCatching { store.commitQaTrashPhotoRetirement(old) }
                    .exceptionOrNull() is TrashPhotoRetirementConflict)
                assertEquals(original.snapshot, imports.open(photo).snapshot)
                assertNull(db.trashPhotoRetirement().receipt(old.operationId.toString()))

                trash.trash(mapOf(photo to PhotoTrashLocation(null)), UUID.randomUUID(), 2)
                val fresh = checkNotNull(db.photoTrash().find(photo.name))
                prepared = store.prepareQaTrashPhotoRetirement(fresh, operation)
                db.command("""
                    CREATE TRIGGER reject_trash_retirement_receipt BEFORE INSERT ON trash_photo_retirement
                    BEGIN SELECT RAISE(ABORT, 'qa rejects retirement receipt'); END
                """.trimIndent())
                assertTrue(generateSequence(runCatching { store.commitQaTrashPhotoRetirement(prepared) }
                    .exceptionOrNull()) { it.cause }.any { it.message.orEmpty().contains("qa rejects retirement receipt") })
                assertEquals(fresh, db.photoTrash().find(photo.name))
                assertEquals(1L, db.documents().revisionCount(photo.name))
                assertTrue(db.photoImports().exists(photo.name))
                assertNull(db.trashPhotoRetirement().receipt(operation.toString()))
                assertArrayEquals(photoBytes, media.readBytes())
                db.command("DROP TRIGGER reject_trash_retirement_receipt")
                assertEquals("qa lost retirement acknowledgement",
                    runCatching { store.commitQaTrashPhotoRetirement(prepared) }.exceptionOrNull()?.message)
            }
            withDatabase { db ->
                val (_, imports) = organizedImports(db, guardTreeTrash = true)
                val store = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                val receipt = store.commitQaTrashPhotoRetirement(prepared)
                assertEquals(operation.toString(), receipt.operationId)
                assertEquals(photo.name, receipt.documentId)
                assertEquals(receipt, db.trashPhotoRetirement().receipt(operation.toString()))
                assertNull(db.photoTrash().find(photo.name))
                assertNull(db.documents().head(photo.name))
                assertEquals(0L, db.documents().revisionCount(photo.name))
                assertFalse(db.photoImports().exists(photo.name))
                assertArrayEquals(photoBytes, media.readBytes())
                assertArrayEquals(photoBytes, imports.open(live).photoBytes)
                assertTrue(runCatching { store.commitQaTrashPhotoRetirement(
                    prepared.copy(selected = prepared.selected.copy(token = UUID.randomUUID().toString())))
                }.exceptionOrNull() is TrashPhotoRetirementConflict)
                assertTrue(runCatching { store.commitQaTrashPhotoRetirement(prepared.copy(scopeSha256 = "0".repeat(64))) }
                    .exceptionOrNull() is TrashPhotoRetirementConflict)
                assertTrue(runCatching { store.commitQaTrashPhotoRetirement(prepared.copy(workspaceId = UUID.randomUUID().toString())) }
                    .exceptionOrNull() is TrashPhotoRetirementConflict)
            }
        }

    @Test
    fun isolatedMixedTrashRetirementIsAtomicAcrossRollbackAndReopen() =
        isolated(allowIsolatedM2Tablet = true) {
            val childPhoto = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(childPhoto, schemaVersion = 10)
            lateinit var standalone: PhotoId
            lateinit var separatelyTrashed: PhotoId
            lateinit var live: PhotoId
            lateinit var job: OrganizationNode
            lateinit var folder: OrganizationNode
            lateinit var activeJob: OrganizationNode
            lateinit var branch: OrganizationTrashMarker
            lateinit var independentMarker: PhotoTrashEntry
            lateinit var prepared: PreparedTrashGroupRetirement
            lateinit var files: Map<PhotoId, File>
            val operation = UUID.randomUUID()
            withDatabase { db ->
                val (organization, imports) = organizedImports(db, guardTreeTrash = true)
                val tree = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                    db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                    { !imports.hasBackupDrafts() }, { syncPrivateDirectory(backupDirectoryForTest()) })
                val (customer, first) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                    listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
                job = first
                folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                    job.id, "Cvičná složka", "", "")
                activeJob = organization.create(UUID.randomUUID().toString(), OrganizationKind.JOB,
                    customer.id, "Ponechat", "", "")
                organization.moveConfirmedPhotos(mapOf(childPhoto to null), folder.id)
                suspend fun photo(node: String?): PhotoId {
                    val stage = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, node)
                    imports.confirm(stage, StoredPhoto.synthetic.copy(id = stage.photoId, mediaId = UUID.randomUUID()))
                    return stage.photoId
                }
                standalone = photo(null)
                separatelyTrashed = photo(folder.id)
                live = photo(activeJob.id)
                files = listOf(childPhoto, standalone, separatelyTrashed, live).associateWith { id ->
                    val catalog = checkNotNull(db.photoImports().find(id.name))
                    mediaFile(SnapshotCodec.decode(catalog.metadata).photo)
                }
                val trash = trashStore(db, guardTreeTrash = true)
                trash.trash(mapOf(separatelyTrashed to PhotoTrashLocation(folder.id)), UUID.randomUUID(), 1)
                independentMarker = checkNotNull(db.photoTrash().find(separatelyTrashed.name))
                trash.trash(mapOf(standalone to PhotoTrashLocation(null)), UUID.randomUUID(), 2)
                val selected = checkNotNull(db.photoTrash().find(standalone.name))
                branch = tree.put(job, UUID.randomUUID(), 3)
                val selection = TrashPurgeSelection(listOf(selected), listOf(branch))
                val editors = TrashEditorAccess()
                val store = backupStore(db, imports, retirementQa = TrashPhotoRetirementQa.forFixture(context,
                    editors, afterDurableCommit = { throw IOException("qa lost group acknowledgement") }))
                val stale = store.prepareQaTrashGroupRetirement(selection, UUID.randomUUID())
                tree.restore(branch)
                assertTrue(runCatching { store.commitQaTrashGroupRetirement(stale) }
                    .exceptionOrNull() is TrashPhotoRetirementConflict)
                assertEquals(original.snapshot, imports.open(childPhoto).snapshot)
                assertNull(db.trashPhotoRetirement().groupReceipt(stale.operationId.toString()))
                branch = tree.put(job, UUID.randomUUID(), 4)
                val current = selection.copy(branches = listOf(branch))
                val originalPreview = store.prepareTrashPurgeConfirmation(current,
                    TrashPurgeProtection(false, false, emptySet(), emptySet(), emptySet()))
                    as TrashPurgeConfirmationPreview.Ready
                val withoutStandalone = current.copy(photos = emptyList())
                assertTrue(runCatching {
                    store.prepareQaTrashGroupRetirement(withoutStandalone, UUID.randomUUID(), originalPreview.confirmation)
                }.exceptionOrNull() is TrashPhotoRetirementConflict)
                prepared = store.prepareQaTrashGroupRetirement(current, operation, originalPreview.confirmation)
                val differentPreview = store.prepareTrashPurgeConfirmation(withoutStandalone,
                    TrashPurgeProtection(false, false, emptySet(), emptySet(), emptySet()))
                    as TrashPurgeConfirmationPreview.Ready
                assertTrue(runCatching { store.commitQaTrashGroupRetirement(prepared, differentPreview.confirmation) }
                    .exceptionOrNull() is TrashPhotoRetirementConflict)
                assertEquals(branch, db.organizationTreeTrash().marker(job.id))
                editors.openEditor().use {
                    assertTrue(runCatching { store.commitQaTrashGroupRetirement(prepared) }
                        .exceptionOrNull() is TrashPhotoRetirementConflict)
                }
                db.command("""
                    CREATE TRIGGER reject_trash_group BEFORE INSERT ON trash_group_retirement
                    BEGIN SELECT RAISE(ABORT, 'qa rejects group receipt'); END
                """.trimIndent())
                assertTrue(generateSequence(runCatching { store.commitQaTrashGroupRetirement(prepared) }
                    .exceptionOrNull()) { it.cause }.any { it.message.orEmpty().contains("qa rejects group receipt") })
                assertEquals(branch, db.organizationTreeTrash().marker(job.id))
                assertEquals(folder, db.organization().node(folder.id))
                assertEquals(folder.id, db.organization().placement(childPhoto.name))
                assertEquals(selected, db.photoTrash().find(standalone.name))
                assertTrue(db.photoImports().exists(childPhoto.name))
                assertEquals(1L, db.documents().revisionCount(childPhoto.name))
                assertTrue(db.trashPhotoRetirement().groupPhotos(operation.toString()).isEmpty())
                assertTrue(db.trashPhotoRetirement().groupNodes(operation.toString()).isEmpty())
                files.values.forEach { assertArrayEquals(photoBytes, it.readBytes()) }
                db.command("DROP TRIGGER reject_trash_group")
                assertEquals("qa lost group acknowledgement",
                    runCatching { store.commitQaTrashGroupRetirement(prepared) }.exceptionOrNull()?.message)
            }
            withDatabase { db ->
                val (organization, imports) = organizedImports(db, guardTreeTrash = true)
                val store = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                val receipt = store.commitQaTrashGroupRetirement(prepared)
                assertEquals(receipt, db.trashPhotoRetirement().groupReceipt(operation.toString()))
                assertEquals(2, receipt.nodeCount)
                assertEquals(2, receipt.photoCount)
                assertNull(db.organizationTreeTrash().marker(job.id))
                assertNull(db.organization().node(job.id))
                assertNull(db.organization().node(folder.id))
                val proofs = db.trashPhotoRetirement().groupPhotos(operation.toString())
                assertEquals(setOf(childPhoto.name, standalone.name), proofs.map { it.documentId }.toSet())
                for (id in listOf(childPhoto, standalone)) {
                    assertNull(db.documents().head(id.name))
                    assertEquals(0L, db.documents().revisionCount(id.name))
                    assertFalse(db.photoImports().exists(id.name))
                    assertNull(db.photoTrash().find(id.name))
                    assertNull(db.organization().placement(id.name))
                    val proof = proofs.single { it.documentId == id.name }
                    assertEquals(files.getValue(id).name, proof.cleanupName)
                    assertEquals(TRASH_MEDIA_BATCH_DEFERRED, proof.cleanupPhase)
                }
                assertEquals(independentMarker, db.photoTrash().find(separatelyTrashed.name))
                assertEquals(activeJob.id, organization.placement(live))
                assertArrayEquals(photoBytes, imports.open(live).photoBytes)
                assertTrue(runCatching {
                    organization.create(folder.id, OrganizationKind.FOLDER, activeJob.id, "Nepoužít znovu", "", "")
                }.exceptionOrNull() is OrganizationTreeTrashConflict)
                assertTrue(runCatching {
                    store.commitQaTrashGroupRetirement(prepared.copy(selected = prepared.selected.copy(photos = emptyList())))
                }.exceptionOrNull() is TrashPhotoRetirementConflict)
                trashStore(db, guardTreeTrash = true).restore(listOf(independentMarker))
                assertTrue(checkNotNull(db.photoTrash().find(separatelyTrashed.name)).restoredToRecovery)
                files.values.forEach { assertArrayEquals(photoBytes, it.readBytes()) }
            }
        }

    @Test
    fun isolatedEmptyFolderRetirementHasDurableProofWithoutPhotoRows() =
        isolated(allowIsolatedM2Tablet = true) {
            withDatabase { db ->
                val (organization, imports) = organizedImports(db, guardTreeTrash = true)
                val (_, job) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                    listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
                val folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                    job.id, "Prázdná", "", "")
                val tree = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                    db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                    { !imports.hasBackupDrafts() }, { syncPrivateDirectory(backupDirectoryForTest()) })
                val marker = tree.put(folder, UUID.randomUUID(), 1)
                val store = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                val prepared = store.prepareQaTrashGroupRetirement(
                    TrashPurgeSelection(emptyList(), listOf(marker)), UUID.randomUUID())
                val first = store.commitQaTrashGroupRetirement(prepared)
                assertEquals(0, first.photoCount)
                assertEquals(1, first.nodeCount)
                assertEquals(first, store.commitQaTrashGroupRetirement(prepared))
                assertEquals(listOf(TrashNodeRetirement(folder.id, first.operationId)),
                    db.trashPhotoRetirement().groupNodes(first.operationId))
                assertEquals(job, db.organization().node(job.id))
                assertNull(db.organization().node(folder.id))
                // Same count and a valid-looking replacement ID are not proof.
                db.command("UPDATE trash_node_retirement SET nodeId = '${UUID.randomUUID()}'")
                assertTrue(runCatching { store.commitQaTrashGroupRetirement(prepared) }
                    .exceptionOrNull() is TrashPhotoRetirementConflict)
            }
        }

    @Test
    fun isolatedTrashScopeIgnoresLongUnrelatedHistoryWithoutChangingZipLimit() =
        isolated(allowIsolatedM2Tablet = true) {
            val selected = PhotoId(UUID.randomUUID().toString())
            seedV2Photo(selected)
            withDatabase { db ->
                val (_, imports) = organizedImports(db, guardTreeTrash = true)
                val stage = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
                val live = stage.photoId
                val livePhoto = StoredPhoto.synthetic.copy(id = live, mediaId = UUID.randomUUID())
                val original = imports.confirm(stage, livePhoto)
                val head = checkNotNull(db.documents().head(live.name))
                val first = checkNotNull(head.revisionId)
                val generation = head.storageGeneration
                // Synthetic revisions of the unrelated confirmed photo, no extra JPEG bytes.
                db.command("""
                    WITH RECURSIVE series(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM series WHERE i < $MAX_BACKUP_REVISIONS)
                    INSERT INTO document_revision (revisionId, documentId, storageGeneration, previousRevisionId,
                        saveOperationId, editGeneration, snapshotDigest, snapshot)
                    SELECT printf('a7100000-0000-4000-8000-%012x',series.i),
                        original.documentId, original.storageGeneration,
                        CASE WHEN series.i=1 THEN '$first' ELSE printf('a7100000-0000-4000-8000-%012x',series.i-1) END,
                        printf('a7200000-0000-4000-8000-%012x',series.i),
                        series.i+1, original.snapshotDigest, original.snapshot
                    FROM series CROSS JOIN document_revision AS original WHERE original.revisionId='$first'
                """.trimIndent())
                val tip = "a7100000-0000-4000-8000-" + MAX_BACKUP_REVISIONS.toString(16).padStart(12, '0')
                val parent = "a7100000-0000-4000-8000-" + (MAX_BACKUP_REVISIONS - 1).toString(16).padStart(12, '0')
                db.command("UPDATE document_head SET revisionId='$tip', previousRevisionId='$parent' " +
                    "WHERE documentId='${live.name}' AND storageGeneration='$generation'")
                assertEquals(MAX_BACKUP_REVISIONS + 1L, db.documents().revisionCount(live.name))
                trashStore(db, guardTreeTrash = true).trash(
                    mapOf(selected to PhotoTrashLocation(null)), UUID.randomUUID(), 1)
                val marker = checkNotNull(db.photoTrash().find(selected.name))
                val selection = TrashPurgeSelection(listOf(marker), emptyList())
                val store = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                assertTrue(runCatching { store.exportOrganizationTrashCandidateToPrivateStage() }
                    .exceptionOrNull() is InvalidPortableBackup)
                assertFalse(hasPrivateBackupStage())
                val preview = store.prepareTrashPurgeConfirmation(selection,
                    TrashPurgeProtection(false, false, emptySet(), emptySet(), emptySet()))
                    as TrashPurgeConfirmationPreview.Ready
                assertEquals(listOf(selected.name), preview.confirmation.details().affectedPhotos.map { it.id })
                val prepared = store.prepareQaTrashGroupRetirement(selection, UUID.randomUUID(), preview.confirmation)
                val receipt = store.commitQaTrashGroupRetirement(prepared, preview.confirmation)
                assertEquals(receipt, store.cleanupQaRetiredTrashGroup(prepared))
                assertNull(db.documents().head(selected.name))
                assertEquals(MAX_BACKUP_REVISIONS + 1L, db.documents().revisionCount(live.name))
                assertEquals(tip, db.documents().head(live.name)?.revisionId)
                val after = imports.open(live)
                assertEquals(original.snapshot, after.snapshot)
                assertArrayEquals(photoBytes, after.photoBytes)
            }
        }

    @Test
    fun isolatedTrashGroupCleanupRefusesMissingOrReplacedMemberBeforeAnyUnlink() =
        isolated(allowIsolatedM2Tablet = true) {
            val first = PhotoId(UUID.randomUUID().toString())
            val stored = seedV2Photo(first).snapshot.photo
            withDatabase { db ->
                val (_, imports) = organizedImports(db, guardTreeTrash = true)
                val stage = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
                val second = StoredPhoto.synthetic.copy(id = stage.photoId, mediaId = UUID.randomUUID())
                imports.confirm(stage, second)
                val trash = trashStore(db, guardTreeTrash = true)
                trash.trash(mapOf(first to PhotoTrashLocation(null), second.id to PhotoTrashLocation(null)),
                    UUID.randomUUID(), 1)
                val selected = TrashPurgeSelection(db.photoTrash().all(), emptyList())
                val editors = TrashEditorAccess()
                val store = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, editors))
                val prepared = store.prepareQaTrashGroupRetirement(selected, UUID.randomUUID())
                val committed = store.commitQaTrashGroupRetirement(prepared)
                val originals = listOf(mediaFile(stored), mediaFile(second)).sortedBy { it.name }
                val untrusted = originals.last()
                val saved = File(backupDirectoryForTest(), "original-for-replacement-test")
                Files.move(untrusted.toPath(), saved.toPath())
                assertEquals(listOf(TrashFileProgress.WAITING, TrashFileProgress.UNVERIFIED),
                    store.readQaPendingTrashProgress().single().files)
                assertTrue(runCatching { store.cleanupQaRetiredTrashGroup(prepared) }
                    .exceptionOrNull() is TrashPhotoRetirementConflict)
                assertArrayEquals(photoBytes, originals.first().readBytes())
                untrusted.writeBytes(photoBytes)
                assertEquals(listOf(TrashFileProgress.WAITING, TrashFileProgress.UNVERIFIED),
                    store.readQaPendingTrashProgress().single().files)
                assertTrue(runCatching { store.cleanupQaRetiredTrashGroup(prepared) }
                    .exceptionOrNull() is TrashPhotoRetirementConflict)
                assertEquals(listOf(TRASH_MEDIA_BATCH_DEFERRED, TRASH_MEDIA_BATCH_DEFERRED),
                    db.trashPhotoRetirement().groupPhotos(prepared.operationId.toString()).map { it.cleanupPhase })
                originals.forEach { assertArrayEquals(photoBytes, it.readBytes()) }
                check(untrusted.delete())
                Files.move(saved.toPath(), untrusted.toPath())
                editors.openEditor().use {
                    assertTrue(runCatching { store.cleanupQaRetiredTrashGroup(prepared) }
                        .exceptionOrNull() is TrashPhotoRetirementConflict)
                }
                assertEquals(committed, store.cleanupQaRetiredTrashGroup(prepared))
                assertEquals(committed, store.commitQaTrashGroupRetirement(prepared))
                assertEquals(committed, store.cleanupQaRetiredTrashGroup(prepared))
                assertTrue(originals.none { it.exists() })
                assertEquals(listOf(TRASH_MEDIA_COMPLETE, TRASH_MEDIA_COMPLETE),
                    db.trashPhotoRetirement().groupPhotos(prepared.operationId.toString()).map { it.cleanupPhase })
            }
        }

    @Test
    fun isolatedRetiredIdentityBlocksEditorImportCopyAndBackupWithoutTouchingMedia() =
        isolated(allowIsolatedM2Tablet = true) {
            val live = PhotoId(UUID.randomUUID().toString())
            val saved = seedV2Photo(live)
            withDatabase { db ->
                val (organization, imports) = organizedImports(db, guardTreeTrash = true)
                val (_, destination) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                    listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičný cíl", "", "")
                val head = checkNotNull(db.documents().head(live.name))
                val source = BackupDocument(head, null, listOf(checkNotNull(db.documents().revision(saved.targetId))))
                val plan = planOrganizationPhotoCopy(listOf(source), destination)
                val original = plan.photos.single().targetPhoto
                val directory = backupDirectoryForTest()
                val staging = ImportStaging(directory, ::syncPrivateDirectory) { stage, final ->
                    Os.rename(stage.path, final.path)
                }
                val received = staging.receive(photoBytes.inputStream(), original.id)
                imports.confirm(received, original)
                val media = mediaFile(original)
                val backup = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                val previousArchive = backup.exportToPrivateStage()
                try {
                    trashStore(db, guardTreeTrash = true).trash(
                        mapOf(original.id to PhotoTrashLocation(null)), UUID.randomUUID(), 1)
                    val selected = checkNotNull(db.photoTrash().find(original.id.name))
                    val request = backup.prepareQaTrashPhotoRetirement(selected, UUID.randomUUID())
                    val retirement = backup.commitQaTrashPhotoRetirement(request)
                    val sameMedia = original.copy(id = PhotoId(UUID.randomUUID().toString()))
                    val sameDocument = original.copy(mediaId = UUID.randomUUID())
                    for (collision in listOf(sameMedia, sameDocument)) {
                        val repository = DocumentRepository(RoomDocumentTransactions(db),
                            PrivatePhotoStore(directory, ::syncPrivateDirectory, photo = collision) {
                                error("Retired identity must not read an import source")
                            }) { syncPrivateDirectory(directory) }
                        assertTrue(runCatching { repository.open() }.exceptionOrNull() is DocumentConflict)
                        assertTrue(runCatching {
                            imports.confirm(ImportCandidate(collision.id, collision.sha256), collision)
                        }.exceptionOrNull() is DocumentConflict)
                        assertTrue(runCatching {
                            imports.confirmReduced(ImportCandidate(collision.id, collision.sha256), collision,
                                PhotoQuality.MEDIUM) { _, _ -> error("Retired photo must not start encoding") }
                        }.exceptionOrNull() is DocumentConflict)
                        assertNull(db.documents().head(collision.id.name))
                        assertFalse(db.photoImports().exists(collision.id.name))
                    }

                    assertTrue(runCatching { previousArchive.inputStream().use { backup.restoreClean(it) } }
                        .exceptionOrNull() is BackupTargetNotEmpty)
                    val dangling = PortableBackupRestoreJournal(directory, ::syncPrivateDirectory,
                        PortableBackupRestoreJournal.Mode.COPY)
                    val uncertain = PortableBackupRestoreJournal.Attempt(UUID.randomUUID(), listOf(retirement.mediaProof()))
                    dangling.reserve(uncertain)
                    try {
                        assertTrue(runCatching { backup.reconcileZip64CandidatePublication() }.isFailure)
                        assertEquals(uncertain, dangling.read())
                        assertArrayEquals(photoBytes, media.readBytes())
                    } finally {
                        dangling.finish(uncertain)
                    }

                    var mediaWrites = 0
                    var fileDiscards = 0
                    val copying = copyStore(db, beforeMedia = { mediaWrites++ }, afterDiscard = { fileDiscards++ },
                        guardTreeTrash = true)
                    assertTrue(runCatching { copying.reserve(plan.intent) }.exceptionOrNull() is PhotoCopyConflict)
                    assertFalse(db.photoCopies().hasPending())
                    // Model an old queued reservation which predates the new preflight.
                    RoomDocumentTransactions(db).write {
                        db.photoCopies().reserve(PhotoCopyOperationRow(plan.intent.operationId.toString(),
                            OrganizationPhotoCopyIntentCodec.encode(plan.intent), null))
                    }
                    assertTrue(runCatching { copying.resume(plan.intent.operationId) }.exceptionOrNull() is PhotoCopyConflict)
                    assertEquals(PhotoCopyCancellation.CANCELLED, copying.cancel(plan.intent.operationId))
                    assertFalse(db.photoCopies().hasPending())
                    assertEquals(0, mediaWrites)
                    assertEquals(0, fileDiscards)
                    assertArrayEquals(photoBytes, media.readBytes())
                    assertEquals(retirement, db.trashPhotoRetirement().receipt(retirement.operationId))
                    assertEquals(saved.snapshot, imports.open(live).snapshot)
                    assertArrayEquals(photoBytes, imports.open(live).photoBytes)
                } finally {
                    check(previousArchive.delete())
                }
            }
        }

    @Test
    fun isolatedRetirementAloneKeepsCleanRestoreAwayFromOldCanonicalFile() =
        isolated(allowIsolatedM2Tablet = true) {
            val id = PhotoId(UUID.randomUUID().toString())
            val stored = seedV2Photo(id).snapshot.photo
            val media = mediaFile(stored)
            withDatabase { db ->
                val (_, imports) = organizedImports(db, guardTreeTrash = true)
                val backup = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                val previous = backup.exportToPrivateStage()
                try {
                    trashStore(db, guardTreeTrash = true).trash(
                        mapOf(id to PhotoTrashLocation(null)), UUID.randomUUID(), 1)
                    val prepared = backup.prepareQaTrashPhotoRetirement(
                        checkNotNull(db.photoTrash().find(id.name)), UUID.randomUUID())
                    val retirement = backup.commitQaTrashPhotoRetirement(prepared)
                    assertTrue(db.documents().confirmedPhotoIds().isEmpty())
                    assertTrue(db.organization().nodes().isEmpty())
                    assertTrue(db.photoTrash().all().isEmpty())
                    assertFalse(db.photoCopies().hasPending())
                    assertTrue(db.backupCatalog().hasNonSyntheticWork())
                    assertTrue(runCatching { previous.inputStream().use { backup.restoreClean(it) } }
                        .exceptionOrNull() is BackupTargetNotEmpty)
                    assertEquals(retirement, db.trashPhotoRetirement().receipt(retirement.operationId))
                    assertArrayEquals(photoBytes, media.readBytes())
                } finally {
                    check(previous.delete())
                }
            }
        }

    @Test
    fun isolatedTrashMediaCleanupRejectsReplacementAndResumesAfterUnlink() =
        isolated(allowIsolatedM2Tablet = true) {
            val photo = PhotoId(UUID.randomUUID().toString())
            val stored = seedV2Photo(photo).snapshot.photo
            val media = mediaFile(stored)
            val displaced = File(media.parentFile, "qa-original-held")
            lateinit var prepared: PreparedTrashPhotoRetirement
            lateinit var live: PhotoId
            withDatabase { db ->
                val (_, imports) = organizedImports(db, guardTreeTrash = true)
                val staged = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
                live = staged.photoId
                imports.confirm(staged, StoredPhoto.synthetic.copy(id = live, mediaId = UUID.randomUUID()))
                val editors = TrashEditorAccess()
                val qa = TrashPhotoRetirementQa.forFixture(context, editors,
                    afterMediaUnlink = { throw IOException("qa interrupted after unlink") })
                val store = backupStore(db, imports, retirementQa = qa)
                val trash = trashStore(db, guardTreeTrash = true)
                trash.trash(mapOf(photo to PhotoTrashLocation(null)), UUID.randomUUID(), 1)
                prepared = store.prepareQaTrashPhotoRetirement(checkNotNull(db.photoTrash().find(photo.name)), UUID.randomUUID())
                assertTrue(runCatching { store.cleanupQaRetiredTrashPhoto(prepared) }.isFailure)
                val otherDir = Files.createTempDirectory(backupDirectoryForTest().parentFile!!.toPath(),
                    "storage-qa-crossed-").toFile()
                try {
                    val other = openDocumentDatabase(context, File(otherDir, "documents.db"))
                    try {
                        val crossed = backupStore(other, imports, retirementQa = qa)
                        assertTrue(runCatching {
                            crossed.prepareQaTrashPhotoRetirement(prepared.selected, UUID.randomUUID())
                        }.exceptionOrNull() is TrashPhotoRetirementConflict)
                        assertNull(other.trashPhotoRetirement().workspace())
                    } finally {
                        other.close()
                    }
                } finally {
                    check(otherDir.deleteRecursively())
                }
                val receipt = store.commitQaTrashPhotoRetirement(prepared)
                assertEquals(TRASH_MEDIA_PENDING, receipt.cleanupPhase)
                assertArrayEquals(photoBytes, media.readBytes())
                db.command("""
                    UPDATE trash_photo_retirement SET cleanupPhase = NULL WHERE operationId = '${receipt.operationId}'
                """.trimIndent())
                assertTrue(runCatching { store.cleanupQaRetiredTrashPhoto(prepared) }.isFailure)
                db.command("""
                    UPDATE trash_photo_retirement SET cleanupPhase = 0 WHERE operationId = '${receipt.operationId}'
                """.trimIndent())
                editors.openEditor().use {
                    assertTrue(runCatching { store.cleanupQaRetiredTrashPhoto(prepared) }.isFailure)
                }
                val hardLinkAvailable = try {
                    Files.createLink(displaced.toPath(), media.toPath())
                    true
                } catch (_: java.nio.file.AccessDeniedException) {
                    check(Files.notExists(displaced.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    println("CRAFTPLAN_QA_HARDLINK_NOT_RUN_ANDROID_ACCESS_DENIED")
                    false
                }
                if (hardLinkAvailable) {
                    try {
                        assertTrue(runCatching { store.cleanupQaRetiredTrashPhoto(prepared) }.isFailure)
                        assertArrayEquals(photoBytes, media.readBytes())
                    } finally {
                        Files.delete(displaced.toPath())
                    }
                }
                Files.move(media.toPath(), displaced.toPath())
                try {
                    assertTrue(runCatching { store.cleanupQaRetiredTrashPhoto(prepared) }.isFailure)
                    val symbolicLinkAvailable = try {
                        Files.createSymbolicLink(media.toPath(), displaced.toPath())
                        true
                    } catch (_: java.nio.file.AccessDeniedException) {
                        check(Files.notExists(media.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        println("CRAFTPLAN_QA_SYMLINK_NOT_RUN_ANDROID_ACCESS_DENIED")
                        false
                    }
                    if (symbolicLinkAvailable) {
                        assertTrue(runCatching { store.cleanupQaRetiredTrashPhoto(prepared) }.isFailure)
                        assertTrue(Files.isSymbolicLink(media.toPath()))
                        Files.delete(media.toPath())
                    }
                    media.writeBytes(photoBytes)
                    assertTrue(runCatching { store.cleanupQaRetiredTrashPhoto(prepared) }.isFailure)
                    assertArrayEquals(photoBytes, media.readBytes())
                    assertArrayEquals(photoBytes, displaced.readBytes())
                    Files.delete(media.toPath())
                } finally {
                    if (Files.notExists(media.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        Files.move(displaced.toPath(), media.toPath())
                    }
                }
                assertEquals(TRASH_MEDIA_PENDING, db.trashPhotoRetirement().receipt(receipt.operationId)?.cleanupPhase)
                assertEquals("qa interrupted after unlink",
                    runCatching { store.cleanupQaRetiredTrashPhoto(prepared) }.exceptionOrNull()?.message)
                assertFalse(media.exists())
                assertEquals(TRASH_MEDIA_ARMED, db.trashPhotoRetirement().receipt(receipt.operationId)?.cleanupPhase)
                assertArrayEquals(photoBytes, imports.open(live).photoBytes)
            }
            withDatabase { db ->
                val (_, imports) = organizedImports(db, guardTreeTrash = true)
                val store = backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                assertTrue(runCatching {
                    store.cleanupQaRetiredTrashPhoto(prepared.copy(workspaceId = UUID.randomUUID().toString()))
                }.isFailure)
                val complete = store.cleanupQaRetiredTrashPhoto(prepared)
                assertEquals(TRASH_MEDIA_COMPLETE, complete.cleanupPhase)
                assertEquals(complete, store.cleanupQaRetiredTrashPhoto(prepared))
                assertFalse(media.exists())
                media.writeBytes(photoBytes)
                assertTrue(runCatching { store.cleanupQaRetiredTrashPhoto(prepared) }.isFailure)
                assertArrayEquals(photoBytes, media.readBytes())
                assertArrayEquals(photoBytes, imports.open(live).photoBytes)
            }
        }

    @Test
    fun organizationTreeTrashSiblingSelectionIsAtomicAndProjectsOneGraph() = isolated(allowIsolatedM2Tablet = true) {
        withDatabase { db ->
            val tx = RoomDocumentTransactions(db)
            val (organization, imports) = organizedImports(db, guardTreeTrash = true)
            val (customer, first) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "První", "", "")
            val second = organization.create(UUID.randomUUID().toString(), OrganizationKind.JOB,
                customer.id, "Druhá", "", "")
            val folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                first.id, "Podsložka", "", "")
            val allocator = { UUID.randomUUID() }
            val chosen = listOf(first to allocator(), second to allocator())
            val tree = OrganizationTreeTrashStore(tx, db.organization(), db.organizationTreeTrash(),
                db.photoCopies(), db.photoTrash(), { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
            val priorMarker = tree.put(folder, allocator(), 1)
            assertTrue(runCatching { tree.putSiblings(listOf(first to allocator(), folder to allocator()), 2) }
                .exceptionOrNull() is OrganizationTreeTrashConflict)
            db.command("""
                CREATE TRIGGER reject_second_selected_branch BEFORE INSERT ON organization_tree_trash
                WHEN NEW.rootId = '${second.id}'
                BEGIN SELECT RAISE(ABORT, 'qa rejects second selected branch'); END
            """.trimIndent())
            assertTrue(generateSequence(runCatching { tree.putSiblings(chosen, 2) }.exceptionOrNull()) { it.cause }
                .any { it.message.orEmpty().contains("qa rejects second selected branch") })
            assertEquals(listOf(priorMarker), tree.entries())
            assertEquals(setOf(customer, first, second), tree.snapshot().active.toSet())
            db.command("DROP TRIGGER reject_second_selected_branch")
            val lost = OrganizationTreeTrashStore(tx, db.organization(), db.organizationTreeTrash(),
                db.photoCopies(), db.photoTrash(), { !imports.hasBackupDrafts() }, { throw IOException("qa lost batch acknowledgement") })
            assertEquals("qa lost batch acknowledgement",
                runCatching { lost.putSiblings(chosen, 2) }.exceptionOrNull()?.message)
            val confirmed = tree.putSiblings(chosen, 2)
            assertEquals(listOf(customer), tree.snapshot().active)
            val nested = tree.snapshot().trash.single { it.marker == priorMarker }
            assertEquals(listOf(customer, first), nested.originalParents)
            assertFalse(nested.canRestoreHere)
            assertTrue(tree.snapshot().trash.filter { it.marker in confirmed }.all { it.canRestoreHere })
            tree.restore(confirmed.first())
            assertTrue(tree.snapshot().trash.single { it.marker == priorMarker }.canRestoreHere)
        }
    }

    @Test
    fun organizationTreeTrashRestoreKeepsExactReceiptAcrossRestart() = isolated(allowIsolatedM2Tablet = true) {
        val marker = withDatabase { db ->
            val tx = RoomDocumentTransactions(db)
            val (organization, imports) = organizedImports(db, guardTreeTrash = true)
            val (_, job) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
            val tree = OrganizationTreeTrashStore(tx, db.organization(), db.organizationTreeTrash(),
                db.photoCopies(), db.photoTrash(), { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
            val row = tree.put(job, UUID.randomUUID(), 1)
            db.command("""
                CREATE TRIGGER reject_qa_tree_restore BEFORE INSERT ON organization_tree_trash_restore_receipt
                BEGIN SELECT RAISE(ABORT, 'qa rejects restore receipt'); END
            """.trimIndent())
            assertTrue(runCatching { tree.restore(row) }.isFailure)
            assertEquals(row, tx.read { db.organizationTreeTrash().marker(job.id) })
            assertNull(tx.read { db.organizationTreeTrash().restored(row.token) })
            db.command("DROP TRIGGER reject_qa_tree_restore")
            val lost = OrganizationTreeTrashStore(tx, db.organization(), db.organizationTreeTrash(),
                db.photoCopies(), db.photoTrash(), { !imports.hasBackupDrafts() }, { throw IOException("qa lost restore acknowledgement") })
            assertEquals("qa lost restore acknowledgement", runCatching { lost.restore(row) }.exceptionOrNull()?.message)
            assertNull(tx.read { db.organizationTreeTrash().marker(job.id) })
            row
        }
        withDatabase { db ->
            val tx = RoomDocumentTransactions(db)
            val (organization, imports) = organizedImports(db, guardTreeTrash = true)
            val tree = OrganizationTreeTrashStore(tx, db.organization(), db.organizationTreeTrash(),
                db.photoCopies(), db.photoTrash(), { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
            tree.restore(marker)
            assertTrue(runCatching { tree.restore(marker.copy(trashedAt = 3)) }.exceptionOrNull() is OrganizationTreeTrashConflict)
            val root = organization.nodes().single { it.id == marker.rootId }
            assertTrue(runCatching { tree.put(root, UUID.fromString(marker.token), marker.trashedAt) }
                .exceptionOrNull() is OrganizationTreeTrashConflict)
            val later = tree.put(root, UUID.randomUUID(), 2)
            tree.restore(marker)
            assertEquals(listOf(later), tree.entries())
            tree.restore(later)
            assertTrue(tree.entries().isEmpty())
        }
    }

    @Test
    fun organizationTreeTrashGuardsDirectReadsAndStaleWrites() = isolated(allowIsolatedM2Tablet = true) {
        val photo = PhotoId(UUID.randomUUID().toString())
        val original = seedV2Photo(photo)
        withDatabase { db ->
            val tx = RoomDocumentTransactions(db)
            val (organization, imports) = organizedImports(db, guardTreeTrash = true)
            val (customer, job) = organization.createJobWithCustomer(
                UUID.randomUUID().toString(), listOf("Cvičný", "", ""),
                UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
            val other = organization.create(UUID.randomUUID().toString(), OrganizationKind.JOB,
                customer.id, "Aktivní", "", "")
            val folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                job.id, "Cvičná složka", "", "")
            organization.moveConfirmedPhotos(mapOf(photo to null), folder.id)
            assertEquals(listOf(photo), imports.list().confirmed)
            val copies = copyStore(db, guardTreeTrash = true)
            val pinned = copies.pin(UUID.randomUUID(), mapOf(photo to folder.id), other.id)
            val trash = trashStore(db, guardTreeTrash = true)
            val tree = OrganizationTreeTrashStore(tx, db.organization(), db.organizationTreeTrash(),
                db.photoCopies(), db.photoTrash(), { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
            val marker = tree.put(job, UUID.randomUUID(), 1)
            assertEquals(setOf(customer.id, other.id), organization.nodes().map { it.id }.toSet())
            assertFalse(photo in imports.list().confirmed)
            assertNull(imports.loadOrganizationThumbnail(photo))
            assertTrue(runCatching { imports.open(photo) }.exceptionOrNull() is PhotoTrashConflict)
            assertTrue(runCatching { imports.recoverConfirmed(photo) }.exceptionOrNull() is PhotoTrashConflict)
            assertTrue(runCatching { organization.editDetails(job, "Neměnit", "", "") }
                .exceptionOrNull() is OrganizationTreeTrashConflict)
            assertTrue(runCatching { organization.reserve(PhotoId(UUID.randomUUID().toString()), folder.id) }
                .exceptionOrNull() is OrganizationTreeTrashConflict)
            assertTrue(runCatching { organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                folder.id, "", "", "") }.exceptionOrNull() is OrganizationTreeTrashConflict)
            assertTrue(runCatching { organization.moveConfirmedPhotos(mapOf(photo to folder.id), other.id) }
                .exceptionOrNull() is OrganizationTreeTrashConflict)
            assertTrue(runCatching { copies.reserve(pinned) }.exceptionOrNull() is PhotoCopyConflict)
            assertTrue(runCatching { trash.trash(mapOf(photo to PhotoTrashLocation(folder.id)), UUID.randomUUID(), 2) }
                .exceptionOrNull() is PhotoTrashConflict)
            val pending = DocumentSave(original.ack.version, 20, original.snapshot)
            assertTrue(generateSequence(runCatching { imports.save(pending) }.exceptionOrNull()) { it.cause }
                .any { it is PhotoTrashConflict })
            assertEquals(folder.id, organization.placement(photo))
            assertEquals(original.targetId, tx.read { head(photo.documentId)?.revisionId })
            assertTrue(trash.entries().isEmpty())
            tree.restore(marker)
            assertEquals(listOf(photo), imports.list().confirmed)
            assertEquals(original.snapshot, imports.open(photo).snapshot)
            assertArrayEquals(photoBytes, imports.open(photo).photoBytes)
            val otherMarker = tree.put(other, UUID.randomUUID(), 2)
            assertTrue(runCatching { trash.trash(mapOf(photo to PhotoTrashLocation(folder.id)),
                UUID.fromString(otherMarker.token), 3) }.exceptionOrNull() is PhotoTrashConflict)
            tree.restore(otherMarker)
            val photoMarker = trash.trash(mapOf(photo to PhotoTrashLocation(folder.id)), UUID.randomUUID(), 3)
            tree.put(job, UUID.randomUUID(), 4)
            assertEquals(1, trash.restore(photoMarker))
            assertNull(organization.placement(photo))
            assertTrue(trash.entries().single().restoredToRecovery)
        }
    }

    @Test
    fun organizationTreeTrashUsesAndroidDocumentAndReopensHiddenState() =
        isolated(allowIsolatedM2Tablet = true, timeoutMs = 120_000) {
            check(context.wideBackupEnabled())
            val photo = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(photo)
            val (archive, marker) = withDatabase { db ->
                val (organization, imports) = organizedImports(db, guardTreeTrash = true)
                val (_, job) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                    listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
                organization.moveConfirmedPhotos(mapOf(photo to null), job.id)
                val tree = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                    db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                    { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
                val hidden = tree.put(job, UUID.randomUUID(), 1)
                backupStore(db, imports).exportOrganizationTrashCandidateToPrivateStage() to hidden
            }
            try {
                assertTrue(runCatching { PortableBackupArchive.read(archive) }.exceptionOrNull() is InvalidPortableBackup)
                val target = newBackupTarget()
                val receipt = withNewWideBackupSystemDocument(context) { uri ->
                    val documents = PortableBackupAndroidDocuments(context)
                    val saved = documents.saveZip64CandidateDocument(archive, uri)
                    target.withDatabase { db ->
                        val (_, imports) = target.organizedImports(db, guardTreeTrash = true)
                        val store = target.backupStore(db, imports)
                        assertTrue(runCatching { documents.restoreFromDocument(store, uri, PortableBackupRestoreControl()) }
                            .exceptionOrNull() is InvalidPortableBackup)
                        assertFalse(db.backupCatalog().hasNonSyntheticWork())
                        val cut = documents.restoreOrganizationTrashCandidateFromDocument(
                            store, uri, PortableBackupRestoreControl())
                        assertEquals(listOf(marker), cut.organizationTrash)
                        assertTrue(cut.includesTrash)
                    }
                    saved
                }
                assertEquals(archive.length(), receipt.bytes)
                target.withDatabase { db ->
                    val (organization, imports) = target.organizedImports(db, guardTreeTrash = true)
                    assertTrue(imports.list().confirmed.isEmpty())
                    assertEquals(marker.rootId, organization.placement(photo))
                    val tree = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                        db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                        { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
                    tree.restore(marker)
                    assertEquals(original.snapshot, imports.open(photo).snapshot)
                    assertArrayEquals(photoBytes, imports.open(photo).photoBytes)
                }
                println("CRAFTPLAN_TREE_TRASH_ANDROID_DOCUMENT bytes=${receipt.bytes} sha256=${receipt.sha256}")
            } finally { check(archive.delete()) }
        }

    @Test
    fun organizationTreeTrashTravelsThroughRoomBackupWithRollbackAndOptionalOmission() =
        isolated(allowIsolatedM2Tablet = true, timeoutMs = 120_000) {
            val hiddenPhoto = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(hiddenPhoto)
            lateinit var activePhoto: PhotoId
            lateinit var job: OrganizationNode
            lateinit var nested: OrganizationNode
            lateinit var expected: List<OrganizationTrashMarker>
            lateinit var full: File
            lateinit var without: File
            withDatabase { db ->
                val (organization, imports) = organizedImports(db)
                val (_, savedJob) = organization.createJobWithCustomer(
                    UUID.randomUUID().toString(), listOf("Cvičný", "", ""),
                    UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
                job = savedJob
                nested = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                    job.id, "Cvičná podsložka", "", "")
                organization.moveConfirmedPhotos(mapOf(hiddenPhoto to null), nested.id)
                val staged = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
                activePhoto = staged.photoId
                imports.confirm(staged, StoredPhoto.synthetic.copy(id = activePhoto, mediaId = UUID.randomUUID()))
                val tree = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                    db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                    { !imports.hasBackupDrafts() }, { syncPrivateDirectory(dbFile.parentFile!!) })
                val nestedMarker = tree.put(nested, UUID.randomUUID(), 1)
                val jobMarker = tree.put(job, UUID.randomUUID(), 2)
                expected = listOf(nestedMarker, jobMarker)
                val backup = backupStore(db, imports)
                full = backup.exportOrganizationTrashCandidateToPrivateStage()
                without = backup.exportOrganizationTrashCandidateToPrivateStage(includeTrash = false)
                assertEquals(expected, tree.entries())
                assertEquals(nested.id, organization.placement(hiddenPhoto))
            }
            try {
                val target = newBackupTarget()
                target.withDatabase { db ->
                    val (_, imports) = target.organizedImports(db)
                    val backup = target.backupStore(db, imports)
                    assertTrue(full.inputStream().use { runCatching { backup.restoreZip64CleanCandidate(it) } }
                        .exceptionOrNull() is InvalidPortableBackup)
                    assertFalse(db.backupCatalog().hasNonSyntheticWork())
                    assertFalse(target.hasRestoredMedia())
                    db.command("""
                        CREATE TRIGGER reject_second_tree_marker BEFORE INSERT ON organization_tree_trash
                        WHEN NEW.rootId = '${job.id}'
                        BEGIN SELECT RAISE(ABORT, 'qa rejects second tree marker'); END
                    """.trimIndent())
                    val failure = full.inputStream().use {
                        runCatching { backup.restoreOrganizationTrashCleanCandidate(it) }.exceptionOrNull()
                    }
                    assertTrue(generateSequence(failure) { it.cause }
                        .any { it.message.orEmpty().contains("qa rejects second tree marker") })
                    assertFalse(db.backupCatalog().hasNonSyntheticWork())
                    assertTrue(db.organizationTreeTrash().all().isEmpty())
                    assertTrue(db.organization().nodes().isEmpty())
                    assertTrue(imports.list().confirmed.isEmpty())
                    backup.reconcileZip64CandidatePublication()
                    assertFalse(target.hasRestoredMedia())
                    assertNull(target.restoreJournal().read())
                    db.command("DROP TRIGGER reject_second_tree_marker")
                    val restored = full.inputStream().use { backup.restoreOrganizationTrashCleanCandidate(it) }
                    assertEquals(expected, restored.organizationTrash)
                }
                target.withDatabase { db ->
                    val (organization, imports) = target.organizedImports(db)
                    assertEquals(expected, db.organizationTreeTrash().all())
                    assertEquals(setOf(job.id, nested.id),
                        OrganizationTrashTree.build(organization.nodes(), expected).hiddenIds)
                    val actual = imports.open(hiddenPhoto)
                    assertEquals(original.version, actual.version)
                    assertEquals(original.snapshot, actual.snapshot)
                    assertArrayEquals(photoBytes, actual.photoBytes)
                    assertEquals(nested.id, organization.placement(hiddenPhoto))
                    assertEquals(setOf(activePhoto, hiddenPhoto), imports.list().confirmed.toSet())
                }

                val lostAckTarget = newBackupTarget()
                lostAckTarget.withDatabase { db ->
                    val (_, imports) = lostAckTarget.organizedImports(db)
                    val interrupt = lostAckTarget.backupStore(db, imports, publication = {
                        if (it == PortableBackupStore.CandidatePublicationPoint.AFTER_DATABASE_COMMIT) {
                            throw IOException("test loses V4 publication acknowledgement")
                        }
                    })
                    val thrown = full.inputStream().use {
                        runCatching { interrupt.restoreOrganizationTrashCleanCandidate(it) }.exceptionOrNull()
                    }
                    assertTrue(thrown is BackupPublicationUncertain)
                    assertNotNull(lostAckTarget.restoreJournal().read())
                    assertEquals(expected, db.organizationTreeTrash().all())
                }
                lostAckTarget.withDatabase { db ->
                    val (_, imports) = lostAckTarget.organizedImports(db)
                    val backup = lostAckTarget.backupStore(db, imports)
                    backup.reconcileZip64CandidatePublication()
                    assertNull(lostAckTarget.restoreJournal().read())
                    assertEquals(expected, db.organizationTreeTrash().all())
                    assertEquals(setOf(activePhoto, hiddenPhoto), imports.list().confirmed.toSet())
                    assertArrayEquals(photoBytes, imports.open(hiddenPhoto).photoBytes)
                }

                val projected = newBackupTarget()
                projected.withDatabase { db ->
                    val (_, imports) = projected.organizedImports(db)
                    val restored = without.inputStream().use {
                        projected.backupStore(db, imports).restoreClean(it)
                    }
                    assertFalse(restored.includesTrash)
                    assertTrue(restored.organizationTrash.isEmpty())
                    assertTrue(db.organizationTreeTrash().all().isEmpty())
                    assertEquals(listOf(activePhoto), imports.list().confirmed)
                    assertTrue(restored.nodes.none { it.id == job.id || it.id == nested.id })
                    assertArrayEquals(photoBytes, imports.open(activePhoto).photoBytes)
                }
            } finally {
                check(full.delete())
                check(without.delete())
            }
        }

    @Test
    fun candidateExportKeepsOneRoomCutDuringMoveAndRevision() = isolated(allowIsolatedM2Tablet = true) {
        val id = PhotoId(UUID.randomUUID().toString())
        val old = seedV2Photo(id)
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            val (_, job) = organization.createJobWithCustomer(
                UUID.randomUUID().toString(), listOf("Cvičný", "", ""),
                UUID.randomUUID().toString(), "Cvičná zakázka", "", "",
            )
            val now = DocumentSave(old.version, old.editGeneration + 1,
                old.snapshot.copy(showNotes = !old.snapshot.showNotes))
            val cutTaken = kotlinx.coroutines.CompletableDeferred<Unit>()
            val resume = java.util.concurrent.CountDownLatch(1)
            val zip = kotlinx.coroutines.coroutineScope {
                val exporting = async(kotlinx.coroutines.Dispatchers.IO) {
                    backupStore(db, imports) { photo, bytes ->
                        val candidate = ImportCandidate(photo.id, photo.sha256)
                        previewJpeg(candidate, bytes, photo).bitmap.recycle()
                        cutTaken.complete(Unit)
                        check(resume.await(20, java.util.concurrent.TimeUnit.SECONDS))
                    }.exportZip64CandidateToPrivateStage()
                }
                try {
                    withTimeout(20_000) { cutTaken.await() }
                    organization.moveConfirmedPhotos(mapOf(id to null), job.id)
                    assertEquals(now.ack, imports.save(now))
                } finally {
                    resume.countDown()
                }
                exporting.await()
            }
            try {
                val stored = PortableBackupArchive.readZip64Candidate(zip)
                val archived = stored.documents.single()
                assertNull(archived.nodeId)
                assertEquals(old.targetId, archived.head.revisionId)
                assertEquals(old.snapshot, SnapshotCodec.decode(archived.revisions.single().snapshot))
                assertEquals(job.id, organization.placement(id))
                assertEquals(now.snapshot, imports.open(id).snapshot)
                assertEquals(2L, db.documents().revisionCount(id.name))
            } finally {
                check(zip.delete())
            }
        }
    }

    @Test
    fun m2ThumbnailIsSmallReadOnlyAndNeverPublishesAnImport() = isolated(allowIsolatedM2Tablet = true) {
        val oldId = PhotoId(UUID.randomUUID().toString())
        val old = seedV2Photo(oldId)
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            val staged = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, null)
            assertNull(imports.loadOrganizationThumbnail(staged.photoId))
            val bitmap = checkNotNull(imports.loadOrganizationThumbnail(oldId))
            try {
                assertTrue(maxOf(bitmap.width, bitmap.height) <= ORGANIZATION_THUMBNAIL_EDGE)
            } finally {
                bitmap.recycle()
            }
            assertTrue(staged in imports.list().pending)
            val reopened = imports.open(oldId)
            assertEquals(old.version, reopened.version)
            assertEquals(old.snapshot, reopened.snapshot)
            assertArrayEquals(photoBytes, reopened.photoBytes)
        }
    }

    @Test
    fun crossDeviceBackupExport() = isolated(crossDeviceRole = "SM-S928B") {
        val token = crossDeviceToken()
        val out = File(context.filesDir, "backup-qa-out-$token.zip")
        check(!out.exists())
        val loose = PhotoId(UUID.randomUUID().toString())
        seedV2Photo(loose)
        val stage = withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            val (customer, job) = organization.createJobWithCustomer(
                UUID.randomUUID().toString(), listOf("Cvičný zákazník", "", ""),
                UUID.randomUUID().toString(), "Cvičná zakázka", "", "",
            )
            val folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                job.id, "Cvičná složka", "", "")
            val pixelTest = android.graphics.Bitmap.createBitmap(64, 48, android.graphics.Bitmap.Config.ARGB_8888)
            val secondJpeg = java.io.ByteArrayOutputStream().use { buffer ->
                try {
                    pixelTest.eraseColor(android.graphics.Color.BLUE)
                    check(pixelTest.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, buffer))
                } finally {
                    pixelTest.recycle()
                }
                buffer.toByteArray()
            }
            val candidate = imports.receiveInto(secondJpeg.inputStream(), null, PhotoQuality.FULL, job.id)
            val preview = previewJpeg(candidate, secondJpeg, null)
            preview.bitmap.recycle()
            val opened = imports.confirm(candidate, preview.photo)
            val exact = snapshot("137 mm").dimensions.single().copy(id = UUID.randomUUID(), photoId = candidate.photoId)
            val measured = DocumentSave(opened.version, 2, opened.snapshot.copy(dimensions = listOf(exact)))
            assertEquals(measured.ack, imports.save(measured))
            assertEquals(customer.id, job.parentId)
            assertEquals(listOf(candidate.photoId), imports.list().inOrganization(job.id))
            organization.moveConfirmedPhotos(mapOf(loose to null, candidate.photoId to job.id), folder.id)
            assertEquals(setOf(loose, candidate.photoId), imports.list().inOrganization(folder.id).toSet())
            assertEquals(measured.snapshot, imports.open(candidate.photoId).snapshot)
            backupStore(db, imports).exportToPrivateStage()
        }
        check(stage.length() in 1..16L * 1024 * 1024)
        Files.move(stage.toPath(), out.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        syncPrivateDirectory(context.filesDir)
        val cut = PortableBackupArchive.read(out)
        assertEquals(2, cut.documents.size)
        println("CRAFTPLAN_CROSS_DEVICE_EXPORT " + sha256(out.readBytes()))
    }

    @Test
    fun crossDeviceBackupRestore() = isolated(crossDeviceRole = "SM-X936B") {
        val token = crossDeviceToken()
        val archive = File(context.filesDir, "backup-qa-in-$token.zip")
        val expected = checkNotNull(InstrumentationRegistry.getArguments().getString("craftplanCrossDeviceSha"))
        check(expected.matches(Regex("[a-f0-9]{64}")))
        assertTrue(Files.isRegularFile(archive.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(archive.length() in 1..16L * 1024 * 1024)
        val bytes = archive.readBytes()
        assertEquals(expected, sha256(bytes))
        val media = mutableMapOf<PhotoId, ByteArray>()
        val expectedCut = PortableBackupArchive.read(archive) { photo, content -> media[photo.id] = content }
        assertEquals(2, expectedCut.documents.size)
        assertEquals(2, media.values.map(::sha256).toSet().size)
        assertEquals(3, expectedCut.nodes.size)
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            assertFalse(db.backupCatalog().hasNonSyntheticWork())
            val restore = backupStore(db, imports).restoreClean(bytes.inputStream())
            assertEquals(expectedCut.backupId, restore.backupId)
            assertEquals(expectedCut.snapshotCutId, restore.snapshotCutId)
        }
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            assertEquals(expectedCut.nodes.associateBy { it.id }, organization.nodes().associateBy { it.id })
            val folder = expectedCut.nodes.single { it.kind == OrganizationKind.FOLDER }
            val ids = expectedCut.documents.map { PhotoId(it.head.documentId) }.toSet()
            assertEquals(ids, imports.list().inOrganization(folder.id).toSet())
            assertTrue(expectedCut.documents.all { it.nodeId == folder.id })
            for (document in expectedCut.documents) {
                val id = PhotoId(document.head.documentId)
                val reopened = imports.open(id)
                assertFalse(reopened.recovered)
                assertEquals(DocumentVersion(document.head.storageGeneration, document.head.revisionId), reopened.version)
                assertArrayEquals(media.getValue(id), reopened.photoBytes)
                assertEquals(SnapshotCodec.decode(document.revisions.first().snapshot), reopened.snapshot)
                assertEquals(document.revisions.size.toLong(), db.documents().revisionCount(id.name))
                for (revision in document.revisions) {
                    val row = checkNotNull(db.documents().revision(revision.revisionId))
                    assertEquals(revision, row.copy(snapshot = revision.snapshot))
                    assertArrayEquals(revision.snapshot, row.snapshot)
                }
            }
        }
        println("CRAFTPLAN_CROSS_DEVICE_RESTORED $expected")
    }

    @Test
    fun crossDeviceV6BackupExport() = isolated(crossDeviceRole = "SM-S928B") {
        val token = crossDeviceToken()
        val out = File(context.filesDir, "backup-qa-out-$token.zip")
        check(!out.exists())
        val source = newBackupTarget()
        val photo = PhotoId(UUID.randomUUID().toString())
        val original = source.seedV2Photo(photo)
        val native = source.withDatabase { db ->
            val (organization, imports) = source.organizedImports(db)
            val (_, job) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičné", "", "")
            val copy = source.copyStore(db)
            val operation = UUID.randomUUID()
            copy.reserve(copy.pin(operation, mapOf(photo to null), job.id))
            copy.resume(operation)
            source.backupStore(db, imports).exportZip64CandidateToPrivateStage()
        }
        try {
            withDatabase { db ->
                val (organization, imports) = organizedImports(db)
                val store = backupStore(db, imports, copyHistoryFixture = true)
                val operation = UUID.randomUUID()
                store.publishZip64CopyCandidate(operation, store.prepareZip64CopyCandidate { native.inputStream() })
                val evidence = checkNotNull(store.findImportedCopyHistoryForFixture(operation))
                val link = evidence.audit.single().links.single()
                val inTrash = PhotoId(checkNotNull(link.localTargetId))
                val live = (imports.list().confirmed.toSet() - inTrash).single()
                val exact = imports.open(live)
                assertEquals(original.snapshot.dimensions.single().measurement, exact.snapshot.dimensions.single().measurement)
                trashStore(db).trash(mapOf(inTrash to PhotoTrashLocation(evidence.audit.single().localDestinationId)),
                    UUID.randomUUID(), 1)
                val stage = store.exportOrganizationTrashCandidateToPrivateStage(includeTrash = false)
                check(stage.length() in 1..16L * 1024 * 1024)
                val payload = PortableBackupArchive.readImportedHistoryCandidate(stage)
                assertFalse(payload.cut.includesTrash)
                assertTrue(payload.cut.trashEntries.isEmpty())
                val only = payload.cut.documents.single()
                assertEquals(live.documentId, only.head.documentId)
                assertEquals(organization.placement(live), only.nodeId)
                assertEquals(exact.snapshot, SnapshotCodec.decode(only.revisions.first().snapshot))
                assertEquals(setOf(link.archiveTargetId), payload.history.single().omittedArchiveTargets)
                Files.move(stage.toPath(), out.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                syncPrivateDirectory(context.filesDir)
                println("CRAFTPLAN_V6_TRANSFER_EXPORTED " + sha256(out.readBytes()))
            }
        } finally { check(native.delete()) }
    }

    @Test
    fun crossDeviceV6BackupRestore() = isolated(crossDeviceRole = "SM-X936B") {
        val token = crossDeviceToken()
        val archive = File(context.filesDir, "backup-qa-in-$token.zip")
        val expected = checkNotNull(InstrumentationRegistry.getArguments().getString("craftplanCrossDeviceSha"))
        check(expected.matches(Regex("[a-f0-9]{64}")))
        assertTrue(Files.isRegularFile(archive.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(archive.length() in 1..16L * 1024 * 1024)
        assertEquals(expected, sha256(archive.readBytes()))
        val media = mutableMapOf<PhotoId, ByteArray>()
        val transferred = PortableBackupArchive.readImportedHistoryCandidate(archive, stageMedia = { photo, bytes ->
            media[photo.id] = bytes
        })
        assertFalse(transferred.cut.includesTrash)
        val document = transferred.cut.documents.single()
        val id = PhotoId(document.head.documentId)
        val evidence = transferred.history.single()
        assertEquals(1, evidence.omittedArchiveTargets.size)
        withDatabase { db ->
            val (_, imports) = organizedImports(db)
            assertFalse(db.backupCatalog().hasNonSyntheticWork())
            val store = backupStore(db, imports, copyHistoryFixture = true)
            val startup = PortableBackupStartup { store.reconcileZip64CandidatePublication() }
            // Start the real Android picker explicitly in Downloads so a deleted
            // destination from a previous Save test cannot hide this exact row.
            withWideBackupFromSystemPicker(context, archive) { chosen ->
                val restored = startup.duringRestore {
                    PortableBackupAndroidDocuments(context).restoreOrganizationTrashCandidateFromDocument(
                        store, chosen, PortableBackupRestoreControl())
                }
                assertEquals(transferred.cut.backupId, restored.backupId)
                assertFalse(restored.includesTrash)
            }
        }
        withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            assertEquals(listOf(id), imports.list().confirmed)
            val photo = imports.open(id)
            assertEquals(DocumentVersion(document.head.storageGeneration, document.head.revisionId), photo.version)
            assertArrayEquals(media.getValue(id), photo.photoBytes)
            assertEquals(SnapshotCodec.decode(document.revisions.first().snapshot), photo.snapshot)
            assertEquals(document.nodeId, organization.placement(id))
            assertEquals(transferred.cut.nodes.associateBy { it.id }, organization.nodes().associateBy { it.id })
            assertTrue(db.photoTrash().all().isEmpty())
            assertEquals(1L, db.backupImportHistory().archivedCount())
        }
        assertEquals(expected, sha256(archive.readBytes()))
        println("CRAFTPLAN_V6_TRANSFER_RESTORED $expected")
    }

    private fun crossDeviceToken(): String = checkNotNull(
        InstrumentationRegistry.getArguments().getString("craftplanCrossDeviceToken"),
    ).also { check(it.matches(Regex("[a-f0-9]{32}"))) }

    @Test
    fun zip64CandidateReadsSmallArchiveOnAndroidWithoutEnablingRegularRestore() =
        isolated(allowIsolatedM2Tablet = true) {
            val photoId = PhotoId(UUID.randomUUID().toString())
            val expected = seedV2Photo(photoId)
            val archive = withDatabase { db ->
                val (_, imports) = organizedImports(db)
                backupStore(db, imports).exportToPrivateStage()
            }
            // Retain every entry and only rewrite the trailer of this bounded fixture.
            check(archive.length() in 22..(8L * 1024 * 1024))
            val bytes = archive.readBytes()
            val oldEnd = bytes.size - 22
            val order = java.nio.ByteOrder.LITTLE_ENDIAN
            val classic = java.nio.ByteBuffer.wrap(bytes).order(order)
            val count = classic.getShort(oldEnd + 10).toLong() and 0xffffL
            val length = classic.getInt(oldEnd + 12).toLong() and 0xffffffffL
            val offset = classic.getInt(oldEnd + 16).toLong() and 0xffffffffL
            val tail = java.nio.ByteBuffer.allocate(98).order(order)
            tail.putInt(0x06064b50).putLong(44)
            tail.putShort(45).putShort(45).putInt(0).putInt(0)
            tail.putLong(count).putLong(count).putLong(length).putLong(offset)
            tail.putInt(0x07064b50).putInt(0).putLong(oldEnd.toLong()).putInt(1)
            tail.put(bytes, oldEnd, 22)
            tail.putShort(84, (-1).toShort()).putShort(86, (-1).toShort())
            tail.putInt(88, -1).putInt(92, -1)
            archive.writeBytes(bytes.copyOf(oldEnd) + tail.array())

            assertTrue(runCatching { PortableBackupArchive.read(archive) }.exceptionOrNull() is InvalidPortableBackup)
            val staged = linkedMapOf<PhotoId, ByteArray>()
            val cut = PortableBackupArchive.readZip64Candidate(archive) { photo, content ->
                staged[photo.id] = content
            }
            assertEquals(setOf(photoId), staged.keys)
            assertArrayEquals(photoBytes, staged.getValue(photoId))
            val doc = cut.documents.single()
            assertEquals(expected.targetId, doc.head.revisionId)
            assertEquals(expected.snapshot, SnapshotCodec.decode(doc.revisions.first().snapshot))
            val target = newBackupTarget()
            target.withDatabase { db ->
                val (_, imports) = target.organizedImports(db)
                val journal = target.restoreJournal()
                var journalObserved = false
                val backup = target.backupStore(db, imports, beforeRename = { final ->
                    val attempt = checkNotNull(journal.read())
                    assertEquals(listOf(final.name), attempt.media.map { it.canonicalName })
                    assertFalse(final.exists())
                    journalObserved = true
                })
                assertTrue(archive.inputStream().use { runCatching { backup.restoreClean(it) } }.exceptionOrNull()
                    is InvalidPortableBackup)
                assertFalse(db.backupCatalog().hasNonSyntheticWork())
                assertNull(journal.read())
                archive.inputStream().use { backup.restoreZip64CleanCandidate(it) }
                assertTrue(journalObserved)
                assertNull(journal.read())
            }
            target.withDatabase { db ->
                val (_, imports) = target.organizedImports(db)
                val reopened = imports.open(photoId)
                assertFalse(reopened.recovered)
                assertEquals(expected.version, reopened.version)
                assertEquals(expected.snapshot, reopened.snapshot)
                assertArrayEquals(photoBytes, reopened.photoBytes)
            }
        }

    @Test
    fun restoresWideZip64IntoCleanRoomOnTablet() = wideTabletRestore(viaPicker = false)

    @Test
    fun restoresWideZip64SelectedBySystemPickerOnTablet() = wideTabletRestore(viaPicker = true)

    @Test
    fun savesWideZip64UsingSystemDialogOnTablet() = wideTabletRestore(viaPicker = false, saveViaPicker = true)

    @Test
    fun savesAndRestoresTwentyGbZip64OnTablet() = wideTabletRestore(viaPicker = false, twentyGb = true)

    @Test
    fun restoresJustBelowClassicLimitOnTablet() = wideTabletRestore(viaPicker = false, nearClassicLimit = true)

    @Test
    fun rejectsJustAboveClassicLimitOnTablet() = wideTabletRestore(viaPicker = false, aboveClassicLimit = true)

    @Test
    fun realWideRoomExportSavesAndRestoresThroughAndroidOnTablet() =
        wideTabletRestore(viaPicker = false, realRoomExport = true)

    @Test
    fun integratedCandidateSavesAndRestoresZip64OverFourGiB() =
        wideTabletRestore(viaPicker = false, realRoomExport = true, integratedCandidate = true)

    @Test
    fun realTwentyGbRoomExportSavesAndRestoresThroughAndroidOnTablet() = wideTabletRestore(
        viaPicker = false, realRoomExport = true, twentyGb = true,
    )

    /** Capacity rehearsal confined to a distinct test package and fresh nonce workspace.
     * The synthetic SAF document is consumed only after a complete, synced staging
     * copy. This exercises the real saver and restore backend without three 90 GB copies. */
    @Test
    fun isolatedNinetyGbBackupSavesAndRestoresOnTablet() = isolated(
        allowIsolatedM2Tablet = true, timeoutMs = 7_200_000,
        wideNonce = checkNotNull(InstrumentationRegistry.getArguments().getString("craftplanNinetyGbNonce")),
    ) {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("craftplanNinetyGbQa") == "true" &&
            args.getString("craftplanWideSystemSaveQa") == "true")
        val tag = "CRAFTPLAN_90GB"
        val payload = 90_000_000_000L
        val guard = WideQaDiskGuard(backupDirectoryForTest(), currentCoroutineContext(),
            liveFloor = 40_000_000_000L, startFloor = 223_000_000_000L, label = tag)
        guard.begin()
        val edge = 3072
        val bitmap = android.graphics.Bitmap.createBitmap(edge, edge, android.graphics.Bitmap.Config.ARGB_8888)
        val media = try {
            val row = IntArray(edge)
            val random = java.util.Random(417)
            repeat(edge) { y ->
                for (x in row.indices) row[x] = random.nextInt() or 0xff000000.toInt()
                bitmap.setPixels(row, 0, edge, 0, y, edge, 1)
            }
            java.io.ByteArrayOutputStream().use { out ->
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 98, out))
                out.toByteArray()
            }
        } finally { bitmap.recycle() }
        val count = (payload / media.size).toInt() + 1
        check(count in (MAX_BACKUP_DOCUMENTS + 1)..MAX_ZIP64_DOCUMENTS && media.size <= MAX_PHOTO_BYTES)
        val hash = sha256(media)
        fun id() = UUID.randomUUID().toString()
        val customer = OrganizationNode(id(), null, OrganizationKind.CUSTOMER.code, "Cvičný zákazník", "", "", 1)
        val job = OrganizationNode(id(), customer.id, OrganizationKind.JOB.code, "Cvičná zakázka", "", "", 2)
        val folder = OrganizationNode(id(), job.id, OrganizationKind.FOLDER.code, "Cvičná složka", "", "", 3)
        val nodes = listOf(customer, job, folder)
        val source = newBackupTarget()
        val expected = LinkedHashMap<PhotoId, Pair<DocumentHead, DocumentSnapshot>>()
        println("${tag}_PHASE seed_room photos=$count")
        val exported = source.withDatabase { db ->
            val (_, imports) = source.organizedImports(db)
            val tx = RoomDocumentTransactions(db)
            tx.write {
                for (node in nodes) db.organization().insertNode(node)
                repeat(count) { index ->
                    guard.checkpoint(media.size.toLong())
                    val photoId = PhotoId(id())
                    val photo = StoredPhoto.synthetic.copy(id = photoId, mediaId = UUID.randomUUID(),
                        size = media.size, sha256 = hash, width = edge, height = edge, anchorMapVersion = 2)
                    val dimension = snapshot("1/3 in").dimensions.single().copy(id = UUID.randomUUID(), photoId = photoId)
                    val snap = DocumentSnapshot(listOf(dimension), false, photo)
                    val bytes = SnapshotCodec.encode(snap)
                    val generation = id()
                    val revision = id()
                    val head = DocumentHead(photoId.documentId, generation, revision, null)
                    val file = File(source.backupDirectoryForTest(), photo.mediaFileName())
                    check(file.createNewFile())
                    java.io.FileOutputStream(file).use { out -> out.write(media); out.fd.sync() }
                    db.photoImports().insert(PhotoImportRow(photoId.documentId,
                        SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, photo))))
                    insertRevision(DocumentRevision(revision, photoId.documentId, generation, null,
                        id(), 1, sha256(bytes), bytes))
                    insertHead(head)
                    db.organization().insertPlacement(PhotoPlacement(photoId.documentId, folder.id))
                    expected[photoId] = head to snap
                    if ((index + 1) % 512 == 0) println("${tag}_SEED completed=${index + 1}")
                }
                syncPrivateDirectory(source.backupDirectoryForTest())
            }
            assertEquals(expected.keys, imports.list().confirmed.toSet())
            println("${tag}_PHASE export_room")
            source.backupStore(db, imports, wideGuard = guard).exportZip64CandidateToPrivateStage()
        }
        val archive = File(backupDirectoryForTest(), "synthetic-90gb-export.zip")
        val size = exported.length()
        check(size in payload..91_000_000_000L)
        Files.move(exported.toPath(), archive.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        check(source.backupDirectoryForTest().deleteRecursively()) // Only our freshly allocated synthetic source.
        val target = newBackupTarget()
        val disposed = java.util.concurrent.atomic.AtomicBoolean(false)
        println("${tag}_PHASE android_save bytes=$size")
        withNewWideBackupSystemDocument(context, ownedConsumed = disposed::get) { document ->
            val resolver = context.contentResolver
            val receipt = withContext(Dispatchers.IO) {
                guard.checkpoint(size)
                saveAndReadBackZip64Candidate(archive, {
                    guard.output(checkNotNull(resolver.openOutputStream(document, "wt")))
                }, {
                    guard.input(checkNotNull(resolver.openInputStream(document)), forCopy = false)
                })
            }
            check(receipt.bytes == size)
            println("${tag}_SAVED bytes=$size sha256=${receipt.sha256}")
            Files.delete(archive.toPath())
            val restore = withContext(Dispatchers.IO) {
                target.withDatabase { db ->
                    val (_, imports) = target.organizedImports(db)
                    val store = target.backupStore(db, imports, wideGuard = guard)
                    check(!db.backupCatalog().hasNonSyntheticWork())
                    println("${tag}_PHASE restore_spool")
                    val cut = store.restoreOrganizationTrashCandidateFromDocument(
                        PortableBackupRestoreControl(), recordOutcome = true,
                    ) {
                        verifiedConsumableQaInput(guard.input(checkNotNull(resolver.openInputStream(document))), receipt) {
                            // Only the fresh nonce-named synthetic document assigned by the helper.
                            check(android.provider.DocumentsContract.deleteDocument(resolver, document))
                            disposed.set(true)
                            println("${tag}_PHASE restore_publish")
                        }
                    }
                    val result = checkNotNull(store.directRestoreResult())
                    check(result.photos == count && result.committed == 1 && result.backupId == cut.backupId)
                    cut
                }
            }
            check(disposed.get())
            assertEquals(count, restore.documents.size)
        }
        println("${tag}_PHASE reopen")
        target.withDatabase { db ->
            val (organization, imports) = target.organizedImports(db)
            assertEquals(nodes.associateBy { it.id }, organization.nodes().associateBy { it.id })
            assertEquals(expected.keys, imports.list().inOrganization(folder.id).toSet())
            for ((id, pair) in expected) {
                guard.checkpoint()
                val opened = imports.open(id)
                assertFalse(opened.recovered)
                assertEquals(DocumentVersion(pair.first.storageGeneration, pair.first.revisionId), opened.version)
                assertEquals(pair.second, opened.snapshot)
                assertEquals(hash, sha256(opened.photoBytes))
                assertEquals(1L, db.documents().revisionCount(id.documentId))
            }
        }
        guard.report()
        println("${tag}_VERIFIED bytes=$size photos=$count revisions=$count")
    }

    private fun wideTabletRestore(
        viaPicker: Boolean, saveViaPicker: Boolean = false, twentyGb: Boolean = false,
        nearClassicLimit: Boolean = false, aboveClassicLimit: Boolean = false, realRoomExport: Boolean = false,
        integratedCandidate: Boolean = false,
    ) = isolated(allowIsolatedM2Tablet = !integratedCandidate, allowStartupOnlyTablet = integratedCandidate,
        timeoutMs = if (twentyGb && realRoomExport) 2_100_000 else 900_000,
        wideNonce = if (twentyGb && realRoomExport) checkNotNull(
            InstrumentationRegistry.getArguments().getString("craftplanRealRoomTwentyGbNonce"),
        ) else null,
    ) {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("craftplanWideDiskQa") == "true" && Build.MODEL == "SM-X936B")
        if (integratedCandidate) {
            check(context.isolatedM2BackupCandidateQaEnabled() && realRoomExport && !twentyGb &&
                !nearClassicLimit && !aboveClassicLimit && !viaPicker && !saveViaPicker)
        } else check(context.packageName == "cz.craftplan.app.m2qa")
        check(!twentyGb || args.getString("craftplanTwentyGbQa") == "true")
        val guard = if (twentyGb && realRoomExport) {
            check(args.getString("craftplanRealRoomTwentyGbQa") == "true" &&
                args.getString("craftplanWideSystemSaveQa") == "true")
            WideQaDiskGuard(backupDirectoryForTest(), currentCoroutineContext()).also { it.begin() }
        } else null
        assertWideSpace(twentyGb)
        val edge = 3072
        val bitmap = android.graphics.Bitmap.createBitmap(edge, edge, android.graphics.Bitmap.Config.ARGB_8888)
        val media = try {
            val row = IntArray(edge)
            val random = java.util.Random(417)
            repeat(edge) { y ->
                for (x in row.indices) row[x] = random.nextInt() or 0xff000000.toInt()
                bitmap.setPixels(row, 0, edge, 0, y, edge, 1)
            }
            java.io.ByteArrayOutputStream().use { out ->
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 98, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
        check(media.size in (4 * 1024 * 1024)..MAX_PHOTO_BYTES)
        val hash = sha256(media)
        val gib = 1024L * 1024 * 1024
        val lower = when {
            aboveClassicLimit -> MAX_BACKUP_FILE_BYTES
            nearClassicLimit -> MAX_BACKUP_FILE_BYTES - 32L * 1024 * 1024
            twentyGb -> 20_000_000_000L
            else -> 4 * gib
        }
        val upper = when {
            aboveClassicLimit -> MAX_BACKUP_FILE_BYTES + 32L * 1024 * 1024
            nearClassicLimit -> MAX_BACKUP_FILE_BYTES
            twentyGb -> 21_000_000_000L // Keep the 20 GB fixture bounded independently of the archive policy.
            else -> 5 * gib
        }
        val count = if (nearClassicLimit) (upper / media.size).toInt() - 1
            else (lower / media.size).toInt() + 2
        check(count <= MAX_BACKUP_DOCUMENTS && count.toLong() * media.size < upper)
        fun id() = UUID.randomUUID().toString()
        val customer = OrganizationNode(id(), null, OrganizationKind.CUSTOMER.code, "Cvičný zákazník", "", "", 1)
        val job = OrganizationNode(id(), customer.id, OrganizationKind.JOB.code, "Cvičná zakázka", "", "", 2)
        val folder = OrganizationNode(id(), job.id, OrganizationKind.FOLDER.code, "Cvičná složka", "", "", 3)
        val documents = List(count) {
            val photo = StoredPhoto.synthetic.copy(id = PhotoId(id()), mediaId = UUID.randomUUID(), size = media.size,
                sha256 = hash, width = edge, height = edge, anchorMapVersion = 2)
            val dimension = snapshot("1/3 in").dimensions.single().copy(id = UUID.randomUUID(), photoId = photo.id)
            val bytes = SnapshotCodec.encode(DocumentSnapshot(listOf(dimension), false, photo))
            val revision = id()
            val generation = id()
            BackupDocument(DocumentHead(photo.id.name, generation, revision, null), folder.id,
                listOf(DocumentRevision(revision, photo.id.name, generation, null, id(), 1, sha256(bytes), bytes)))
        }
        val cut = BackupCut(id(), id(), listOf(customer, job, folder), documents)
        val seedArchive = createWideFixture()
        if (guard != null) println("CRAFTPLAN_REAL_ROOM_20GB_PHASE seed")
        when {
            guard != null -> PortableBackupArchive.writeZip64CandidateForExport(seedArchive, cut,
                beforeWrite = guard::checkpoint, checkpoint = { guard.checkpoint() },
                beforeMedia = guard::checkpoint, media = { media })
            nearClassicLimit -> PortableBackupArchive.write(seedArchive, cut) { media }
            else -> PortableBackupArchive.writeZip64Candidate(seedArchive, cut) { media }
        }
        var exportedCut: BackupCut? = null
        val archive = if (realRoomExport) {
            val source = newBackupTarget()
            source.withDatabase { db ->
                val (_, imports) = source.organizedImports(db)
                val regular = source.backupStore(db, imports, wideGuard = guard)
                if (guard != null) println("CRAFTPLAN_REAL_ROOM_20GB_PHASE source_room")
                guard?.checkpoint(seedArchive.length())
                seedArchive.inputStream().use {
                    regular.restoreZip64CleanCandidate(guard?.input(it) ?: it)
                }
                Files.delete(seedArchive.toPath())
                var mediaReads = 0
                for (space in listOf(listOf(0L), listOf(Long.MAX_VALUE, 0L))) {
                    var checks = 0
                    val unavailable = source.backupStore(db, imports, available = { space[checks++] },
                        verify = { _, _ -> mediaReads++ })
                    val failure = runCatching { unavailable.exportZip64CandidateToPrivateStage() }.exceptionOrNull()
                    assertTrue(failure.toString(), failure is PhotoSpaceUnavailable)
                    assertEquals(space.size, checks)
                    assertEquals(0, mediaReads)
                    assertFalse(source.hasPrivateBackupStage())
                    assertEquals(documents.size, imports.list().confirmed.size)
                }
                if (guard != null) println("CRAFTPLAN_REAL_ROOM_20GB_PHASE export_room")
                regular.exportZip64CandidateToPrivateStage().also { file ->
                    exportedCut = PortableBackupArchive.readZip64Candidate(file) { _, _ -> guard?.checkpoint() }
                    assertEquals(cut.nodes.associateBy { it.id }, exportedCut!!.nodes.associateBy { it.id })
                    assertEquals(cut.documents.associate { it.head.documentId to it.head.revisionId },
                        exportedCut!!.documents.associate { it.head.documentId to it.head.revisionId })
                }
            }
        } else seedArchive
        val size = archive.length()
        assertTrue(size > lower && size < upper)
        if (!nearClassicLimit && !aboveClassicLimit) java.io.RandomAccessFile(archive, "r").use {
            it.seek(size - 42)
            assertEquals(0x504b0607, it.readInt())
        }
        if (saveViaPicker) {
            val receipt = saveWideBackupToSystemDocument(context, archive)
            assertEquals(size, receipt.bytes)
            println("CRAFTPLAN_WIDE_TABLET_SAVED bytes=$size photos=$count sha256=${receipt.sha256}")
            return@isolated
        }
        val target = newBackupTarget()
        if (aboveClassicLimit) {
            target.withDatabase { db ->
                val (_, imports) = target.organizedImports(db)
                val control = PortableBackupRestoreControl()
                val error = runCatching {
                    target.backupStore(db, imports).restoreFromDocument(control) { archive.inputStream() }
                }.exceptionOrNull()
                assertTrue(error.toString(), error is BackupArchiveTooLarge)
                assertFalse(control.progress.value.validating)
                assertFalse(db.backupCatalog().hasNonSyntheticWork())
                assertFalse(target.hasRestoredMedia())
                assertTrue(target.restoreStageNames().isEmpty())
            }
            println("CRAFTPLAN_CLASSIC_LIMIT_REJECTED bytes=$size photos=$count")
            return@isolated
        }
        suspend fun restoreVia(document: android.net.Uri?): BackupCut = target.withDatabase { db ->
            val (_, imports) = target.organizedImports(db)
            assertFalse(db.backupCatalog().hasNonSyntheticWork())
            val backup = target.backupStore(db, imports, wideGuard = guard)
            if (integratedCandidate) {
                val restored = PortableBackupAndroidDocuments(context).restoreOrganizationTrashCandidateFromDocument(
                    backup, checkNotNull(document), PortableBackupRestoreControl(), recordOutcome = true)
                val proof = checkNotNull(backup.directRestoreResult())
                assertEquals(1, proof.committed)
                assertEquals(restored.backupId, proof.backupId)
                assertEquals(restored.snapshotCutId, proof.snapshotCutId)
                restored
            } else if (nearClassicLimit) {
                val control = PortableBackupRestoreControl()
                if (document == null) backup.restoreFromDocument(control) { archive.inputStream() }
                else PortableBackupAndroidDocuments(context).restoreFromDocument(backup, document, control)
            } else if (document == null) {
                archive.inputStream().use { backup.restoreZip64CleanCandidate(it) }
            } else if (guard != null) {
                guard.checkpoint(size)
                withContext(Dispatchers.IO) {
                    backup.restoreZip64CandidateFromDocument {
                        guard.input(checkNotNull(context.contentResolver.openInputStream(document)))
                    }
                }
            } else {
                PortableBackupAndroidDocuments(context).restoreZip64CandidateFromDocument(backup, document)
            }
        }
        val restored = when {
            twentyGb || realRoomExport -> {
                var passed: BackupCut? = null
                if (guard != null) println("CRAFTPLAN_REAL_ROOM_20GB_PHASE android_save")
                val receipt = saveWideBackupToSystemDocument(context, archive, guard) { savedDocument ->
                    // Read back first, then free only our own private generation.
                    // Restore uses the same local SAF document that passed SHA read-back.
                    Files.delete(archive.toPath())
                    if (guard != null) println("CRAFTPLAN_REAL_ROOM_20GB_PHASE restore_room")
                    passed = restoreVia(savedDocument)
                }
                assertEquals(size, receipt.bytes)
                val label = when {
                    guard != null -> "CRAFTPLAN_REAL_ROOM_20GB_SAVED"
                    realRoomExport -> "CRAFTPLAN_REAL_ROOM_WIDE"
                    else -> "CRAFTPLAN_TWENTY_GB_SAVED"
                }
                println("$label bytes=$size sha256=${receipt.sha256}")
                checkNotNull(passed)
            }
            viaPicker -> withWideBackupFromSystemPicker(context, archive, ::restoreVia)
            else -> restoreVia(null)
        }
        assertEquals((exportedCut ?: cut).snapshotCutId, restored.snapshotCutId)
        if (!twentyGb && !realRoomExport) assertEquals(size, archive.length())
        assertTrue(target.restoreStageNames().isEmpty())
        target.withDatabase { db ->
            val (organization, imports) = target.organizedImports(db)
            assertEquals(cut.nodes.associateBy { it.id }, organization.nodes().associateBy { it.id })
            assertEquals(documents.map { PhotoId(it.head.documentId) }.toSet(),
                imports.list().inOrganization(folder.id).toSet())
            for (document in documents) {
                currentCoroutineContext().ensureActive()
                guard?.checkpoint()
                val reopened = imports.open(PhotoId(document.head.documentId))
                assertFalse(reopened.recovered)
                assertEquals(DocumentVersion(document.head.storageGeneration, document.head.revisionId), reopened.version)
                assertEquals(hash, sha256(reopened.photoBytes))
                assertEquals(SnapshotCodec.decode(document.revisions.single().snapshot), reopened.snapshot)
                assertEquals(1L, db.documents().revisionCount(document.head.documentId))
            }
        }
        guard?.report()
        println("CRAFTPLAN_WIDE_TABLET_RESTORED classicBoundary=$nearClassicLimit bytes=$size photos=$count revisions=$count systemPicker=$viaPicker")
    }

    @Test
    fun portableBackupRestoresExactPhotosAndPlacementIntoSeparateCleanWorkspace() = isolated(allowIsolatedM2Tablet = true) {
        val loose = PhotoId(UUID.randomUUID().toString())
        val old = seedV2Photo(loose)
        lateinit var placed: PhotoId
        lateinit var destination: String
        lateinit var measured: DocumentSave
        val archive = withDatabase { db ->
            val (organization, imports) = organizedImports(db)
            val (customer, job) = organization.createJobWithCustomer(
                UUID.randomUUID().toString(), listOf("Cvičný", "Cvičná adresa", ""),
                UUID.randomUUID().toString(), "Záloha", "", "Podklad",
            )
            val folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER,
                job.id, "Složka", "", "")
            destination = folder.id
            val candidate = imports.receiveInto(photoBytes.inputStream(), null, PhotoQuality.FULL, folder.id)
            placed = candidate.photoId
            val photo = StoredPhoto.synthetic.copy(id = placed, mediaId = UUID.randomUUID())
            val opened = imports.confirm(candidate, photo)
            // The older fixture uses a fixed synthetic dimension ID. The
            // separate new photo is an independent document, not another revision.
            val exact = snapshot("1/3 in").dimensions.single().copy(id = UUID.randomUUID(), photoId = photo.id)
            measured = DocumentSave(opened.version, 2, opened.snapshot.copy(dimensions = listOf(exact)))
            assertEquals(measured.ack, imports.save(measured))
            assertEquals(3, organization.nodes().size)
            var inspected = false
            val rejected = backupStore(db, imports) { _, _ ->
                inspected = true
                throw InvalidPortableBackup("qa rejects a photo during export")
            }
            assertTrue(runCatching { rejected.exportToPrivateStage() }.exceptionOrNull() is InvalidPortableBackup)
            assertTrue(inspected)
            assertFalse(hasPrivateBackupStage())
            assertEquals(measured.snapshot, imports.open(placed).snapshot)
            val backup = backupStore(db, imports)
            backup.exportToPrivateStage().also { file ->
                assertTrue(file.isFile)
                assertTrue(file.inputStream().use { runCatching { backup.restoreClean(it) } }.exceptionOrNull()
                    is BackupTargetNotEmpty)
                assertEquals(customer.id, organization.nodes().first { node -> node.id == job.id }.parentId)
                assertEquals(measured.snapshot, imports.open(placed).snapshot)
            }
        }
        val target = newBackupTarget()
        target.withDatabase { db ->
            val (_, imports) = target.organizedImports(db)
            val backup = target.backupStore(db, imports)
            assertFalse(db.backupCatalog().hasNonSyntheticWork())
            val invalid = archive.readBytes().let { it.copyOf(it.size - 1) }
            assertTrue(runCatching { backup.restoreClean(invalid.inputStream()) }.exceptionOrNull() is InvalidPortableBackup)
            assertFalse(db.backupCatalog().hasNonSyntheticWork())
            val closeControl = PortableBackupRestoreControl()
            val closeError = IOException("QA provider fails on close")
            var closeCalls = 0
            val rejectedClose = runCatching {
                backup.restoreFromDocument(closeControl) {
                    object : java.io.FilterInputStream(archive.inputStream()) {
                        override fun close() {
                            closeCalls++
                            super.close()
                            throw closeError
                        }
                    }
                }
            }.exceptionOrNull()
            assertSame(closeError, rejectedClose)
            assertEquals(1, closeCalls)
            assertEquals(PortableBackupRestoreControl.Phase.PREPARING, closeControl.phase.value)
            assertFalse(db.backupCatalog().hasNonSyntheticWork())
            assertFalse(target.hasRestoredMedia())
            assertTrue(target.restoreStageNames().isEmpty())
            var earlyChecks = 0
            val noSpace = target.backupStore(db, imports, available = {
                earlyChecks++
                assertEquals(listOf("incoming.zip"), target.restoreStageNames())
                0L
            })
            val full = archive.inputStream().use { runCatching { noSpace.restoreClean(it) }.exceptionOrNull() }
            assertTrue(full.toString(), full is PhotoSpaceUnavailable)
            assertEquals(1, earlyChecks)
            assertFalse(db.backupCatalog().hasNonSyntheticWork())
            assertFalse(target.hasRestoredMedia())
            assertTrue(target.restoreStageNames().isEmpty())

            val stageChecks = mutableListOf<List<String>>()
            val outOfSpaceAtPublication = target.backupStore(db, imports, available = {
                stageChecks += target.restoreStageNames()
                if (stageChecks.size == 1) Long.MAX_VALUE else 0L
            })
            val laterFull = archive.inputStream().use {
                runCatching { outOfSpaceAtPublication.restoreClean(it) }.exceptionOrNull()
            }
            assertTrue(laterFull.toString(), laterFull is PhotoSpaceUnavailable)
            assertEquals(2, stageChecks.size)
            assertEquals(listOf("incoming.zip"), stageChecks.first())
            assertEquals(2, stageChecks.last().size)
            assertFalse("incoming.zip" in stageChecks.last())
            assertFalse(db.backupCatalog().hasNonSyntheticWork())
            assertFalse(target.hasRestoredMedia())
            assertTrue(target.restoreStageNames().isEmpty())
            var verified = 0
            val interrupted = target.backupStore(db, imports) { photo, bytes ->
                if (++verified == 2) throw kotlinx.coroutines.CancellationException("QA interrupts staging")
                previewJpeg(ImportCandidate(photo.id, photo.sha256), bytes, photo).bitmap.recycle()
            }
            val interruption = archive.inputStream().use {
                runCatching { interrupted.restoreZip64CleanCandidate(it) }.exceptionOrNull()
            }
            assertTrue(interruption is kotlinx.coroutines.CancellationException)
            assertEquals(2, verified)
            assertFalse(db.backupCatalog().hasNonSyntheticWork())
            assertFalse(target.hasRestoredMedia())
            assertTrue(target.restoreStageNames().isEmpty())
            val control = PortableBackupRestoreControl()
            var checks = 0
            val stoppedBeforePublication = target.backupStore(db, imports, available = {
                if (++checks == 2) assertTrue(control.requestCancellation())
                Long.MAX_VALUE
            })
            val stopped = archive.inputStream().use {
                runCatching { stoppedBeforePublication.restoreClean(it, control) }.exceptionOrNull()
            }
            assertTrue(stopped is BackupRestoreCancelled)
            assertEquals(2, checks)
            assertFalse(db.backupCatalog().hasNonSyntheticWork())
            assertFalse(target.hasRestoredMedia())
            assertTrue(target.restoreStageNames().isEmpty())
            db.command("""CREATE TRIGGER reject_backup_placement BEFORE INSERT ON photo_placement
                BEGIN SELECT RAISE(ABORT, 'qa rejects restored placement'); END""")
            val failure = archive.inputStream().use { runCatching { backup.restoreClean(it) } }.exceptionOrNull()
            assertTrue(failure.toString(), generateSequence(failure) { it.cause }
                .any { it is SQLiteException && it.message.orEmpty().contains("qa rejects restored placement") })
            assertFalse(db.backupCatalog().hasNonSyntheticWork())
            assertFalse(target.hasRestoredMedia())
            db.command("DROP TRIGGER reject_backup_placement")
            val completing = PortableBackupRestoreControl()
            val restored = backup.restoreFromDocument(completing) { archive.inputStream() }
            assertEquals(PortableBackupRestoreControl.Phase.FINALIZING, completing.phase.value)
            assertFalse(completing.requestCancellation())
            assertEquals(3, restored.nodes.size)
            assertEquals(setOf(loose.name, placed.name), restored.documents.map { it.head.documentId }.toSet())
        }
        target.withDatabase { db ->
            val (organization, imports) = target.organizedImports(db)
            assertEquals(listOf(loose), imports.list().inOrganization(null))
            assertEquals(listOf(placed), imports.list().inOrganization(destination))
            assertEquals(3, organization.nodes().size)
            for ((id, saved) in listOf(loose to old, placed to measured)) {
                val reopened = imports.open(id)
                assertFalse(reopened.recovered)
                assertEquals(saved.version, reopened.version)
                assertEquals(saved.snapshot, reopened.snapshot)
                assertArrayEquals(photoBytes, reopened.photoBytes)
            }
            assertEquals(2L, db.documents().revisionCount(placed.name))
        }
    }

    @Test
    fun invalidV1SchemaFailsMigrationWithoutDestructiveRecreation() = isolated {
        val (a, b) = seedV1()
        BundledSQLiteDriver().open(dbFile.absolutePath).use {
            it.execute("DROP INDEX index_document_revision_saveOperationId")
        }
        withDatabase { db ->
            val failure = runCatching { repository(db).open() }.exceptionOrNull()
            assertTrue(failure.toString(), generateSequence(failure) { it.cause }
                .any { it is IllegalStateException && it.message.orEmpty().contains("document_revision") })
        }
        BundledSQLiteDriver().open(dbFile.absolutePath).use { db ->
            assertEquals("ok", db.scalar("PRAGMA integrity_check"))
            assertEquals("1", db.scalar("PRAGMA user_version"))
            assertEquals("0", db.scalar("SELECT count(*) FROM sqlite_master WHERE name='photo_import'"))
            db.prepare("SELECT revisionId, previousRevisionId, storageGeneration FROM document_head").use {
                assertTrue(it.step())
                assertEquals(b.targetId, it.getText(0))
                assertEquals(a.targetId, it.getText(1))
                assertEquals(b.base.storageGeneration, it.getText(2))
                assertFalse(it.step())
            }
            assertEquals("2", db.scalar("SELECT count(*) FROM document_revision"))
            for (saved in listOf(a, b)) {
                db.prepare("SELECT snapshot, snapshotDigest, revisionId FROM document_revision WHERE saveOperationId = ?").use {
                    it.bindText(1, saved.operationId)
                    assertTrue(it.step())
                    assertEquals(saved.targetId, it.getText(2))
                    assertEquals(it.getText(1), sha256(it.getBlob(0)))
                    assertArrayEquals(SnapshotCodec.encode(saved.snapshot), it.getBlob(0))
                    assertFalse(it.step())
                }
            }
            assertArrayEquals(photoBytes, photoStore.readAndSync())
        }
    }

    @Test
    fun candidateOrganizationOnlyRestoreLeavesNoMediaJournal() = isolated(allowIsolatedM2Tablet = true) {
        val id = UUID.randomUUID().toString()
        val node = OrganizationNode(id, null, OrganizationKind.CUSTOMER.code, "Cvičný", "", "", 1)
        val cut = BackupCut(UUID.randomUUID().toString(), UUID.randomUUID().toString(), listOf(node), emptyList())
        val archive = createWideFixture()
        PortableBackupArchive.writeZip64Candidate(archive, cut) { error("Does not contain media") }
        val target = newBackupTarget()
        var observed = false
        target.withDatabase { db ->
            val (organization, imports) = target.organizedImports(db)
            val backup = target.backupStore(db, imports, publication = { phase ->
                assertEquals(PortableBackupStore.CandidatePublicationPoint.AFTER_DATABASE_COMMIT, phase)
                assertNull(target.restoreJournal().read())
                observed = true
            })
            archive.inputStream().use { backup.restoreZip64CleanCandidate(it) }
            backup.reconcileZip64CandidatePublication()
            assertEquals(node, organization.nodes().single())
            assertNull(target.restoreJournal().read())
        }
        assertTrue(observed)
    }

    /** The runner must die at the actual Room publication boundary. Only the
     * disposable tablet package may run this, never the product package. */
    @Test
    fun directRestoreReceiptMigrationKeepsV15PhotoAndStartsWithNoReceipt() =
        isolated(allowStandardM2Tablet = true, timeoutMs = 45_000) {
            val id = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(id, schemaVersion = 15)
            withDatabase { db ->
                val (_, imports) = organizedImports(db)
                val reopened = imports.open(id)
                assertEquals(original.targetId, reopened.version.revisionId)
                assertEquals(original.snapshot, reopened.snapshot)
                assertArrayEquals(photoBytes, reopened.photoBytes)
                assertNull(backupStore(db, imports).directRestoreResult())
                db.useWriterConnection { writer ->
                    writer.usePrepared("PRAGMA user_version") {
                        assertTrue(it.step())
                        assertEquals(DOCUMENT_DATABASE_VERSION.toLong(), it.getLong(0))
                    }
                    writer.usePrepared("PRAGMA foreign_key_check") { assertFalse(it.step()) }
                }
            }
        }

    @Test
    fun legacyV16ReceiptIsNotConfirmationAndOldPhotoSurvives() =
        isolated(allowStandardM2Tablet = true, timeoutMs = 45_000) {
            val photo = PhotoId(UUID.randomUUID().toString())
            val original = seedV2Photo(photo, schemaVersion = 16)
            BundledSQLiteDriver().open(dbFile.absolutePath).use { sql ->
                sql.prepare("INSERT INTO backup_direct_restore_receipt VALUES (1, ?, ?, ?, 1, 1, 1)").use {
                    for (n in 1..3) it.bindText(n, UUID.randomUUID().toString())
                    assertFalse(it.step())
                }
            }
            withDatabase { db ->
                val (_, imports) = organizedImports(db)
                val backup = backupStore(db, imports)
                assertTrue(runCatching { backup.directRestoreResult() }.exceptionOrNull()
                    is BackupDirectRestoreNeedsReview)
                assertEquals(1, db.backupDirectRestoreReceipts().rows().size)
                assertTrue(db.backupDirectRestoreReceipts().evidenceRows().isEmpty())
                val reopened = imports.open(photo)
                assertEquals(original.targetId, reopened.version.revisionId)
                assertEquals(original.snapshot, reopened.snapshot)
                assertArrayEquals(photoBytes, reopened.photoBytes)
            }
        }

    @Test
    fun directRestoreReceiptDistinguishesRollbackAndCommittedMetadataWithoutMedia() =
        isolated(allowStandardM2Tablet = true, timeoutMs = 45_000) {
            val archive = withDatabase { db ->
                val (organization, imports) = organizedImports(db)
                organization.createJobWithCustomer(UUID.randomUUID().toString(), listOf("Cvičný", "", ""),
                    UUID.randomUUID().toString(), "Zkouška bez fotek", "", "")
                backupStore(db, imports).exportToPrivateStage()
            }
            val cut = PortableBackupArchive.read(archive)
            assertTrue(cut.documents.isEmpty())
            assertEquals(2, cut.nodes.size)
            try {
                for (commit in listOf(false, true)) {
                    val target = newBackupTarget()
                    val stop = IOException("QA interrupted resulting confirmation")
                    target.withDatabase { db ->
                        val (_, imports) = target.organizedImports(db)
                        val backup = target.backupStore(db, imports, publication = { point ->
                            val expected = if (commit) PortableBackupStore.CandidatePublicationPoint.AFTER_DATABASE_COMMIT
                                else PortableBackupStore.CandidatePublicationPoint.BEFORE_DIRECT_RESTORE_COMMIT
                            if (point == expected) throw stop
                        })
                        val failure = runCatching {
                            backup.restoreOrganizationTrashCandidateFromDocument(PortableBackupRestoreControl(),
                                recordOutcome = true) { archive.inputStream() }
                        }.exceptionOrNull()
                        if (commit) assertSame(stop, (failure as BackupPublicationUncertain).cause)
                        else assertSame(stop, failure)
                    }
                    target.withDatabase { db ->
                        val (organization, imports) = target.organizedImports(db)
                        val backup = target.backupStore(db, imports)
                        assertNull(target.restoreJournal().read())
                        val result = checkNotNull(backup.directRestoreResult())
                        assertEquals(cut.backupId, result.backupId)
                        assertEquals(cut.snapshotCutId, result.snapshotCutId)
                        assertEquals(0, result.photos)
                        assertEquals(if (commit) 1 else 0, result.committed)
                        assertEquals(if (commit) cut.nodes.map { it.id }.toSet() else emptySet<String>(),
                            organization.nodes().map { it.id }.toSet())
                        assertTrue(runCatching {
                            backup.acknowledgeDirectRestore(result.copy(operationId = UUID.randomUUID().toString()))
                        }.exceptionOrNull() is BackupDirectRestoreNeedsReview)
                        assertEquals(result, backup.directRestoreResult())
                        // A plausible but unrelated local claim cannot overwrite the evidence.
                        db.useWriterConnection { writer ->
                            writer.usePrepared("UPDATE backup_direct_restore_receipt SET photos = 1 WHERE slot = 1") {
                                it.step()
                            }
                        }
                        assertTrue(runCatching { backup.directRestoreResult() }.exceptionOrNull()
                            is BackupDirectRestoreNeedsReview)
                        assertTrue(runCatching { backup.acknowledgeDirectRestore(result) }.exceptionOrNull()
                            is BackupDirectRestoreNeedsReview)
                        assertEquals(if (commit) cut.nodes.map { it.id }.toSet() else emptySet<String>(),
                            organization.nodes().map { it.id }.toSet())
                        db.useWriterConnection { writer ->
                            writer.usePrepared("UPDATE backup_direct_restore_receipt SET photos = 0 WHERE slot = 1") {
                                it.step()
                            }
                        }
                        assertEquals(result, backup.directRestoreResult())
                        assertTrue(runCatching {
                            backup.restoreOrganizationTrashCandidateFromDocument(PortableBackupRestoreControl(),
                                recordOutcome = true) { error("An unread result must prevent re-reading") }
                        }.exceptionOrNull() is BackupDirectRestoreNeedsReview)
                        backup.acknowledgeDirectRestore(result)
                        assertNull(backup.directRestoreResult())
                        assertFalse(target.hasRestoredMedia())
                    }
                }
            } finally { check(archive.delete()) }
        }

    @Test
    fun killCandidateRestoreProducer(): Unit = killDirectRestoreFixture(standard = false)

    @Test
    fun killStandardDirectRestoreFixture(): Unit = killDirectRestoreFixture(standard = true)

    @Test
    fun killStandardDirectRestoreWithReceipt(): Unit = killDirectRestoreFixture(standard = true, receipt = true)

    private fun killDirectRestoreFixture(standard: Boolean, receipt: Boolean = false): Unit = runBlocking {
        val (root, phase) = if (standard) standardDirectRestoreRoot(create = true, receipt = receipt)
            else candidateKillRoot(create = true)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testContext = InstrumentationRegistry.getInstrumentation().context
        val source = Fixture(context, testContext, File(root, "source").apply { check(mkdir()) })
        val target = Fixture(context, testContext, File(root, "target").apply { check(mkdir()) })
        val id = PhotoId(UUID.randomUUID().toString())
        val saved = source.seedV2Photo(id)
        val archive = source.withDatabase { db ->
            val (_, imports) = source.organizedImports(db)
            source.backupStore(db, imports).exportToPrivateStage()
        }
        check(archive.renameTo(File(root, "fixture.zip")))
        File(root, "foreign-sentinel").writeText("preserve")
        File(root, "expected").writeText(listOf(id.name, saved.targetId).joinToString("\n"))
        syncPrivateDirectory(root)
        target.withDatabase { db ->
            val (_, imports) = target.organizedImports(db)
            val backup = target.backupStore(db, imports, publication = { point ->
                val expected = if (phase == "after") PortableBackupStore.CandidatePublicationPoint.AFTER_DATABASE_COMMIT
                    else if (receipt) PortableBackupStore.CandidatePublicationPoint.BEFORE_DIRECT_RESTORE_COMMIT
                    else PortableBackupStore.CandidatePublicationPoint.AFTER_MEDIA_RENAME
                if (point == expected) {
                    checkNotNull(target.restoreJournal().read())
                    File(root, "kill-ready").outputStream().use { out ->
                        out.write("$phase ${android.os.Process.myPid()}".toByteArray())
                        out.fd.sync()
                    }
                    syncPrivateDirectory(root)
                    android.os.Process.killProcess(android.os.Process.myPid())
                    Thread.sleep(2_000)
                    error("Process kill did not terminate the isolated test runner")
                }
            })
            val fixture = File(root, "fixture.zip")
            if (standard) {
                backup.restoreOrganizationTrashCandidateFromDocument(PortableBackupRestoreControl(),
                    recordOutcome = receipt) { fixture.inputStream() }
            } else fixture.inputStream().use { backup.restoreZip64CleanCandidate(it) }
        }
        error("Restore did not reach the crash checkpoint")
    }

    @Test
    fun verifyCandidateRestoreAfterKill(): Unit = verifyDirectRestoreFixture(standard = false)

    @Test
    fun verifyStandardDirectRestoreFixtureAfterKill(): Unit = verifyDirectRestoreFixture(standard = true)

    @Test
    fun verifyStandardDirectRestoreWithReceiptAfterKill(): Unit =
        verifyDirectRestoreFixture(standard = true, receipt = true)

    @Test
    fun verifyStandardDirectRestoreDialogAfterKill(): Unit =
        verifyDirectRestoreFixture(standard = true, receipt = true, dialog = true)

    private fun verifyDirectRestoreFixture(standard: Boolean, receipt: Boolean = false, dialog: Boolean = false): Unit = runBlocking {
        val (root, phase) = if (standard) standardDirectRestoreRoot(create = false, receipt = receipt)
            else candidateKillRoot(create = false)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = Fixture(instrumentation.targetContext, instrumentation.context, File(root, "target"))
        try {
            val (writtenPhase, previousPid) = File(root, "kill-ready").readText().split(" ")
            assertEquals(phase, writtenPhase)
            assertNotEquals(previousPid.toInt(), android.os.Process.myPid())
            val (rawId, revisionId) = File(root, "expected").readLines()
            val id = PhotoId(rawId)
            val archived = File(root, "fixture.zip")
            val archiveHash = sha256(archived.readBytes())
            val pending = checkNotNull(target.restoreJournal().read())
            val media = pending.media.single()
            assertEquals(rawId, media.documentId)
            assertTrue(File(target.dbFile.parentFile, media.canonicalName).isFile)
            target.withDatabase { db ->
                val (_, imports) = target.organizedImports(db)
                val backup = target.backupStore(db, imports)
                assertEquals(phase == "after", db.backupCatalog().hasNonSyntheticWork())
                val startup = PortableBackupStartup { backup.reconcileZip64CandidatePublication() }
                startup.ensureReady()
                assertNull(target.restoreJournal().read())
                assertEquals(phase == "after", File(target.dbFile.parentFile, media.canonicalName).isFile)
                if (receipt) {
                    val cut = PortableBackupArchive.read(archived)
                    val result = checkNotNull(backup.directRestoreResult())
                    assertEquals(if (phase == "after") 1 else 0, result.committed)
                    assertEquals(cut.backupId, result.backupId)
                    assertEquals(cut.snapshotCutId, result.snapshotCutId)
                    assertEquals(1, result.photos)
                    if (dialog) checkRestartedDirectRestoreDialog(backup, confirmed = phase == "after")
                    else backup.acknowledgeDirectRestore(result)
                    assertNull(backup.directRestoreResult())
                }
                if (phase == "before") {
                    assertFalse(db.backupCatalog().hasNonSyntheticWork())
                    archived.inputStream().use { backup.restoreZip64CleanCandidate(it) }
                }
            }
            target.withDatabase { db ->
                val (_, imports) = target.organizedImports(db)
                val reopened = imports.open(id)
                assertEquals(revisionId, reopened.version.revisionId)
                assertEquals(media.sha256, sha256(reopened.photoBytes))
                assertEquals(1L, db.documents().revisionCount(rawId))
            }
            assertEquals("preserve", File(root, "foreign-sentinel").readText())
            assertEquals(archiveHash, sha256(archived.readBytes()))
            println("CRAFTPLAN_CANDIDATE_KILL_OK phase=$phase producer=$previousPid verifier=${android.os.Process.myPid()}")
        } finally {
            check(root.deleteRecursively())
        }
    }

    private fun standardDirectRestoreRoot(create: Boolean, receipt: Boolean): Pair<File, String> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        check(BuildConfig.DEBUG && !BuildConfig.ENABLE_STRESS_TOOLS && Build.MODEL == "SM-X936B" &&
            context.packageName == "cz.craftplan.app.m2standardqa" &&
            args.getString("craftplanStandardTabletQa") == "true" &&
            args.getString("craftplanDirectRestoreRestartQa") == "true")
        val nonce = checkNotNull(args.getString("craftplanStandardRestartNonce"))
        check(nonce.matches(Regex("[a-f0-9]{32}")))
        val phase = checkNotNull(args.getString("craftplanStandardRestartPhase"))
        check(phase in setOf("before", "after"))
        val case = if (receipt) "receipt" else "baseline"
        val root = File(context.cacheDir, "standard-direct-restore-$case-$phase-$nonce")
        check(if (create) root.mkdir() else Files.isDirectory(root.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        syncPrivateDirectory(context.cacheDir)
        return root to phase
    }

    /** Copy crash checks require the same isolated physical device as clean restore QA. */
    @Test
    fun killCandidateCopyProducer(): Unit = runBlocking {
        check(InstrumentationRegistry.getArguments().getString("craftplanCandidateCopyKillQa") == "true")
        val (root, phase) = candidateKillRoot(create = true)
        val inst = InstrumentationRegistry.getInstrumentation()
        val target = Fixture(inst.targetContext, inst.context, File(root, "target").apply { check(mkdir()) })
        val id = PhotoId(UUID.randomUUID().toString())
        val saved = target.seedV2Photo(id)
        val useTouch = InstrumentationRegistry.getArguments().getString("craftplanCopyTouchQa") == "true"
        val treeCase = InstrumentationRegistry.getArguments().getString("craftplanOrganizationTrashCopyQa") == "true"
        val historyCase = InstrumentationRegistry.getArguments().getString("craftplanV6CopyKillQa") == "true"
        check(!treeCase || useTouch)
        check(!historyCase || (useTouch && !treeCase))
        val checkpoint = PortableBackupCopyAttempt(root, ::syncPrivateDirectory)
        val operation = UUID.randomUUID()
        File(root, "expected").writeText(listOf(id.name, saved.targetId,
            if (useTouch) "touch" else operation.toString()).joinToString("\n"))
        syncPrivateDirectory(root)
        target.withDatabase { db ->
            val (organization, imports) = target.organizedImports(db, guardTreeTrash = treeCase)
            if (treeCase) {
                val (_, job) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                    listOf("Cvičný restart", "", ""), UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
                val folder = organization.create(UUID.randomUUID().toString(), OrganizationKind.FOLDER, job.id,
                    "Cvičná podsložka", "", "")
                organization.moveConfirmedPhotos(mapOf(id to null), folder.id)
                val tree = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                    db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                    { !imports.hasBackupDrafts() }, { syncPrivateDirectory(target.backupDirectoryForTest()) })
                val markers = listOf(tree.put(folder, UUID.randomUUID(), 1), tree.put(job, UUID.randomUUID(), 2))
                File(root, "expected-tree").outputStream().use { out ->
                    out.write(markers.joinToString("\n") {
                        listOf(it.rootId, it.originalParentId, it.token, it.trashedAt.toString()).joinToString(" ")
                    }.toByteArray())
                    out.fd.sync()
                }
                syncPrivateDirectory(root)
            }
            val backup = target.backupStore(db, imports, organizationTrashCopyFixture = treeCase,
                copyHistoryFixture = historyCase, publication = { point ->
                val expected = if (phase == "before") PortableBackupStore.CandidatePublicationPoint.AFTER_MEDIA_RENAME
                    else PortableBackupStore.CandidatePublicationPoint.AFTER_DATABASE_COMMIT
                if (point == expected) {
                    checkNotNull(PortableBackupRestoreJournal(target.backupDirectoryForTest(),
                        ::syncPrivateDirectory, PortableBackupRestoreJournal.Mode.COPY).read())
                    if (useTouch) checkNotNull(checkpoint.read())
                    File(root, "kill-ready").outputStream().use { out ->
                        out.write("$phase ${android.os.Process.myPid()}".toByteArray())
                        out.fd.sync()
                    }
                    syncPrivateDirectory(root)
                    android.os.Process.killProcess(android.os.Process.myPid())
                    Thread.sleep(2_000)
                    error("Process kill did not terminate the isolated test runner")
                }
            })
            val zip = when {
                historyCase -> {
                    val source = Fixture(inst.targetContext, inst.context, File(root, "origin").apply { check(mkdir()) })
                    val carrier = Fixture(inst.targetContext, inst.context, File(root, "carrier").apply { check(mkdir()) })
                    val photo = PhotoId(UUID.randomUUID().toString())
                    source.seedV2Photo(photo)
                    val native = source.withDatabase { sourceDb ->
                        val (organize, sourceImports) = source.organizedImports(sourceDb)
                        val (_, job) = organize.createJobWithCustomer(UUID.randomUUID().toString(),
                            listOf("Cvičný restart", "", ""), UUID.randomUUID().toString(), "Cvičné", "", "")
                        val copy = source.copyStore(sourceDb)
                        val sourceOperation = UUID.randomUUID()
                        copy.reserve(copy.pin(sourceOperation, mapOf(photo to null), job.id))
                        copy.resume(sourceOperation)
                        source.backupStore(sourceDb, sourceImports).exportZip64CandidateToPrivateStage()
                    }
                    try {
                        carrier.withDatabase { carrierDb ->
                            val (_, carrierImports) = carrier.organizedImports(carrierDb)
                            val carrierStore = carrier.backupStore(carrierDb, carrierImports, copyHistoryFixture = true)
                            val importedOperation = UUID.randomUUID()
                            carrierStore.publishZip64CopyCandidate(importedOperation,
                                carrierStore.prepareZip64CopyCandidate { native.inputStream() })
                            val archived = checkNotNull(carrierStore.findImportedCopyHistoryForFixture(importedOperation)).audit.single()
                            val copiedPhoto = PhotoId(checkNotNull(archived.links.single().localTargetId))
                            carrier.trashStore(carrierDb).trash(mapOf(copiedPhoto to PhotoTrashLocation(archived.localDestinationId)),
                                UUID.randomUUID(), 1)
                            carrierStore.exportOrganizationTrashCandidateToPrivateStage(includeTrash = false)
                        }
                    } finally { check(native.delete()) }
                }
                treeCase -> backup.exportOrganizationTrashCandidateToPrivateStage()
                else -> backup.exportZip64CandidateToPrivateStage()
            }
            val fixtureZip = File(root, "fixture.zip")
            check(zip.renameTo(fixtureZip))
            if (useTouch) {
                val storage = DocumentStorage(target.repository(db), imports, organization, backup,
                    backupStartup = PortableBackupStartup { backup.reconcileZip64CandidatePublication() })
                exerciseWideBackupCopyTouch(storage, checkpoint, fixtureZip, expectedTreeTrash = treeCase,
                    expectedCounts = if (historyCase) listOf(1, 1, 0, 1, 1) else null,
                    expectedWithoutTrash = historyCase) {
                    error("Import result became visible before the expected process crash")
                }
            } else {
                backup.publishZip64CopyCandidate(operation,
                    backup.prepareZip64CopyCandidate { fixtureZip.inputStream() })
            }
        }
        error("Copy did not reach the crash checkpoint")
    }

    @Test
    fun verifyCandidateCopyAfterKill(): Unit = runBlocking {
        check(InstrumentationRegistry.getArguments().getString("craftplanCandidateCopyKillQa") == "true")
        val (root, phase) = candidateKillRoot(create = false)
        val inst = InstrumentationRegistry.getInstrumentation()
        val target = Fixture(inst.targetContext, inst.context, File(root, "target"))
        try {
            val treeCase = InstrumentationRegistry.getArguments().getString("craftplanOrganizationTrashCopyQa") == "true"
            val historyCase = InstrumentationRegistry.getArguments().getString("craftplanV6CopyKillQa") == "true"
            val expectedTree = File(root, "expected-tree")
            assertEquals(treeCase, expectedTree.isFile)
            val originalMarkers = if (!treeCase) emptyList() else expectedTree.readLines().map { line ->
                val (rootId, parentId, token, trashedAt) = line.split(' ')
                OrganizationTrashMarker(rootId, parentId, token, trashedAt.toLong())
            }
            val (writtenPhase, previousPid) = File(root, "kill-ready").readText().split(" ")
            assertEquals(phase, writtenPhase)
            assertNotEquals(previousPid.toInt(), android.os.Process.myPid())
            val (originalId, originalRevision, expectedOperation) = File(root, "expected").readLines()
            val useTouch = InstrumentationRegistry.getArguments().getString("craftplanCopyTouchQa") == "true"
            val checkpoint = PortableBackupCopyAttempt(root, ::syncPrivateDirectory)
            assertEquals(expectedOperation == "touch", useTouch)
            val uiAttempt = if (useTouch) checkNotNull(checkpoint.read()) else null
            val operation = uiAttempt?.id ?: UUID.fromString(expectedOperation)
            val old = PhotoId(originalId)
            val archive = File(root, "fixture.zip")
            val archiveHash = sha256(archive.readBytes())
            val archiveHistory = if (historyCase) PortableBackupArchive.readImportedHistoryCandidate(archive).also {
                assertFalse(it.cut.includesTrash)
            }.history.single() else null
            if (uiAttempt != null) assertEquals(archiveHash, uiAttempt.archiveSha256)
            val journal = PortableBackupRestoreJournal(target.backupDirectoryForTest(),
                ::syncPrivateDirectory, PortableBackupRestoreJournal.Mode.COPY)
            val record = checkNotNull(journal.read()).media.single()
            val copy = PhotoId(record.documentId)
            assertNotEquals(old, copy)
            val copyFile = File(target.backupDirectoryForTest(), record.canonicalName)
            assertTrue(copyFile.isFile)
            val committed = phase == "after"
            target.withDatabase { db ->
                val (organization, imports) = target.organizedImports(db, guardTreeTrash = treeCase)
                val backup = target.backupStore(db, imports, organizationTrashCopyFixture = treeCase,
                    copyHistoryFixture = historyCase)
                suspend fun verifyVisibleState() {
                    if (treeCase) {
                        val markers = db.organizationTreeTrash().all()
                        assertTrue(markers.containsAll(originalMarkers))
                        assertEquals(if (committed) 4 else 2, markers.size)
                        assertEquals(if (committed) 6 else 3, db.organization().nodes().size)
                        assertTrue(imports.list().confirmed.isEmpty())
                        assertEquals(originalMarkers.first().rootId, organization.placement(old))
                    } else {
                        assertEquals(if (committed) setOf(old, copy) else setOf(old), imports.list().confirmed.toSet())
                    }
                }
                assertEquals(committed, db.photoImports().exists(copy.name))
                val startup = PortableBackupStartup { backup.reconcileZip64CandidatePublication() }
                if (useTouch) {
                    val storage = DocumentStorage(target.repository(db), imports, organization, backup,
                        backupStartup = startup)
                    exerciseWideBackupCopyTouch(storage, checkpoint, archive = null, restartedWithCommit = committed,
                        expectedTreeTrash = treeCase, expectedCounts = if (historyCase) listOf(1, 1, 0, 1, 1) else null,
                        expectedWithoutTrash = historyCase) {
                        assertNull(journal.read())
                        verifyVisibleState()
                        assertEquals(committed, backup.findZip64CopyReceipt(operation) != null)
                    }
                    assertNull(checkpoint.read())
                } else startup.ensureReady()
                assertNull(journal.read())
                assertEquals(committed, copyFile.isFile)
                verifyVisibleState()
                val originalHead = checkNotNull(db.documents().head(old.name))
                assertEquals(originalRevision, originalHead.revisionId)
                val original = SnapshotCodec.decode(checkNotNull(db.documents().revision(originalRevision)).snapshot)
                assertEquals(record.sha256, sha256(File(target.backupDirectoryForTest(),
                    original.photo.mediaFileName()).readBytes()))
                val receipt = backup.findZip64CopyReceipt(operation)
                assertEquals(committed, receipt != null)
                if (historyCase) {
                    val dao = db.backupImportHistory()
                    assertFalse(dao.hasHistory())
                    assertEquals(if (committed) 1L else 0L, dao.archivedCount())
                    assertEquals(if (committed) 2 else 0, db.organization().nodes().size)
                    assertTrue(db.photoTrash().all().isEmpty())
                    assertTrue(db.photoCopies().completed().isEmpty())
                    if (committed) {
                        val binding = dao.archivedBindings().single()
                        val history = ImportedCopyHistoryCodec.decode(checkNotNull(dao.archivedEvidence(binding.operationId)),
                            UUID.fromString(binding.operationId), binding.archiveSha256)
                        val expected = checkNotNull(archiveHistory)
                        assertEquals(expected.audit.single().archiveOperation, history.audit.single().archiveOperation)
                        assertEquals(expected.omittedArchiveTargets, history.omittedArchiveTargets)
                        assertEquals(copy.name, history.audit.single().links.single().localSourceId)
                        assertNull(history.audit.single().links.single().localTargetId)
                        assertEquals(receipt, backup.publishZip64CopyCandidate(operation,
                            backup.prepareZip64CopyCandidate { archive.inputStream() }))
                        assertEquals(1L, dao.archivedCount())
                        verifyVisibleState()
                    }
                }
                if (committed) {
                    assertEquals(BackupCopyReceipt(operation.toString(), archiveHash, 1,
                        if (treeCase) 3 else if (historyCase) 2 else 0), receipt)
                    if (!useTouch) assertEquals(receipt, backup.publishZip64CopyCandidate(operation,
                        backup.prepareZip64CopyCandidate { archive.inputStream() }))
                    if (treeCase) {
                        val tree = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                            db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                            { !imports.hasBackupDrafts() }, { syncPrivateDirectory(target.backupDirectoryForTest()) })
                        val incoming = tree.entries() - originalMarkers.toSet()
                        val incomingJob = incoming.single { it.trashedAt == 2L }
                        val incomingFolder = incoming.single { it.trashedAt == 1L }
                        assertEquals(incomingJob.rootId, incomingFolder.originalParentId)
                        assertEquals(incomingFolder.rootId, organization.placement(copy))
                        tree.restore(incomingJob)
                        assertTrue(imports.list().confirmed.isEmpty())
                        tree.restore(incomingFolder)
                        assertEquals(listOf(copy), imports.list().confirmed)
                        assertEquals(originalMarkers, tree.entries())
                    } else assertEquals(setOf(old, copy), imports.list().confirmed.toSet())
                    val reopened = imports.open(copy)
                    assertArrayEquals(File(target.backupDirectoryForTest(), original.photo.mediaFileName()).readBytes(),
                        reopened.photoBytes)
                    assertEquals(original.dimensions.single().measurement, reopened.snapshot.dimensions.single().measurement)
                    assertNotEquals(original.dimensions.single().id, reopened.snapshot.dimensions.single().id)
                }
                backup.reconcileZip64CandidatePublication()
                assertNull(journal.read())
            }
            assertEquals(archiveHash, sha256(archive.readBytes()))
            println("CRAFTPLAN_COPY_KILL_OK phase=$phase touch=$useTouch producer=$previousPid verifier=${android.os.Process.myPid()} tree=$treeCase v6=$historyCase")
        } finally {
            check(root.deleteRecursively())
        }
    }

    /** Only the disposable package, paired tablet model, and a fresh exact
     * nonce can run this two-process proof. No app or OS-wide force stop. */
    @Test
    fun killIsolatedTrashMediaProducer(): Unit = runBlocking {
        val (fixture, label) = trashMediaKillFixture(create = true)
        val root = fixture.backupDirectoryForTest()
        val chosen = PhotoId(UUID.randomUUID().toString())
        val original = fixture.seedV2Photo(chosen).snapshot.photo
        val proof = File(root, "expected-trash-test")
        val checkpoint = File(root, "trash-kill-checkpoint")
        check(checkpoint.createNewFile())
        syncPrivateDirectory(root)
        fixture.withDatabase { db ->
            val (_, imports) = fixture.organizedImports(db, guardTreeTrash = true)
            val staged = imports.receiveInto(fixture.photoBytes.inputStream(), null, PhotoQuality.FULL, null)
            val live = staged.photoId
            imports.confirm(staged, StoredPhoto.synthetic.copy(id = live, mediaId = UUID.randomUUID()))
            val trash = fixture.trashStore(db, guardTreeTrash = true)
            trash.trash(mapOf(chosen to PhotoTrashLocation(null)), UUID.randomUUID(), 1)
            val selected = checkNotNull(db.photoTrash().find(chosen.name))
            fun stop(phase: String) {
                if (phase != label) return
                checkpoint.outputStream().use {
                    it.write("$phase ${android.os.Process.myPid()}".toByteArray())
                    it.fd.sync()
                }
                // Do not sync the media directory here: exercise a real
                // process kill before the unlink's own final barrier/receipt.
                android.os.Process.killProcess(android.os.Process.myPid())
                Thread.sleep(2_000)
                error("Isolated Trash producer did not terminate")
            }
            val qa = TrashPhotoRetirementQa.forFixture(fixture.context, TrashEditorAccess(),
                afterDurableCommit = { stop("before") }, afterMediaUnlink = { stop("after") })
            val store = fixture.backupStore(db, imports, retirementQa = qa)
            val prepared = store.prepareQaTrashPhotoRetirement(selected, UUID.randomUUID())
            check(selected.originalNodeId == null && !selected.restoredToRecovery)
            proof.outputStream().use {
                it.write(listOf(prepared.workspaceId, prepared.operationId.toString(), prepared.scopeSha256,
                    selected.photoId, selected.token, selected.trashedAt.toString(), original.mediaFileName(),
                    live.name).joinToString("\n").toByteArray())
                it.fd.sync()
            }
            syncPrivateDirectory(root)
            store.commitQaTrashPhotoRetirement(prepared)
            store.cleanupQaRetiredTrashPhoto(prepared)
        }
        error("Trash producer did not reach crash checkpoint")
    }

    @Test
    fun verifyIsolatedTrashMediaAfterKill(): Unit = runBlocking {
        val (fixture, label) = trashMediaKillFixture(create = false)
        val root = fixture.backupDirectoryForTest()
        try {
            val (written, producerPid) = File(root, "trash-kill-checkpoint").readText().split(" ")
            assertEquals(label, written)
            val verifierPid = android.os.Process.myPid()
            assertNotEquals(producerPid.toInt(), verifierPid)
            val rows = File(root, "expected-trash-test").readLines()
            require(rows.size == 8)
            val prepared = PreparedTrashPhotoRetirement(rows[0], UUID.fromString(rows[1]),
                PhotoTrashEntry(rows[3], null, rows[4], rows[5].toLong(), false), rows[2])
            val live = PhotoId(rows[7])
            val context = fixture.context
            fixture.withDatabase { db ->
                val (_, imports) = fixture.organizedImports(db, guardTreeTrash = true)
                val store = fixture.backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(context, TrashEditorAccess()))
                val previous = checkNotNull(db.trashPhotoRetirement().receipt(rows[1]))
                val evidence = previous.mediaProof()
                assertEquals(rows[6], evidence.canonicalName)
                val file = File(root, evidence.canonicalName)
                assertEquals(if (label == "before") TRASH_MEDIA_PENDING else TRASH_MEDIA_ARMED,
                    previous.cleanupPhase)
                assertEquals(label == "before", file.isFile)
                assertNull(db.documents().head(prepared.selected.photoId))
                assertNull(db.photoTrash().find(prepared.selected.photoId))
                assertArrayEquals(fixture.photoBytes, imports.open(live).photoBytes)
                val confirmed = store.cleanupQaRetiredTrashPhoto(prepared)
                assertEquals(TRASH_MEDIA_COMPLETE, confirmed.cleanupPhase)
                assertEquals(confirmed, store.cleanupQaRetiredTrashPhoto(prepared))
                assertEquals(setOf(live), imports.list().confirmed.toSet())
                assertArrayEquals(fixture.photoBytes, imports.open(live).photoBytes)
                assertTrue(Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("stream", "CRAFTPLAN_TRASH_KILL_OK phase=$label producer=$producerPid verifier=$verifierPid\n")
            })
        } finally {
            check(root.deleteRecursively())
        }
    }

    @Test
    fun killIsolatedTrashGroupProducer(): Unit = runBlocking {
        val (fixture, label) = trashMediaKillFixture(create = true, group = true)
        val root = fixture.backupDirectoryForTest()
        val first = PhotoId(UUID.randomUUID().toString())
        fixture.seedV2Photo(first)
        fixture.withDatabase { db ->
            val (organization, imports) = fixture.organizedImports(db, guardTreeTrash = true)
            val (_, job) = organization.createJobWithCustomer(UUID.randomUUID().toString(),
                listOf("Cvičný", "", ""), UUID.randomUUID().toString(), "Cvičná zakázka", "", "")
            organization.moveConfirmedPhotos(mapOf(first to null), job.id)
            suspend fun testPhoto(): PhotoId {
                val staged = imports.receiveInto(fixture.photoBytes.inputStream(), null, PhotoQuality.FULL, null)
                imports.confirm(staged, StoredPhoto.synthetic.copy(id = staged.photoId, mediaId = UUID.randomUUID()))
                return staged.photoId
            }
            val second = testPhoto()
            val live = testPhoto()
            val trash = fixture.trashStore(db, guardTreeTrash = true)
            trash.trash(mapOf(second to PhotoTrashLocation(null)), UUID.randomUUID(), 1)
            val selected = checkNotNull(db.photoTrash().find(second.name))
            val tree = OrganizationTreeTrashStore(RoomDocumentTransactions(db), db.organization(),
                db.organizationTreeTrash(), db.photoCopies(), db.photoTrash(),
                { !imports.hasBackupDrafts() }, { syncPrivateDirectory(root) })
            val branch = tree.put(job, UUID.randomUUID(), 2)
            val checkpoint = File(root, "group-kill-checkpoint")
            check(checkpoint.createNewFile())
            fun stop(phase: String) {
                if (phase != label) return
                checkpoint.outputStream().use {
                    it.write("$phase ${android.os.Process.myPid()}".toByteArray())
                    it.fd.sync()
                }
                android.os.Process.killProcess(android.os.Process.myPid())
                Thread.sleep(2_000)
                error("Isolated group producer did not terminate")
            }
            val qa = TrashPhotoRetirementQa.forFixture(fixture.context, TrashEditorAccess(),
                afterDurableCommit = { stop("before") }, afterMediaUnlink = { stop("after") })
            val store = fixture.backupStore(db, imports, retirementQa = qa)
            val prepared = store.prepareQaTrashGroupRetirement(
                TrashPurgeSelection(listOf(selected), listOf(branch)), UUID.randomUUID())
            File(root, "expected-trash-group-test").outputStream().use {
                it.write(listOf(prepared.workspaceId, prepared.operationId.toString(), prepared.scopeSha256,
                    selected.photoId, selected.token, selected.trashedAt.toString(), branch.rootId,
                    checkNotNull(branch.originalParentId), branch.token, branch.trashedAt.toString(), live.name,
                    first.name).joinToString("\n").toByteArray())
                it.fd.sync()
            }
            syncPrivateDirectory(root)
            store.commitQaTrashGroupRetirement(prepared)
            store.cleanupQaRetiredTrashGroup(prepared)
        }
        error("Group producer did not reach crash checkpoint")
    }

    @Test
    fun verifyIsolatedTrashGroupAfterKill(): Unit = runBlocking {
        val (fixture, label) = trashMediaKillFixture(create = false, group = true)
        val root = fixture.backupDirectoryForTest()
        try {
            val (written, producerPid) = File(root, "group-kill-checkpoint").readText().split(" ")
            assertEquals(label, written)
            val verifierPid = android.os.Process.myPid()
            assertNotEquals(producerPid.toInt(), verifierPid)
            val row = File(root, "expected-trash-group-test").readLines()
            require(row.size == 12)
            val prepared = PreparedTrashGroupRetirement(row[0], UUID.fromString(row[1]),
                TrashPurgeSelection(listOf(PhotoTrashEntry(row[3], null, row[4], row[5].toLong(), false)),
                    listOf(OrganizationTrashMarker(row[6], row[7], row[8], row[9].toLong()))), row[2])
            val live = PhotoId(row[10])
            fixture.withDatabase { db ->
                val (_, imports) = fixture.organizedImports(db, guardTreeTrash = true)
                val store = fixture.backupStore(db, imports,
                    retirementQa = TrashPhotoRetirementQa.forFixture(fixture.context, TrashEditorAccess()))
                val previous = db.trashPhotoRetirement().groupPhotos(row[1])
                assertEquals(setOf(row[3], row[11]), previous.map { it.documentId }.toSet())
                val priorPhase = if (label == "before") TRASH_MEDIA_BATCH_DEFERRED else TRASH_MEDIA_ARMED
                assertTrue(previous.all { it.cleanupPhase == priorPhase })
                val files = previous.map { File(root, it.mediaProof().canonicalName) }
                assertEquals(if (label == "before") 2 else 1, files.count { it.isFile })
                val progress = store.readQaPendingTrashProgress().single()
                assertEquals(1, progress.removedNodeCount)
                assertEquals(if (label == "before") listOf(TrashFileProgress.WAITING, TrashFileProgress.WAITING)
                    else listOf(TrashFileProgress.REMOVED_UNCONFIRMED, TrashFileProgress.WAITING), progress.files)
                assertEquals(previous, db.trashPhotoRetirement().groupPhotos(row[1]))
                assertEquals(if (label == "before") 2 else 1, files.count { it.isFile })
                assertArrayEquals(fixture.photoBytes, imports.open(live).photoBytes)
                val confirmed = checkNotNull(db.trashPhotoRetirement().groupReceipt(row[1]))
                assertEquals(1, store.resumeQaConfirmedTrashGroups())
                assertEquals(0, store.resumeQaConfirmedTrashGroups())
                assertTrue(store.readQaPendingTrashProgress().isEmpty())
                assertEquals(confirmed, store.cleanupQaRetiredTrashGroup(prepared))
                assertEquals(confirmed, store.commitQaTrashGroupRetirement(prepared))
                assertTrue(db.trashPhotoRetirement().groupPhotos(row[1]).all { it.cleanupPhase == TRASH_MEDIA_COMPLETE })
                assertTrue(files.all { Files.notExists(it.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) })
                assertEquals(setOf(live), imports.list().confirmed.toSet())
                assertArrayEquals(fixture.photoBytes, imports.open(live).photoBytes)
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("stream", "CRAFTPLAN_TRASH_GROUP_KILL_OK phase=$label producer=$producerPid verifier=$verifierPid\n")
            })
        } finally {
            check(root.deleteRecursively())
        }
    }

    private fun trashMediaKillFixture(create: Boolean, group: Boolean = false): Pair<Fixture, String> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val context = inst.targetContext
        check(BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS && Build.MODEL == "SM-X936B" &&
            context.wideBackupEnabled() && args.getString("craftplanIsolatedTabletQa") == "true" &&
            args.getString(if (group) "craftplanTrashGroupKillQa" else "craftplanTrashMediaKillQa") == "true")
        val label = checkNotNull(args.getString("craftplanTrashPhase"))
        val nonce = checkNotNull(args.getString("craftplanTrashNonce"))
        check(label in setOf("before", "after") && nonce.matches(Regex("[0-9a-f]{32}")))
        val prefix = if (group) "storage-qa-trash-group-restart" else "storage-qa-trash-restart"
        val root = File(context.cacheDir, "$prefix-$label-$nonce")
        if (create) {
            check(root.mkdir())
            syncPrivateDirectory(context.cacheDir)
        } else {
            check(Files.isDirectory(root.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        }
        return Fixture(context, inst.context, root) to label
    }

    private fun candidateKillRoot(create: Boolean): Pair<File, String> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        check(BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS && Build.MODEL == "SM-X936B" &&
            context.packageName == "cz.craftplan.app.m2qa" && args.getString("craftplanCandidateKillQa") == "true")
        val nonce = checkNotNull(args.getString("craftplanCandidateKillNonce"))
        check(nonce.matches(Regex("[a-f0-9]{32}")))
        val phase = checkNotNull(args.getString("craftplanCandidateKillPhase"))
        check(phase == "before" || phase == "after")
        val root = File(context.cacheDir, "candidate-kill-$nonce")
        if (create) check(root.mkdir()) else check(root.isDirectory)
        return root to phase
    }

    @Test
    fun killProducer(): Unit = runBlocking {
        val (fixture, phase) = killFixture(producer = true)
        val marker = File(fixture.dbFile.parentFile, "state")
        try {
            fixture.withDatabase { db ->
                val repo = fixture.repository(db)
                val a = fixture.initialRevision(repo)
                val autosave = DocumentAutosave(a.version)
                autosave.finishedEdit(snapshot("0 mm"))
                val b = checkNotNull(autosave.nextRequest())
                File(fixture.dbFile.parentFile, "operations").writeText(
                    listOf(a.base.storageGeneration, a.operationId, a.targetId, b.operationId, b.targetId,
                        b.editGeneration.toString()).joinToString("\n"),
                )
                suspend fun ready(): Nothing {
                    check(autosave.confirmedVersion == a.version && autosave.hasPendingChanges)
                    marker.writeText("$phase READY ${android.os.Process.myPid()} ${marker.parentFile!!.name}")
                    kotlinx.coroutines.awaitCancellation()
                }
                withTimeout(60_000) {
                    if (phase == "before-commit") {
                        val real = RoomDocumentTransactions(db)
                        val paused = object : DocumentTransactions by real {
                            override suspend fun <T> write(block: suspend DocumentDao.() -> T): T = real.write {
                                block()
                                check(head(SYNTHETIC_DOCUMENT_ID)?.revisionId == b.targetId)
                                check(operation(b.operationId)?.revisionId == b.targetId)
                                ready()
                            }
                        }
                        fixture.repository(db, paused).save(b)
                    } else {
                        assertEquals(b.ack, repo.save(b))
                        ready()
                    }
                }
            }
        } finally {
            // A real OS kill cannot execute this marker or the Room close above.
            marker.writeText("$phase CLEANUP ${android.os.Process.myPid()}")
        }
        error("Producer returned without being killed")
    }

    @Test
    fun killVerifier() = runBlocking {
        val (fixture, phase) = killFixture(producer = false)
        val marker = File(fixture.dbFile.parentFile, "state")
        val (storedPhase, state, oldPid, fixtureName) = marker.readText().split(" ")
        assertEquals(marker.parentFile!!.name, fixtureName)
        assertEquals(phase, storedPhase)
        assertEquals("READY", state)
        val pid = android.os.Process.myPid()
        assertNotEquals(oldPid.toInt(), pid)
        val ids = File(fixture.dbFile.parentFile, "operations").readLines()
        require(ids.size == 6)
        val a = DocumentSave(DocumentVersion(ids[0], null), 1, snapshot("1/3 in"), ids[1], ids[2])
        val b = DocumentSave(a.version, ids[5].toLong(), snapshot("0 mm"), ids[3], ids[4])
        withTimeout(60_000) {
            fixture.withDatabase { db ->
                if (phase == "before-commit") {
                    fixture.assertRevision(db, a, 1)
                    fixture.assertAbsent(db, b)
                } else {
                    fixture.assertRevision(db, b, 2)
                }
                fixture.assertRow(db, a)
                val repo = fixture.repository(db)
                assertEquals(b.ack, repo.save(b))
                assertEquals(b.ack, repo.save(b))
                fixture.assertRevision(db, b, 2)
                fixture.assertRow(db, a)
            }
        }
        marker.writeText("$phase VERIFIED $pid $fixtureName")
    }

    private fun killFixture(producer: Boolean): Pair<Fixture, String> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        val nonce = checkNotNull(args.getString("craftplanKillNonce"))
        require(nonce.matches(Regex("[a-f0-9]{32}")))
        val phase = checkNotNull(args.getString("craftplanKillPhase"))
        require(phase == "before-commit" || phase == "before-ack")
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir, "kill-qa-$nonce")
        if (producer) {
            check(directory.mkdir()) { "Expected a new isolated fixture" }
            syncPrivateDirectory(context.cacheDir)
        } else {
            check(directory.isDirectory)
        }
        return Fixture(context, instrumentation.context, directory) to phase
    }

    private fun isolated(
        allowIsolatedM2Tablet: Boolean = false,
        allowStandardM2Tablet: Boolean = false,
        allowStartupOnlyTablet: Boolean = false,
        crossDeviceRole: String? = null,
        timeoutMs: Long = 60_000,
        wideNonce: String? = null,
        test: suspend Fixture.() -> Unit,
    ) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val disposableEmulator = args.getString("craftplanDisposableQa") == "true" &&
            Build.HARDWARE in setOf("ranchu", "goldfish")
        val verifiedTabletCopy = allowIsolatedM2Tablet && args.getString("craftplanIsolatedTabletQa") == "true" &&
            context.packageName == "cz.craftplan.app.m2qa" && Build.MODEL == "SM-X936B"
        val verifiedTransferCopy = crossDeviceRole != null && Build.MODEL == crossDeviceRole &&
            args.getString("craftplanCrossDeviceQa") == "true" && context.packageName == "cz.craftplan.app.m2qa"
        val verifiedStandardCopy = allowStandardM2Tablet && args.getString("craftplanStandardTabletQa") == "true" &&
            context.portableBackupTrialEnabled() && !BuildConfig.ENABLE_STRESS_TOOLS && Build.MODEL == "SM-X936B"
        val verifiedStartupOnly = allowStartupOnlyTablet && args.getString("craftplanStartupOnlyQa") == "true" &&
            context.isolatedM2StartupQaEnabled() && Build.MODEL == "SM-X936B"
        check(BuildConfig.DEBUG && (verifiedStartupOnly || verifiedStandardCopy || (BuildConfig.ENABLE_STRESS_TOOLS &&
            (disposableEmulator || verifiedTabletCopy || verifiedTransferCopy))))
        val directory = if (wideNonce == null) {
            Files.createTempDirectory(context.cacheDir.toPath(), "storage-qa-").toFile()
        } else {
            check(verifiedTabletCopy && wideNonce.matches(Regex("[a-f0-9]{32}")))
            File(context.cacheDir, "real-room-wide-qa-$wideNonce").also {
                check(it.mkdir()) { "Expected a new isolated wide QA work directory" }
                println("CRAFTPLAN_REAL_ROOM_20GB_OWNED_WORKSPACE name=${it.name}")
            }
        }
        try {
            syncPrivateDirectory(context.cacheDir)
            withTimeout(timeoutMs) { Fixture(context, instrumentation.context, directory).test() }
        } finally {
            check(directory.deleteRecursively()) { "Could not remove the isolated QA directory" }
        }
    }

    private class Fixture(val context: Context, private val testContext: Context, private val directory: File) {
        val dbFile = File(directory, "documents.db")
        val photoBytes = context.resources.openRawResource(R.raw.synthetic_workbench).use {
            it.readNBytes(StoredPhoto.synthetic.size + 1)
        }
        val photoStore = PrivatePhotoStore(directory, ::syncPrivateDirectory, { staged, final ->
            Os.rename(staged.absolutePath, final.absolutePath)
        }) { photoBytes }

        suspend fun <T> withDatabase(block: suspend (DocumentDatabase) -> T): T {
            val database = openDocumentDatabase(context, dbFile)
            return try {
                block(database)
            } finally {
                database.close()
            }
        }

        fun repository(db: DocumentDatabase, transactions: DocumentTransactions = RoomDocumentTransactions(db)) =
            DocumentRepository(transactions, photoStore) { syncPrivateDirectory(directory) }

        suspend fun initialRevision(repo: DocumentRepository): DocumentSave {
            val a = DocumentSave(repo.open().version, 1, snapshot("1/3 in"))
            assertEquals(a.ack, repo.save(a))
            return a
        }

        suspend fun assertRevision(db: DocumentDatabase, saved: DocumentSave, count: Long) {
            val opened = repository(db).open()
            assertEquals(saved.version, opened.version)
            assertFalse(opened.recovered)
            assertEquals(saved.snapshot, opened.snapshot)
            assertArrayEquals(photoBytes, opened.photoBytes)
            assertEquals(StoredPhoto.synthetic.sha256, sha256(opened.photoBytes))
            val dao = db.documents()
            assertEquals(DocumentHead(SYNTHETIC_DOCUMENT_ID, saved.base.storageGeneration,
                saved.targetId, saved.base.revisionId), dao.head(SYNTHETIC_DOCUMENT_ID))
            assertEquals(count, dao.revisionCount(SYNTHETIC_DOCUMENT_ID))
            assertRow(db, saved)
            db.useWriterConnection { writer ->
                writer.usePrepared("PRAGMA integrity_check") {
                    assertTrue(it.step())
                    assertEquals("ok", it.getText(0))
                    assertFalse(it.step())
                }
            }
        }

        suspend fun assertRow(db: DocumentDatabase, saved: DocumentSave) {
            val row = checkNotNull(db.documents().operation(saved.operationId))
            assertEquals(saved.targetId, row.revisionId)
            assertEquals(saved.operationId, row.saveOperationId)
            assertEquals(saved.editGeneration, row.editGeneration)
            assertEquals(SYNTHETIC_DOCUMENT_ID, row.documentId)
            assertEquals(saved.base.storageGeneration, row.storageGeneration)
            assertEquals(saved.base.revisionId, row.previousRevisionId)
            assertEquals(sha256(row.snapshot), row.snapshotDigest)
            assertArrayEquals(SnapshotCodec.encode(saved.snapshot), row.snapshot)
        }

        suspend fun assertAbsent(db: DocumentDatabase, attempted: DocumentSave) {
            assertNull(db.documents().operation(attempted.operationId))
            assertNull(db.documents().revision(attempted.targetId))
        }

        fun restoreStageNames(): List<String> = directory.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith(".craftplan-restore-") }
            .flatMap { it.list().orEmpty().toList() }.sorted()

        fun hasRestoredMedia(): Boolean = checkNotNull(directory.list()).any { it.startsWith("photo-") }

        fun hasPrivateBackupStage(): Boolean =
            checkNotNull(directory.list()).any { it.startsWith(".craftplan-backup-") }

        fun assertWideSpace(twentyGb: Boolean) {
            // The 20 GB route releases the private archive before restoration.
            // Still reserve four whole copies plus a margin, before any write.
            val minimum = if (twentyGb) 100 else 30
            check(android.os.StatFs(directory.absolutePath).availableBytes >= minimum * 1024L * 1024 * 1024) {
                "Wide QA requires $minimum GiB free before generating disposable fixtures"
            }
        }

        fun createWideFixture(): File =
            Files.createTempFile(directory.toPath(), "wide-source-", ".zip").toFile()

        fun restoreJournal() = PortableBackupRestoreJournal(directory, ::syncPrivateDirectory)

        fun backupDirectoryForTest(): File = directory

        fun newBackupTarget(): Fixture = Fixture(context, testContext,
            Files.createTempDirectory(directory.toPath(), "backup-target-").toFile())

        fun backupStore(
            db: DocumentDatabase, imports: PhotoImports, available: (() -> Long)? = null,
            beforeRename: (File) -> Unit = {},
            publication: (PortableBackupStore.CandidatePublicationPoint) -> Unit = {},
            wideGuard: WideQaDiskGuard? = null,
            retirementQa: TrashPhotoRetirementQa? = null,
            organizationTrashCopyFixture: Boolean = false,
            copyHistoryFixture: Boolean = false,
            verify: (StoredPhoto, ByteArray) -> Unit = { photo, bytes ->
                previewJpeg(ImportCandidate(photo.id, photo.sha256), bytes, photo).bitmap.recycle()
            },
        ): PortableBackupStore {
            check(retirementQa == null || context.wideBackupEnabled())
            if (organizationTrashCopyFixture) {
                check(context.wideBackupEnabled() && Build.MODEL == "SM-X936B" &&
                    InstrumentationRegistry.getArguments().getString("craftplanOrganizationTrashCopyQa") == "true")
            }
            if (copyHistoryFixture) {
                val args = InstrumentationRegistry.getArguments()
                val phoneTransfer = Build.MODEL == "SM-S928B" &&
                    args.getString("craftplanCrossDeviceQa") == "true" &&
                    args.getString("craftplanCrossDeviceToken")?.matches(Regex("[a-f0-9]{32}")) == true
                check(context.wideBackupEnabled() && (Build.MODEL == "SM-X936B" || phoneTransfer) &&
                    args.getString("craftplanCopyHistoryRoomQa") == "true")
            }
            val sync = ::syncPrivateDirectory
            return PortableBackupStore(directory, sync, { stage, final ->
                beforeRename(final)
                Os.rename(stage.path, final.path)
            },
                RoomDocumentTransactions(db), db.organization(), db.photoImports(), db.backupCatalog(), db.photoCopies(), db.photoTrash(),
                db.backupCopyReceipts(), db.organizationTreeTrash(), { !imports.hasBackupDrafts() },
                availableBytes = wideGuard?.let { it::usable } ?: available,
                candidateCheckpoint = {
                    wideGuard?.checkpoint()
                    publication(it)
                },
                trashRetirementQa = retirementQa,
                allowOrganizationTrashCopy = organizationTrashCopyFixture,
                allowCopyHistoryForFixture = copyHistoryFixture,
                verifyPhoto = { photo, bytes ->
                    verify(photo, bytes)
                    wideGuard?.checkpoint(bytes.size.toLong())
                })
        }

        fun organizedImports(db: DocumentDatabase, guardTreeTrash: Boolean = false): Pair<OrganizationStore, PhotoImports> {
            val transactions = RoomDocumentTransactions(db)
            val sync = ::syncPrivateDirectory
            val rename: (File, File) -> Unit = { stage, final -> Os.rename(stage.path, final.path) }
            val organization = OrganizationStore(db.organization(), transactions, db.photoTrash(),
                db.organizationTreeTrash().takeIf { guardTreeTrash }) { sync(directory) }
            return organization to PhotoImports(directory, sync, ImportStaging(directory, sync, rename),
                transactions, db.photoImports(), organization, db.photoTrash()) { photo, source ->
                DocumentRepository(transactions, PrivatePhotoStore(directory, sync, rename, photo, source),
                    isTrashed = { db.photoTrash().isTrashed(photo.id.documentId) ||
                        organization.hidesPhotoInTransaction(photo.id) },
                ) { sync(directory) }
            }
        }

        fun trashStore(db: DocumentDatabase, guardTreeTrash: Boolean = false) = PhotoTrashStore(
            RoomDocumentTransactions(db), db.organization(), db.photoTrash(), db.photoCopies(),
            db.organizationTreeTrash().takeIf { guardTreeTrash }) { syncPrivateDirectory(directory) }

        fun mediaFile(photo: StoredPhoto): File = File(directory, photo.mediaFileName())

        fun copyStore(
            db: DocumentDatabase,
            beforeMedia: () -> Unit = {},
            afterDirectorySync: () -> Unit = {},
            afterDiscard: () -> Unit = {},
            guardTreeTrash: Boolean = false,
        ): RoomPhotoCopyStore {
            val media = OrganizationPhotoCopyMedia(directory, ::syncPrivateDirectory) { stage, final ->
                Os.rename(stage.path, final.path)
            }
            return RoomPhotoCopyStore(RoomDocumentTransactions(db), db.organization(), db.photoImports(), db.photoCopies(),
                db.photoTrash(), { source, target -> beforeMedia(); media.prepare(source, target) },
                { syncPrivateDirectory(directory); afterDirectorySync() },
                { target -> media.discardUnpublished(target); afterDiscard() },
                db.organizationTreeTrash().takeIf { guardTreeTrash },
            )
        }

        fun seedV2Photo(id: PhotoId, schemaVersion: Int = 2): DocumentSave {
            require(schemaVersion in 2..6 || schemaVersion in setOf(10, 13, 15, 16))
            val document = StoredPhoto.synthetic.copy(id = id, mediaId = UUID.randomUUID())
            PrivatePhotoStore(directory, ::syncPrivateDirectory, photo = document) { photoBytes }.prepareForNewRevision()
            val oldSnapshot = snapshot("1/3 in").let {
                it.copy(photo = document, dimensions = it.dimensions.map { d -> d.copy(photoId = id) })
            }
            val old = DocumentSave(DocumentVersion(UUID.randomUUID().toString(), null), 1, oldSnapshot)
            val bytes = SnapshotCodec.encode(oldSnapshot)
            val catalog = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true, document))
            val schema = testContext.assets.open("$schemaVersion.json").bufferedReader().use {
                JSONObject(it.readText()).getJSONObject("database")
            }
            BundledSQLiteDriver().open(dbFile.absolutePath).use { db ->
                assertEquals("truncate", db.scalar("PRAGMA journal_mode = TRUNCATE"))
                db.execute("PRAGMA synchronous = FULL")
                db.execute("BEGIN IMMEDIATE")
                val entities = schema.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val table = entities.getJSONObject(i)
                    val name = table.getString("tableName")
                    db.execute(table.getString("createSql").replace("\${TABLE_NAME}", name))
                    val indices = table.optJSONArray("indices")
                    for (j in 0 until (indices?.length() ?: 0)) {
                        db.execute(checkNotNull(indices).getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", name))
                    }
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) db.execute(setup.getString(i))
                db.execute("PRAGMA user_version = $schemaVersion")
                db.prepare("INSERT INTO photo_import VALUES (?, ?)").use {
                    it.bindText(1, id.name)
                    it.bindBlob(2, catalog)
                    assertFalse(it.step())
                }
                db.prepare("INSERT INTO document_head VALUES (?, ?, ?, ?)").use {
                    it.bindText(1, id.name)
                    it.bindText(2, old.base.storageGeneration)
                    it.bindText(3, old.targetId)
                    it.bindNull(4)
                    assertFalse(it.step())
                }
                db.prepare("""INSERT INTO document_revision
                    (revisionId, documentId, storageGeneration, previousRevisionId,
                     saveOperationId, editGeneration, snapshotDigest, snapshot)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?)""").use {
                    it.bindText(1, old.targetId)
                    it.bindText(2, id.name)
                    it.bindText(3, old.base.storageGeneration)
                    it.bindNull(4)
                    it.bindText(5, old.operationId)
                    it.bindLong(6, old.editGeneration)
                    it.bindText(7, sha256(bytes))
                    it.bindBlob(8, bytes)
                    assertFalse(it.step())
                }
                db.execute("COMMIT")
            }
            syncPrivateDirectory(directory)
            return old
        }

        fun seedV1(): Pair<DocumentSave, DocumentSave> {
            val schema = testContext.assets.open("1.json").bufferedReader().use {
                JSONObject(it.readText()).getJSONObject("database")
            }
            assertEquals(1, schema.getInt("version"))
            val a = DocumentSave(DocumentVersion(UUID.randomUUID().toString(), null), 1, snapshot("1/3 in"))
            val b = DocumentSave(a.version, 2, snapshot("0 mm"))
            photoStore.prepareForNewRevision()
            BundledSQLiteDriver().open(dbFile.absolutePath).use { db ->
                assertEquals("truncate", db.scalar("PRAGMA journal_mode = TRUNCATE"))
                db.execute("PRAGMA synchronous = FULL")
                db.execute("BEGIN IMMEDIATE")
                val tables = schema.getJSONArray("entities")
                for (i in 0 until tables.length()) {
                    val table = tables.getJSONObject(i)
                    val name = table.getString("tableName")
                    db.execute(table.getString("createSql").replace("\${TABLE_NAME}", name))
                    val indices = table.optJSONArray("indices")
                    for (j in 0 until (indices?.length() ?: 0)) {
                        db.execute(checkNotNull(indices).getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", name))
                    }
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) db.execute(setup.getString(i))
                db.execute("PRAGMA user_version = 1")
                for (saved in listOf(a, b)) {
                    val bytes = SnapshotCodec.encode(saved.snapshot)
                    db.prepare("""INSERT INTO document_revision
                        (revisionId, documentId, storageGeneration, previousRevisionId,
                         saveOperationId, editGeneration, snapshotDigest, snapshot)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)""").use {
                        it.bindText(1, saved.targetId)
                        it.bindText(2, SYNTHETIC_DOCUMENT_ID)
                        it.bindText(3, saved.base.storageGeneration)
                        if (saved.base.revisionId == null) it.bindNull(4) else it.bindText(4, saved.base.revisionId)
                        it.bindText(5, saved.operationId)
                        it.bindLong(6, saved.editGeneration)
                        it.bindText(7, sha256(bytes))
                        it.bindBlob(8, bytes)
                        assertFalse(it.step())
                    }
                }
                db.prepare("INSERT INTO document_head VALUES (?, ?, ?, ?)").use {
                    it.bindText(1, SYNTHETIC_DOCUMENT_ID)
                    it.bindText(2, a.base.storageGeneration)
                    it.bindText(3, b.targetId)
                    it.bindText(4, a.targetId)
                    assertFalse(it.step())
                }
                db.execute("COMMIT")
            }
            syncPrivateDirectory(directory)
            return a to b
        }
    }

    private companion object {
        val DocumentSave.version get() = DocumentVersion(base.storageGeneration, targetId)
        val DocumentSave.ack get() = DocumentAck(operationId, editGeneration, version)

        fun snapshot(value: String) = DocumentSnapshot(listOf(
            PhotoDimension(UUID.fromString("226f3ae5-58ad-4801-9ab8-7b6cba3a3205"),
                PhotoId.SYNTHETIC_WORKBENCH, PhotoAnchor(-0.2f, 0.3f), PhotoAnchor(0.7f, 1.2f),
                note = "Syntetický rozměr", labelT = 0.4f).withManualLength(value),
        ), showNotes = false)

        suspend fun failedSave(save: suspend () -> DocumentAck): UncertainDocumentSave {
            val error = runCatching { save() }.exceptionOrNull()
            assertTrue("Expected uncertain save, got $error", error is UncertainDocumentSave)
            return error as UncertainDocumentSave
        }

        suspend fun DocumentDatabase.command(sql: String) = useWriterConnection { writer ->
            writer.usePrepared(sql) { assertFalse(it.step()) }
        }

        fun SQLiteConnection.execute(sql: String) = prepare(sql).use { assertFalse(it.step()) }

        fun SQLiteConnection.scalar(sql: String): String = prepare(sql).use {
            assertTrue(it.step())
            it.getText(0)
        }
    }
}
