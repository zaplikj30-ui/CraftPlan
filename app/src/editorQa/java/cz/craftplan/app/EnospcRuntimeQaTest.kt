package cz.craftplan.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.async.step
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only for a disposable Android lab image with a separately mounted, bounded ext4 volume. */
class EnospcRuntimeQaTest {
    @Test
    fun cameraStagingSurvivesMediaEnospcAndRetriesExactlyOnce() = isolated { fixture ->
        val bytes = ByteArrayOutputStream().use { out ->
            val image = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            try {
                for (y in 0 until 256) for (x in 0 until 256) {
                    image.setPixel(x, y, Color.rgb(x xor y, (7 * x + 3 * y) % 256, (11 * x + y) % 256))
                }
                check(image.compress(Bitmap.CompressFormat.JPEG, 95, out))
                out.toByteArray()
            } finally {
                image.recycle()
            }
        }
        check(sha256(bytes) != StoredPhoto.synthetic.sha256)
        val (a, staged, photo) = fixture.withDatabase { db ->
            val a = fixture.seed(db)
            val imports = fixture.imports(db)
            val id = imports.beginCapture()
            val raw = CameraCaptureStore.outputFile(fixture.directory, id)
            fixture.volume.requireSameDevice(raw)
            raw.outputStream().use { it.write(bytes); it.fd.sync() }
            val staged = imports.stageCapture(id)
            val preview = imports.preview(staged)
            val photo = preview.photo
            assertEquals(id, photo.id)
            assertEquals(sha256(bytes), photo.sha256)
            assertArrayEquals(bytes, fixture.staging.read(staged))
            assertNull(db.documents().operation(id.name))

            var sourceReads = 0
            fixture.volume.withPressure(fixture.directory) { fill ->
                val pressured = fixture.imports(db) { media ->
                    check(media.id == id && ++sourceReads <= 2) { "Unexpected media source callback" }
                    // open() reads the staged source after creating the empty head. Only the
                    // second read (prepareForNewRevision) precedes the production media write.
                    if (sourceReads == 2) fill()
                }
                val failure = failed { pressured.confirmPreview(preview, PhotoConfirmation.EXPLICIT) }
                assertEquals("The media write boundary was not reached", 2, sourceReads)
                val phase = failure.causes().filterIsInstance<StorageFailure>().firstOrNull()?.phase
                assertTrue("Expected a failed media create/write/sync, got " + phase,
                    phase == StoragePhase.PHOTO_STAGE_CREATE || phase == StoragePhase.PHOTO_STAGE_WRITE ||
                        phase == StoragePhase.PHOTO_STAGE_SYNC)
                assertFalse("A failed media copy must not leave the final path", File(fixture.directory, photo.mediaFileName()).exists())
                fixture.assertRevision(db, a, 1)
                val dao = db.documents()
                assertNull(dao.head(id.documentId)?.revisionId)
                assertEquals(0L, dao.revisionCount(id.documentId))
                assertNull(dao.operation(id.name))
                assertArrayEquals(bytes, fixture.staging.read(staged))
                assertArrayEquals(bytes, raw.readBytes())
                val errno = failure.causes().filterIsInstance<ErrnoException>().firstOrNull()?.errno
                if (errno != null) assertEquals(OsConstants.ENOSPC, errno)
                Log.i(TAG, "media phase=" + phase + " appErrno=" + (errno?.toString() ?: "not-exposed"))
            }
            // Force freshly opened Room and PhotoImports below; not a new process.
            Triple(a, staged, photo)
        }

        fixture.withDatabase { db ->
            fixture.assertRevision(db, a, 1)
            val imports = fixture.imports(db)
            assertTrue(PhotoRecoveryCase.Camera(staged.photoId) in imports.list().recoveryCases(active = null, failed = null))
            assertArrayEquals(bytes, fixture.staging.read(staged))
            val restored = imports.preview(staged)
            assertEquals(photo, restored.photo)
            val saved = imports.confirmPreview(restored, PhotoConfirmation.EXPLICIT)
            assertFalse(saved.recovered)
            assertEquals(photo, saved.snapshot.photo)
            assertEquals(photo.mediaId.toString(), saved.version.revisionId)
            val again = imports.confirmPreview(restored, PhotoConfirmation.EXPLICIT)
            assertEquals(saved.version, again.version)
            assertEquals(saved.snapshot, again.snapshot)
            assertArrayEquals(bytes, again.photoBytes)
            val reopened = imports.open(photo.id)
            assertEquals(saved.version, reopened.version)
            assertEquals(saved.snapshot, reopened.snapshot)
            assertArrayEquals(bytes, reopened.photoBytes)
            val dao = db.documents()
            assertEquals(1L, dao.revisionCount(photo.id.documentId))
            assertEquals(saved.version.revisionId, dao.operation(photo.id.name)?.revisionId)
            assertEquals(listOf(photo.mediaFileName()),
                fixture.directory.list().orEmpty().filter { it.startsWith("photo-" + photo.id.name + "-") }.sorted())
            fixture.assertRevision(db, a, 1)
            fixture.assertIntegrity(db)
        }
    }

    @Test
    fun roomOnFullFilesystemKeepsPendingEditAndRetriesSameOperation() = isolated { fixture ->
        val (a, pending, autosave) = fixture.withDatabase { db ->
            val a = fixture.seed(db)
            val autosave = DocumentAutosave(a.version)
            val template = a.snapshot.dimensions.single().withManualLength("0 mm")
            autosave.finishedEdit(a.snapshot.copy(dimensions = List(4096) {
                template.copy(id = UUID.randomUUID(), note = "QA ".repeat(24))
            }))
            val pending = checkNotNull(autosave.nextRequest())
            // Read only: the preceding SQLITE_FULL test changes max_page_count; this one never does.
            db.useWriterConnection { writer ->
                suspend fun pragma(sql: String) = writer.usePrepared(sql) { check(it.step()); it.getLong(0) }
                val pages = pragma("PRAGMA page_count")
                val pageSize = pragma("PRAGMA page_size")
                val max = pragma("PRAGMA max_page_count")
                val encoded = SnapshotCodec.encode(pending.snapshot).size.toLong()
                check(encoded > pages * pageSize)
                check((max - pages) * pageSize > MAX_VOLUME_BYTES)
            }
            fixture.volume.requireSameDevice(fixture.dbFile)
            fixture.volume.withPressure(fixture.directory) { fill ->
                fill()
                val failure = failed { fixture.repository(db, StoredPhoto.synthetic) { fixture.synthetic }.save(pending) }
                assertTrue("Expected uncertain repository outcome, got " + failure, failure is UncertainDocumentSave)
                val phase = failure.causes().filterIsInstance<StorageFailure>().firstOrNull()?.phase
                assertEquals(StoragePhase.REVISION_WRITE, phase)
                val sqlite = failure.causes().filterIsInstance<SQLiteException>().firstOrNull()
                assertTrue("Expected bundled SQLite code 13, got " + sqlite,
                    sqlite?.message?.startsWith("Error code: 13,") == true)
                assertFalse(autosave.recordFailure(pending, failure))
                assertEquals(DocumentSaveStatus.UNCERTAIN, autosave.failureStatus)
                assertTrue(autosave.hasPendingChanges)
                assertEquals(a.version, autosave.confirmedVersion)
                assertSame(pending, autosave.nextRequest())
                fixture.assertRevision(db, a, 1)
                assertNull(db.documents().operation(pending.operationId))
                assertNull(db.documents().revision(pending.targetId))
                Log.i(TAG, "room phase=" + phase + " sqliteCode=13 autosave=UNCERTAIN")
            }
            Triple(a, pending, autosave)
        }

        fixture.withDatabase { db ->
            fixture.assertRevision(db, a, 1)
            val repo = fixture.repository(db, StoredPhoto.synthetic) { fixture.synthetic }
            assertSame(pending, autosave.nextRequest())
            val ack = repo.save(pending)
            assertEquals(pending.ack, ack)
            assertTrue(autosave.acknowledge(ack))
            assertFalse(autosave.hasPendingChanges)
            assertNull(autosave.failureStatus)
            assertEquals(pending.ack.version, autosave.confirmedVersion)
            assertEquals(ack, repo.save(pending))
            fixture.assertRevision(db, pending, 2)
            fixture.assertRow(db, a)
            fixture.assertIntegrity(db)
        }
    }

    private fun isolated(test: suspend (Fixture) -> Unit): Unit = runBlocking {
        val token = InstrumentationRegistry.getArguments().getString("craftplanEnospcToken")
        // Ordinary suites must not mutate any volume. An explicitly armed but unsafe run fails.
        assumeTrue("Dedicated ENOSPC run only", token != null)
        requireNotNull(token)
        check(token.matches(Regex("[a-f0-9]{32}")))
        check(BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS && Build.TYPE in setOf("userdebug", "eng"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val volume = BoundedVolume(context, token)
        withTimeout(60_000) { test(Fixture(context, volume, volume.newCase())) }
        // Deliberately retain case evidence on the disposable device. The host tears down only its image.
    }

    private class BoundedVolume(context: Context, token: String) {
        private val parent = context.cacheDir.canonicalFile
        private val mount = File(parent, "craftplan-enospc-volume")
        private val device: Long

        init {
            check(mount == mount.canonicalFile)
            device = Os.lstat(mount.path).st_dev
            check(device != Os.stat(parent.path).st_dev && device != Os.stat(context.filesDir.path).st_dev)
            val exactMount = File("/proc/self/mountinfo").useLines { lines ->
                lines.any { line ->
                    val fields = line.substringBefore(" - ").split(' ')
                    val filesystem = line.substringAfter(" - ", "").substringBefore(' ')
                    fields.getOrNull(3) == "/" && fields.getOrNull(4) == mount.path && filesystem == "ext4"
                }
            }
            check(exactMount) { "Not a dedicated ext4 mount in the test process" }
            requireSameDevice(mount)
            val attestation = File(mount, ".craftplan-qa-" + token)
            val stat = Os.lstat(attestation.path)
            check(stat.st_dev == device && OsConstants.S_ISREG(stat.st_mode) && stat.st_size == 0L)
            check(checkNotNull(mount.list()).all { name ->
                name == attestation.name || name == "lost+found" || name.matches(Regex("case-[a-f0-9-]{36}"))
            })
        }

        fun requireSameDevice(file: File) {
            check(mount == mount.canonicalFile && Os.lstat(mount.path).st_dev == device)
            check(file.canonicalFile == file.absoluteFile &&
                (file == mount || file.path.startsWith(mount.path + "/")))
            val stat = Os.lstat(file.path)
            check(stat.st_dev == device)
            check(OsConstants.S_ISDIR(stat.st_mode) || OsConstants.S_ISREG(stat.st_mode))
            val fs = Os.statvfs(mount.path)
            check(fs.f_frsize in 512L..65_536L && fs.f_blocks in 1L..(MAX_VOLUME_BYTES / fs.f_frsize))
        }

        fun newCase(): File = File(mount, "case-" + UUID.randomUUID()).also {
            requireSameDevice(mount)
            check(it.mkdir())
            requireSameDevice(it)
        }

        suspend fun withPressure(directory: File, action: suspend (() -> Unit) -> Unit) {
            requireSameDevice(directory)
            val path = File(directory, "pressure.bin").path
            val fd = Os.open(path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or
                OsConstants.O_NOFOLLOW, 0x180) // 0600
            try {
                check(Os.fstat(fd).st_dev == device)
                var armed = false
                action {
                    check(!armed)
                    requireSameDevice(directory)
                    val block = Os.statvfs(directory.path).f_frsize
                    var offset = 0L
                    for (step in listOf(64 * block, block)) {
                        while (true) {
                            check(offset <= MAX_VOLUME_BYTES - step)
                            try {
                                Os.posix_fallocate(fd, offset, step)
                                offset += step
                            } catch (error: ErrnoException) {
                                check(error.errno == OsConstants.ENOSPC) { "Unexpected allocation errno: " + error.errno }
                                break
                            }
                        }
                    }
                    Os.fsync(fd)
                    check(Os.statvfs(directory.path).f_bavail == 0L)
                    // Exact native ENOSPC for the test app UID and this filesystem.
                    Log.i(TAG, "bounded filesystem: actual ENOSPC=" + OsConstants.ENOSPC + " bavail=0")
                    armed = true
                }
                check(armed)
            } finally {
                // Release this test's own allocation by descriptor, never by recursive path cleanup.
                try {
                    Os.ftruncate(fd, 0)
                    Os.fsync(fd)
                } finally {
                    Os.close(fd)
                }
            }
            check(Os.statvfs(directory.path).f_bavail > 0L)
        }
    }

    private class Fixture(private val context: Context, val volume: BoundedVolume, val directory: File) {
        val dbFile = File(directory, "documents.db")
        val synthetic = context.resources.openRawResource(R.raw.synthetic_workbench).use {
            it.readNBytes(StoredPhoto.synthetic.size + 1)
        }
        private val rename: (File, File) -> Unit = { from, to -> Os.rename(from.path, to.path) }
        val staging = ImportStaging(directory, ::syncPrivateDirectory, rename)

        suspend fun <T> withDatabase(block: suspend (DocumentDatabase) -> T): T {
            volume.requireSameDevice(directory)
            val db = openDocumentDatabase(context, dbFile)
            return try { block(db) } finally { db.close() }
        }

        fun repository(db: DocumentDatabase, photo: StoredPhoto, source: () -> ByteArray) =
            DocumentRepository(RoomDocumentTransactions(db),
                PrivatePhotoStore(directory, ::syncPrivateDirectory, rename, photo, source)) {
                syncPrivateDirectory(directory)
            }

        fun imports(db: DocumentDatabase, afterRead: ((StoredPhoto) -> Unit)? = null) =
            PhotoImports(directory, ::syncPrivateDirectory, staging, RoomDocumentTransactions(db), db.photoImports()) { photo, source ->
                repository(db, photo) { source().also { afterRead?.invoke(photo) } }
            }

        suspend fun seed(db: DocumentDatabase): DocumentSave {
            val repo = repository(db, StoredPhoto.synthetic) { synthetic }
            val a = DocumentSave(repo.open().version, 1, DocumentSnapshot(listOf(
                PhotoDimension(UUID.fromString("226f3ae5-58ad-4801-9ab8-7b6cba3a3205"),
                    PhotoId.SYNTHETIC_WORKBENCH, PhotoAnchor(-0.2f, 0.3f), PhotoAnchor(0.7f, 1.2f),
                    note = "Syntetická kóta", labelT = 0.4f).withManualLength("1/3 in"),
            ), showNotes = false))
            assertEquals(a.ack, repo.save(a))
            volume.requireSameDevice(dbFile)
            assertRevision(db, a, 1)
            return a
        }

        suspend fun assertRevision(db: DocumentDatabase, saved: DocumentSave, count: Long) {
            val opened = repository(db, StoredPhoto.synthetic) { synthetic }.open()
            assertEquals(saved.version, opened.version)
            assertFalse(opened.recovered)
            assertEquals(saved.snapshot, opened.snapshot)
            assertArrayEquals(synthetic, opened.photoBytes)
            assertEquals(StoredPhoto.synthetic.sha256, sha256(opened.photoBytes))
            assertEquals(count, db.documents().revisionCount(SYNTHETIC_DOCUMENT_ID))
            assertRow(db, saved)
        }

        suspend fun assertRow(db: DocumentDatabase, saved: DocumentSave) {
            val row = checkNotNull(db.documents().operation(saved.operationId))
            assertEquals(saved.targetId, row.revisionId)
            assertEquals(saved.operationId, row.saveOperationId)
            assertEquals(saved.editGeneration, row.editGeneration)
            assertEquals(saved.base.storageGeneration, row.storageGeneration)
            assertEquals(saved.base.revisionId, row.previousRevisionId)
            assertEquals(sha256(row.snapshot), row.snapshotDigest)
            assertArrayEquals(SnapshotCodec.encode(saved.snapshot), row.snapshot)
        }

        suspend fun assertIntegrity(db: DocumentDatabase) {
            db.useWriterConnection { writer ->
                writer.usePrepared("PRAGMA integrity_check") {
                    assertTrue(it.step())
                    assertEquals("ok", it.getText(0))
                    assertFalse(it.step())
                }
            }
        }
    }

    private companion object {
        const val TAG = "CraftPlanEnospcQA"
        const val MAX_VOLUME_BYTES = 64L * 1024 * 1024
        val DocumentSave.version get() = DocumentVersion(base.storageGeneration, targetId)
        val DocumentSave.ack get() = DocumentAck(operationId, editGeneration, version)

        fun Throwable.causes() = generateSequence(this) { it.cause }.take(12)

        suspend fun failed(action: suspend () -> Any): Exception {
            try {
                action()
            } catch (cancellation: kotlinx.coroutines.CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                return error
            }
            throw AssertionError("Operation succeeded under verified filesystem ENOSPC")
        }
    }
}
