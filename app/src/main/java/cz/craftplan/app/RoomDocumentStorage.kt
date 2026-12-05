package cz.craftplan.app

import android.content.Context
import android.system.Os
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.Transactor.SQLiteTransactionType.DEFERRED
import androidx.room3.Transactor.SQLiteTransactionType.IMMEDIATE
import androidx.room3.useReaderConnection
import androidx.room3.useWriterConnection
import androidx.sqlite.async.step
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers

internal object AppDocumentStorage {
    private var storage: DocumentStorage? = null

    @Synchronized
    fun get(context: Context): DocumentStorage =
        storage ?: openDocumentStorage(context.applicationContext).also { storage = it }
}

internal data class DocumentStorage(
    val synthetic: DocumentRepository, val imports: PhotoImports, val organization: OrganizationStore? = null,
    val backup: PortableBackupStore? = null,
    val copies: OrganizationCopySession? = null,
    val trash: PhotoTrashStore? = null,
    val backupStartup: PortableBackupStartup? = null,
    val treeTrash: OrganizationTreeTrashStore? = null,
    val trashEditorAccess: TrashEditorAccess = TrashEditorAccess(),
)

internal object TrashPracticeStorage {
    private var storage: DocumentStorage? = null

    @Synchronized
    fun open(context: Context): DocumentStorage {
        val app = context.applicationContext
        check(app.wideBackupEnabled())
        return storage ?: run {
            val root = File(app.noBackupFilesDir.canonicalFile, TrashPhotoRetirementQa.PRACTICE_DIRECTORY)
            val gate = TrashPhotoRetirementQa.forPractice(app, TrashEditorAccess())
            if (!root.isDirectory) check(root.mkdir())
            gate.checkFixtureDirectory(root)
            openDocumentStorage(app, root, gate).also { storage = it }
        }
    }
}

private fun openDocumentStorage(
    context: Context, privateDirectory: File = context.filesDir, practice: TrashPhotoRetirementQa? = null,
): DocumentStorage {
    // Persist the directory entry as well, should Android have just created filesDir.
    syncPrivateDirectory(checkNotNull(privateDirectory.parentFile))
    val editors = practice?.editors ?: TrashEditorAccess()
    // This is the ordinary workspace of the dedicated development APK,
    // never that of the standard CraftPlan APK or a release candidate.
    val retirement = practice ?: if (context.wideBackupEnabled()) {
        TrashPhotoRetirementQa.forDevelopmentApp(context, editors)
    } else null
    val dbFile = retirement?.expectedDatabase(privateDirectory) ?: File(privateDirectory, "m1-documents.db")
    if (retirement != null) rejectTrashFixtureDatabaseLinks(dbFile)
    val database = openDocumentDatabase(context, dbFile)
    val transactions = RoomDocumentTransactions(database)
    val sync = ::syncPrivateDirectory
    val rename: (File, File) -> Unit = { staged, final ->
        // Same private directory. POSIX rename is atomic and is permitted by Android app policy.
        Os.rename(staged.absolutePath, final.absolutePath)
    }
    val organization = OrganizationStore(database.organization(), transactions, database.photoTrash(),
        database.organizationTreeTrash()) { sync(privateDirectory) }
    fun repository(photo: StoredPhoto, source: () -> ByteArray) =
        DocumentRepository(transactions, PrivatePhotoStore(privateDirectory, sync, rename, photo, source),
            isTrashed = { database.photoTrash().isTrashed(photo.id.documentId) ||
                organization.hidesPhotoInTransaction(photo.id) },
        ) { sync(privateDirectory) }
    val synthetic = repository(StoredPhoto.synthetic) {
        context.resources.openRawResource(R.raw.synthetic_workbench).use {
            it.readNBytes(StoredPhoto.synthetic.size + 1)
        }
    }
    val imports = PhotoImports(privateDirectory, sync, ImportStaging(privateDirectory, sync, rename),
        transactions, database.photoImports(), organization, database.photoTrash(), ::repository)
    // Lazily acquire before touching any backup stage, off the UI thread.
    // Keeping the object (not just its path) keeps the process lease open.
    val backupScratch by lazy { PortableBackupScratch.acquire(privateDirectory) }
    val backup = PortableBackupStore(privateDirectory, sync, rename, transactions,
        database.organization(), database.photoImports(), database.backupCatalog(), database.photoCopies(),
        database.photoTrash(), database.backupCopyReceipts(), database.organizationTreeTrash(),
        { !imports.hasBackupDrafts() },
        scratchDirectory = { backupScratch.directory },
        publicationJournalDirectory = File(privateDirectory, PortableBackupScratch.DIRECTORY_NAME),
        trashRetirementQa = retirement,
        allowOrganizationTrashCopy = practice == null && context.portableBackupTrialEnabled(),
        // Both isolated UI trials can read detached history; neither grants it deletion rights.
        allowCopyHistoryForFixture = practice == null && context.portableBackupTrialEnabled(),
    ) { photo, bytes ->
        val candidate = ImportCandidate(photo.id, photo.sha256)
        val admitted = if (photo.mimeType == PhotoMediaFormat.JPEG.mime) previewJpeg(candidate, bytes, photo)
            else previewStaticImport(candidate, bytes, photo)
        admitted.bitmap.recycle()
    }
    val copies = if (practice == null) {
        val media = OrganizationPhotoCopyMedia(privateDirectory, sync, rename)
        val journal = RoomPhotoCopyStore(transactions, database.organization(), database.photoImports(),
            database.photoCopies(), database.photoTrash(), media::prepare, { sync(privateDirectory) },
            media::discardUnpublished, database.organizationTreeTrash())
        val pendingCopy = context.getSharedPreferences("m2_copy_confirmation", Context.MODE_PRIVATE)
        OrganizationCopySession(journal, object : OrganizationCopyCheckpoint {
            override fun read(): UUID? = pendingCopy.getString("operation", null)?.let(UUID::fromString)
            override fun write(id: UUID?) {
                val edit = pendingCopy.edit()
                if (id == null) edit.remove("operation") else edit.putString("operation", id.toString())
                if (!edit.commit()) throw PhotoCopyCheckpointUnavailable()
            }
        }) { expected ->
            val fresh = imports.list()
            val confirmed = fresh.confirmed.toHashSet()
            val needsRecovery = fresh.confirmedWithRecoverySources.toHashSet()
            if (expected.any { (id, location) ->
                id !in confirmed || id in needsRecovery || fresh.placements[id.name] != location
            }) throw PhotoCopyConflict()
        }
    } else null
    val trash = PhotoTrashStore(transactions, database.organization(), database.photoTrash(),
        database.photoCopies(), database.organizationTreeTrash()) { sync(privateDirectory) }
    val backupStartup = if (context.backupStartupProtectionEnabled())
        PortableBackupStartup { backup.reconcileZip64CandidatePublication() } else null
    val treeTrash = if (context.portableBackupTrialEnabled()) OrganizationTreeTrashStore(transactions,
        database.organization(), database.organizationTreeTrash(), database.photoCopies(),
        database.photoTrash(), { !imports.hasBackupDrafts() }, { sync(privateDirectory) }) else null
    return DocumentStorage(synthetic, imports, organization, backup, copies, trash, backupStartup, treeTrash,
        editors)
}

internal fun openDocumentDatabase(context: Context, file: File): DocumentDatabase =
    Room.databaseBuilder<DocumentDatabase>(context, file.absolutePath)
        .setDriver(BundledSQLiteDriver())
        .addMigrations(PHOTO_CATALOG_MIGRATION, ORGANIZATION_MIGRATION, PHOTO_COPY_MIGRATION,
            PHOTO_TRASH_MIGRATION, BACKUP_COPY_RECEIPT_MIGRATION, ORGANIZATION_TREE_TRASH_MIGRATION,
            ORGANIZATION_TREE_TRASH_RECEIPT_MIGRATION, TRASH_PHOTO_RETIREMENT_MIGRATION, TRASH_MEDIA_CLEANUP_MIGRATION,
            TRASH_GROUP_RETIREMENT_MIGRATION, TRASH_RETAINED_COPY_PROOF_MIGRATION, RETIRED_COPY_TARGET_MIGRATION,
            BACKUP_IMPORT_HISTORY_MIGRATION, BACKUP_ARCHIVED_HISTORY_MIGRATION, BACKUP_DIRECT_RESTORE_RECEIPT_MIGRATION,
            BACKUP_DIRECT_RESTORE_EVIDENCE_MIGRATION)
        .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()

internal fun rejectTrashFixtureDatabaseLinks(path: File) {
    for (suffix in listOf("", "-journal", "-wal", "-shm")) {
        val candidate = File(path.parentFile, path.name + suffix)
        check(candidate.absoluteFile == candidate.canonicalFile &&
            !java.nio.file.Files.isSymbolicLink(candidate.toPath()))
    }
}

internal class RoomDocumentTransactions(private val database: DocumentDatabase) : DocumentTransactions {
    /** Receipt and document DAOs are derived from this one Room instance,
     * inside the same transaction. A caller cannot inject a different DAO. */
    suspend fun <T> writeTrashRetirement(
        expected: File, block: suspend DocumentDao.(TrashRetirementDaos) -> T,
    ): T {
        rejectTrashFixtureDatabaseLinks(expected)
        return writeChecked(expected) {
            rejectTrashFixtureDatabaseLinks(expected)
            block(this, TrashRetirementDaos(database.trashPhotoRetirement(), BackupCutDaos(
                database.organization(), database.photoImports(), database.backupCatalog(), database.photoCopies(),
                database.photoTrash(), database.organizationTreeTrash(),
            )))
        }
    }

    suspend fun <T> readTrashRetirement(block: suspend TrashPhotoRetirementDao.() -> T): T =
        read { block(database.trashPhotoRetirement()) }

    suspend fun <T> readCheckedTrashRetirement(
        expected: File, block: suspend TrashPhotoRetirementDao.() -> T,
    ): T = database.useReaderConnection { connection ->
        connection.withTransaction(DEFERRED) {
            rejectTrashFixtureDatabaseLinks(expected)
            connection.requireTrashDatabase(expected)
            block(database.trashPhotoRetirement())
        }
    }

    private suspend fun androidx.room3.PooledConnection.requireTrashDatabase(expected: File) {
        val actual = usePrepared("PRAGMA database_list") { statement ->
            var path: String? = null
            while (statement.step()) {
                if (statement.getText(1) == "main") path = statement.getText(2)
            }
            path
        }
        if (actual.isNullOrEmpty() || File(actual).canonicalFile != expected) throw TrashPhotoRetirementConflict()
    }

    // Derived from this same Room instance; call only inside its transaction.
    val importedBackupHistory: BackupImportHistoryDao get() = database.backupImportHistory()
    val directRestoreReceipts: BackupDirectRestoreReceiptDao get() = database.backupDirectRestoreReceipts()

    suspend fun hasCompletedPhotoRetirement(id: String): Boolean =
        database.trashPhotoRetirement().hasCompletedPhotoRetirement(id)

    // Call while holding this workspace's writer, so retirement cannot
    // change between this check and the import commit.
    suspend fun hasPendingTrashMediaCleanup(): Boolean =
        database.trashPhotoRetirement().hasPendingMediaCleanup()

    override suspend fun hasRetiredPhotos(): Boolean =
        database.trashPhotoRetirement().hasAnyRetirement() || database.photoCopies().retiredTargetCount() != 0

    override suspend fun isRetiredPhotoIdentity(documentId: String, mediaId: UUID?): Boolean =
        database.trashPhotoRetirement().hasRetiredIdentity(documentId, mediaId?.toString()) ||
            database.photoCopies().hasRetiredTarget(documentId)

    override suspend fun <T> read(block: suspend DocumentDao.() -> T): T =
        database.useReaderConnection { connection ->
            connection.withTransaction(DEFERRED) { block(database.documents()) }
        }

    override suspend fun <T> write(block: suspend DocumentDao.() -> T): T = writeChecked(null, block)

    private suspend fun <T> writeChecked(expectedFixture: File?, block: suspend DocumentDao.() -> T): T =
        database.useWriterConnection { connection ->
            // Room configures FULL in rollback journal mode. Verify it on
            // the actual writer rather than assuming a SQLite or Room default.
            storagePhase(StoragePhase.DB_JOURNAL_MODE) {
                check(connection.usePrepared("PRAGMA journal_mode = TRUNCATE") { it.step() && it.getText(0) == "truncate" })
            }
            storagePhase(StoragePhase.DB_SYNC_MODE) {
                check(connection.usePrepared("PRAGMA synchronous") { it.step() && it.getLong(0) == 2L })
            }
            connection.withTransaction(IMMEDIATE) {
                if (expectedFixture != null) connection.requireTrashDatabase(expectedFixture)
                block(database.documents())
            }
        }
}
