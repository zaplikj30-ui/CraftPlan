package cz.craftplan.app

import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.async.executeSQL
import androidx.sqlite.async.prepare
import androidx.sqlite.async.step

internal const val SYNTHETIC_DOCUMENT_ID = "craftplan-synthetic-workbench"

@Entity(tableName = "document_head")
internal data class DocumentHead(
    @PrimaryKey val documentId: String,
    val storageGeneration: String,
    val revisionId: String?,
    val previousRevisionId: String?,
)

@Entity(tableName = "document_revision", indices = [Index(value = ["saveOperationId"], unique = true)])
internal data class DocumentRevision(
    @PrimaryKey val revisionId: String,
    val documentId: String,
    val storageGeneration: String,
    val previousRevisionId: String?,
    val saveOperationId: String,
    val editGeneration: Long,
    val snapshotDigest: String,
    val snapshot: ByteArray,
)

// Keep recovery metadata readable without materializing an oversized, corrupt BLOB.
private const val REVISION_COLUMNS = "revisionId, documentId, storageGeneration, previousRevisionId, " +
    "saveOperationId, editGeneration, snapshotDigest, " +
    "CASE WHEN length(snapshot) <= $MAX_SNAPSHOT_BYTES THEN snapshot ELSE X'' END AS snapshot"

@Dao
internal interface DocumentDao {
    @Query("""SELECT documentId FROM document_head WHERE revisionId IS NOT NULL
        AND documentId != '$SYNTHETIC_DOCUMENT_ID' ORDER BY rowid""")
    suspend fun confirmedPhotoIds(): List<String>

    @Query("SELECT * FROM document_head WHERE documentId = :documentId")
    suspend fun head(documentId: String): DocumentHead?

    @Query("SELECT $REVISION_COLUMNS FROM document_revision WHERE revisionId = :id")
    suspend fun revision(id: String): DocumentRevision?

    @Query("SELECT $REVISION_COLUMNS FROM document_revision WHERE saveOperationId = :id")
    suspend fun operation(id: String): DocumentRevision?

    @Query("SELECT EXISTS(SELECT 1 FROM document_revision WHERE documentId = :documentId)")
    suspend fun hasRevisions(documentId: String): Boolean

    @Query("SELECT COUNT(*) FROM document_revision WHERE documentId = :documentId")
    suspend fun revisionCount(documentId: String): Long

    @Insert
    suspend fun insertHead(head: DocumentHead)

    @Insert
    suspend fun insertRevision(revision: DocumentRevision)

    @Query(
        """UPDATE document_head SET revisionId = :target, previousRevisionId = :expected
           WHERE documentId = :documentId AND storageGeneration = :generation
             AND revisionId IS :expected""",
    )
    suspend fun publish(documentId: String, generation: String, expected: String?, target: String): Int
}

@Entity(tableName = "photo_import")
internal data class PhotoImportRow(
    @PrimaryKey val photoId: String,
    val metadata: ByteArray,
)

internal const val MAX_IMPORT_CATALOG_BYTES = 24 * 1024

@Dao
internal interface PhotoImportDao {
    @Query("SELECT * FROM photo_import WHERE photoId = :id AND length(metadata) <= $MAX_IMPORT_CATALOG_BYTES")
    suspend fun find(id: String): PhotoImportRow?

    @Query("SELECT EXISTS(SELECT 1 FROM photo_import WHERE photoId = :id)")
    suspend fun exists(id: String): Boolean

    @Query("""SELECT EXISTS(SELECT 1 FROM photo_import AS p
        LEFT JOIN document_head AS h ON h.documentId = p.photoId
        WHERE h.revisionId IS NULL)""")
    suspend fun hasUnownedTrashCatalog(): Boolean

    @Insert
    suspend fun insert(row: PhotoImportRow)

    @Query("DELETE FROM photo_import WHERE photoId = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM document_head WHERE documentId = :id AND revisionId IS NULL")
    suspend fun deleteEmptyHead(id: String)
}

internal val PHOTO_CATALOG_MIGRATION = object : Migration(1, 2) {
    override suspend fun migrate(connection: SQLiteConnection) {
        // Room has already opened an EXCLUSIVE migration transaction. Read back the
        // settings on its connection before executing any schema changes.
        storagePhase(StoragePhase.DB_JOURNAL_MODE) {
            check(connection.prepare("PRAGMA journal_mode").use { it.step() && it.getText(0) == "truncate" })
        }
        storagePhase(StoragePhase.DB_SYNC_MODE) {
            check(connection.prepare("PRAGMA synchronous").use { it.step() && it.getLong(0) == 2L })
        }
        connection.executeSQL(PHOTO_CATALOG_SCHEMA)
    }
}

internal const val PHOTO_CATALOG_SCHEMA =
    "CREATE TABLE IF NOT EXISTS `photo_import` (`photoId` TEXT NOT NULL, `metadata` BLOB NOT NULL, PRIMARY KEY(`photoId`))"

internal val ORGANIZATION_MIGRATION = object : Migration(2, 3) {
    override suspend fun migrate(connection: SQLiteConnection) {
        storagePhase(StoragePhase.DB_JOURNAL_MODE) {
            check(connection.prepare("PRAGMA journal_mode").use { it.step() && it.getText(0) == "truncate" })
        }
        storagePhase(StoragePhase.DB_SYNC_MODE) {
            check(connection.prepare("PRAGMA synchronous").use { it.step() && it.getLong(0) == 2L })
        }
        for (statement in ORGANIZATION_SCHEMA) connection.executeSQL(statement)
    }
}

internal val ORGANIZATION_SCHEMA = listOf(
    """CREATE TABLE `organization_node` (
        `id` TEXT NOT NULL, `parentId` TEXT, `kindCode` INTEGER NOT NULL,
        `name` TEXT, `address` TEXT, `note` TEXT, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`),
        FOREIGN KEY(`parentId`) REFERENCES `organization_node`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION)""",
    "CREATE INDEX `index_organization_node_parentId` ON `organization_node` (`parentId`)",
    """CREATE TABLE `photo_placement` (`photoId` TEXT NOT NULL, `nodeId` TEXT NOT NULL, PRIMARY KEY(`photoId`),
        FOREIGN KEY(`nodeId`) REFERENCES `organization_node`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION)""",
    "CREATE INDEX `index_photo_placement_nodeId` ON `photo_placement` (`nodeId`)",
)

internal val PHOTO_COPY_MIGRATION = object : Migration(3, 4) {
    override suspend fun migrate(connection: SQLiteConnection) {
        storagePhase(StoragePhase.DB_JOURNAL_MODE) {
            check(connection.prepare("PRAGMA journal_mode").use { it.step() && it.getText(0) == "truncate" })
        }
        storagePhase(StoragePhase.DB_SYNC_MODE) {
            check(connection.prepare("PRAGMA synchronous").use { it.step() && it.getLong(0) == 2L })
        }
        for (statement in PHOTO_COPY_SCHEMA) connection.executeSQL(statement)
    }
}

internal val PHOTO_COPY_SCHEMA = listOf(
    """CREATE TABLE `photo_copy_operation` (
        `operationId` TEXT NOT NULL, `intent` BLOB NOT NULL, `fingerprint` TEXT,
        PRIMARY KEY(`operationId`))""",
    """CREATE TABLE `photo_copy_origin` (
        `targetId` TEXT NOT NULL, `operationId` TEXT NOT NULL, `sourceId` TEXT NOT NULL,
        `sourceRevision` TEXT NOT NULL, PRIMARY KEY(`targetId`),
        FOREIGN KEY(`operationId`) REFERENCES `photo_copy_operation`(`operationId`) ON UPDATE NO ACTION ON DELETE NO ACTION)""",
    "CREATE INDEX `index_photo_copy_origin_operationId` ON `photo_copy_origin` (`operationId`)",
)

internal val PHOTO_TRASH_MIGRATION = object : Migration(4, 5) {
    override suspend fun migrate(connection: SQLiteConnection) {
        storagePhase(StoragePhase.DB_JOURNAL_MODE) {
            check(connection.prepare("PRAGMA journal_mode").use { it.step() && it.getText(0) == "truncate" })
        }
        storagePhase(StoragePhase.DB_SYNC_MODE) {
            check(connection.prepare("PRAGMA synchronous").use { it.step() && it.getLong(0) == 2L })
        }
        connection.executeSQL(PHOTO_TRASH_SCHEMA)
    }
}

internal const val PHOTO_TRASH_SCHEMA = """CREATE TABLE `photo_trash` (
    `photoId` TEXT NOT NULL, `originalNodeId` TEXT, `token` TEXT NOT NULL,
    `trashedAt` INTEGER NOT NULL, `restoredToRecovery` INTEGER NOT NULL, PRIMARY KEY(`photoId`),
    FOREIGN KEY(`photoId`) REFERENCES `document_head`(`documentId`) ON UPDATE NO ACTION ON DELETE NO ACTION)"""

@Dao
internal interface BackupCatalogDao {
    @Query("""SELECT EXISTS(SELECT 1 FROM document_head WHERE documentId != '$SYNTHETIC_DOCUMENT_ID'
        UNION ALL SELECT 1 FROM document_revision WHERE documentId != '$SYNTHETIC_DOCUMENT_ID'
        UNION ALL SELECT 1 FROM photo_import UNION ALL SELECT 1 FROM organization_node
        UNION ALL SELECT 1 FROM photo_placement UNION ALL SELECT 1 FROM photo_copy_operation
        UNION ALL SELECT 1 FROM photo_trash UNION ALL SELECT 1 FROM organization_tree_trash
        UNION ALL SELECT 1 FROM organization_tree_trash_restore_receipt
        UNION ALL SELECT 1 FROM trash_photo_retirement UNION ALL SELECT 1 FROM trash_group_retirement
        UNION ALL SELECT 1 FROM trash_node_retirement UNION ALL SELECT 1 FROM photo_copy_retired_target)""")
    suspend fun hasNonSyntheticWork(): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM organization_tree_trash)")
    suspend fun hasOrganizationTrash(): Boolean
}

// Local acknowledgement only. Not a portable business record and not a
// reference to editable or removable photos.
@Entity(tableName = "backup_copy_receipt")
internal data class BackupCopyReceipt(
    @PrimaryKey val operationId: String,
    val archiveSha256: String,
    val photoCount: Int,
    val organizationNodeCount: Int,
)

@Dao
internal interface BackupCopyReceiptDao {
    @Query("SELECT * FROM backup_copy_receipt WHERE operationId = :operationId")
    suspend fun find(operationId: String): BackupCopyReceipt?

    @Insert
    suspend fun insert(receipt: BackupCopyReceipt)
}

/** Archive-only evidence linked to successful backup import, not Gallery or Trash. */
@Entity(tableName = "backup_import_history", foreignKeys = [
    ForeignKey(entity = BackupCopyReceipt::class, parentColumns = ["operationId"], childColumns = ["operationId"]),
])
internal data class BackupImportHistoryRow(@PrimaryKey val operationId: String, val evidence: ByteArray)

// Recovered archive evidence is deliberately not a receipt for a local copy attempt.
@Entity(tableName = "backup_archived_history")
internal data class BackupArchivedHistoryRow(
    @PrimaryKey val operationId: String,
    val archiveSha256: String,
    val evidence: ByteArray,
)

internal data class BackupHistoryBundleBinding(val operationId: String, val archiveSha256: String)

@Dao
internal interface BackupImportHistoryDao {
    @Query("SELECT EXISTS(SELECT 1 FROM backup_import_history)")
    suspend fun hasHistory(): Boolean

    @Query("SELECT evidence FROM backup_import_history WHERE operationId = :operationId")
    suspend fun evidence(operationId: String): ByteArray?

    @Insert
    suspend fun insert(row: BackupImportHistoryRow)

    @Query("SELECT EXISTS(SELECT 1 FROM backup_archived_history)")
    suspend fun hasArchived(): Boolean

    @Query("SELECT COUNT(*) FROM backup_import_history")
    suspend fun importedCount(): Long

    @Query("SELECT COUNT(*) FROM backup_archived_history")
    suspend fun archivedCount(): Long

    @Query("SELECT COALESCE(SUM(length(evidence)), 0) FROM backup_import_history")
    suspend fun importedBytes(): Long

    @Query("SELECT COALESCE(SUM(length(evidence)), 0) FROM backup_archived_history")
    suspend fun archivedBytes(): Long

    @Query("""SELECT h.operationId, r.archiveSha256 FROM backup_import_history h
        INNER JOIN backup_copy_receipt r ON r.operationId = h.operationId ORDER BY h.operationId""")
    suspend fun importedBindings(): List<BackupHistoryBundleBinding>

    @Query("SELECT operationId, archiveSha256 FROM backup_archived_history ORDER BY operationId")
    suspend fun archivedBindings(): List<BackupHistoryBundleBinding>

    @Query("SELECT evidence FROM backup_archived_history WHERE operationId = :operationId")
    suspend fun archivedEvidence(operationId: String): ByteArray?

    @Insert
    suspend fun insertArchived(row: BackupArchivedHistoryRow)
}

internal val BACKUP_COPY_RECEIPT_MIGRATION = object : Migration(5, 6) {
    override suspend fun migrate(connection: SQLiteConnection) {
        storagePhase(StoragePhase.DB_JOURNAL_MODE) {
            check(connection.prepare("PRAGMA journal_mode").use { it.step() && it.getText(0) == "truncate" })
        }
        storagePhase(StoragePhase.DB_SYNC_MODE) {
            check(connection.prepare("PRAGMA synchronous").use { it.step() && it.getLong(0) == 2L })
        }
        connection.executeSQL("""CREATE TABLE `backup_copy_receipt` (
            `operationId` TEXT NOT NULL, `archiveSha256` TEXT NOT NULL,
            `photoCount` INTEGER NOT NULL, `organizationNodeCount` INTEGER NOT NULL,
            PRIMARY KEY(`operationId`))""")
    }
}

internal val ORGANIZATION_TREE_TRASH_MIGRATION = object : Migration(6, 7) {
    override suspend fun migrate(connection: SQLiteConnection) {
        storagePhase(StoragePhase.DB_JOURNAL_MODE) {
            check(connection.prepare("PRAGMA journal_mode").use { it.step() && it.getText(0) == "truncate" })
        }
        storagePhase(StoragePhase.DB_SYNC_MODE) {
            check(connection.prepare("PRAGMA synchronous").use { it.step() && it.getLong(0) == 2L })
        }
        connection.executeSQL("""CREATE TABLE `organization_tree_trash` (
            `rootId` TEXT NOT NULL, `originalParentId` TEXT NOT NULL,
            `token` TEXT NOT NULL, `trashedAt` INTEGER NOT NULL, PRIMARY KEY(`rootId`),
            FOREIGN KEY(`rootId`) REFERENCES `organization_node`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION,
            FOREIGN KEY(`originalParentId`) REFERENCES `organization_node`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
        connection.executeSQL("""CREATE INDEX `index_organization_tree_trash_originalParentId`
            ON `organization_tree_trash` (`originalParentId`)""")
        connection.executeSQL("""CREATE UNIQUE INDEX `index_organization_tree_trash_token`
            ON `organization_tree_trash` (`token`)""")
    }
}

internal val ORGANIZATION_TREE_TRASH_RECEIPT_MIGRATION = object : Migration(7, 8) {
    override suspend fun migrate(connection: SQLiteConnection) {
        storagePhase(StoragePhase.DB_JOURNAL_MODE) {
            check(connection.prepare("PRAGMA journal_mode").use { it.step() && it.getText(0) == "truncate" })
        }
        storagePhase(StoragePhase.DB_SYNC_MODE) {
            check(connection.prepare("PRAGMA synchronous").use { it.step() && it.getLong(0) == 2L })
        }
        connection.executeSQL("""CREATE TABLE `organization_tree_trash_restore_receipt` (
            `token` TEXT NOT NULL, `rootId` TEXT NOT NULL, `originalParentId` TEXT NOT NULL,
            `trashedAt` INTEGER NOT NULL, PRIMARY KEY(`token`))""")
    }
}

internal val TRASH_PHOTO_RETIREMENT_MIGRATION = object : Migration(8, 9) {
    override suspend fun migrate(connection: SQLiteConnection) {
        storagePhase(StoragePhase.DB_JOURNAL_MODE) {
            check(connection.prepare("PRAGMA journal_mode").use { it.step() && it.getText(0) == "truncate" })
        }
        storagePhase(StoragePhase.DB_SYNC_MODE) {
            check(connection.prepare("PRAGMA synchronous").use { it.step() && it.getLong(0) == 2L })
        }
        connection.executeSQL("""CREATE TABLE `trash_retirement_workspace` (
            `slot` INTEGER NOT NULL, `workspaceId` TEXT NOT NULL, PRIMARY KEY(`slot`))""")
        connection.executeSQL("""CREATE TABLE `trash_photo_retirement` (
            `operationId` TEXT NOT NULL, `workspaceId` TEXT NOT NULL, `scopeSha256` TEXT NOT NULL,
            `requestSha256` TEXT NOT NULL,
            `documentId` TEXT NOT NULL, `mediaId` TEXT NOT NULL, `mediaSha256` TEXT NOT NULL,
            `mediaBytes` INTEGER NOT NULL, PRIMARY KEY(`operationId`))""")
    }
}

// A v9 receipt proves the catalog outcome but contains no original file identity.
internal val TRASH_MEDIA_CLEANUP_MIGRATION = object : Migration(9, 10) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.executeSQL("ALTER TABLE trash_photo_retirement ADD COLUMN cleanupName TEXT")
        connection.executeSQL("ALTER TABLE trash_photo_retirement ADD COLUMN cleanupFileKey TEXT")
        connection.executeSQL("ALTER TABLE trash_photo_retirement ADD COLUMN cleanupPhase INTEGER")
    }
}

internal val TRASH_GROUP_RETIREMENT_MIGRATION = object : Migration(10, 11) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.executeSQL("ALTER TABLE trash_photo_retirement ADD COLUMN batchOperation TEXT")
        connection.executeSQL("CREATE INDEX index_trash_photo_retirement_batchOperation ON trash_photo_retirement (batchOperation)")
        connection.executeSQL("""CREATE TABLE trash_group_retirement (
            operationId TEXT NOT NULL PRIMARY KEY, workspaceId TEXT NOT NULL, scopeSha256 TEXT NOT NULL,
            requestSha256 TEXT NOT NULL, nodeCount INTEGER NOT NULL, photoCount INTEGER NOT NULL,
            membersSha256 TEXT NOT NULL)""")
        connection.executeSQL("""CREATE TABLE trash_node_retirement (
            nodeId TEXT NOT NULL PRIMARY KEY, operationId TEXT NOT NULL)""")
        connection.executeSQL("CREATE INDEX index_trash_node_retirement_operationId ON trash_node_retirement (operationId)")
    }
}

internal val TRASH_RETAINED_COPY_PROOF_MIGRATION = object : Migration(11, 12) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.executeSQL("ALTER TABLE trash_group_retirement ADD COLUMN retainedCopyProofSha256 TEXT")
    }
}

internal val RETIRED_COPY_TARGET_MIGRATION = object : Migration(12, 13) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.executeSQL("""CREATE TABLE photo_copy_retired_target (
            targetId TEXT NOT NULL PRIMARY KEY, FOREIGN KEY(targetId)
            REFERENCES photo_copy_origin(targetId) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
    }
}

internal val BACKUP_IMPORT_HISTORY_MIGRATION = object : Migration(13, 14) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.executeSQL("""CREATE TABLE backup_import_history (
            operationId TEXT NOT NULL PRIMARY KEY, evidence BLOB NOT NULL,
            FOREIGN KEY(operationId) REFERENCES backup_copy_receipt(operationId) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
    }
}

internal val BACKUP_ARCHIVED_HISTORY_MIGRATION = object : Migration(14, 15) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.executeSQL("""CREATE TABLE backup_archived_history (
            operationId TEXT NOT NULL PRIMARY KEY, archiveSha256 TEXT NOT NULL, evidence BLOB NOT NULL)""")
    }
}

internal val BACKUP_DIRECT_RESTORE_RECEIPT_MIGRATION = object : Migration(15, 16) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.executeSQL("""CREATE TABLE backup_direct_restore_receipt (
            slot INTEGER NOT NULL PRIMARY KEY, operationId TEXT NOT NULL, backupId TEXT NOT NULL,
            snapshotCutId TEXT NOT NULL, photos INTEGER NOT NULL, includesTrash INTEGER NOT NULL,
            committed INTEGER NOT NULL)""")
    }
}

internal val BACKUP_DIRECT_RESTORE_EVIDENCE_MIGRATION = object : Migration(16, 17) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.executeSQL("""CREATE TABLE backup_direct_restore_evidence (
            slot INTEGER NOT NULL PRIMARY KEY, fingerprint TEXT NOT NULL)""")
        // A v16 receipt may be preserved for review, but cannot gain evidence retroactively.
    }
}

internal const val DOCUMENT_DATABASE_VERSION = 17

@Database(
    entities = [DocumentHead::class, DocumentRevision::class, PhotoImportRow::class,
        OrganizationNode::class, PhotoPlacement::class, PhotoCopyOperationRow::class, PhotoCopyOriginRow::class, PhotoCopyRetiredTarget::class,
        PhotoTrashEntry::class, BackupCopyReceipt::class, OrganizationTrashMarker::class, OrganizationTrashRestoreReceipt::class,
        TrashRetirementWorkspace::class, TrashPhotoRetirementReceipt::class, TrashGroupRetirementReceipt::class,
        TrashNodeRetirement::class, BackupImportHistoryRow::class, BackupArchivedHistoryRow::class,
        BackupDirectRestoreReceipt::class, BackupDirectRestoreEvidence::class],
    version = DOCUMENT_DATABASE_VERSION,
)
internal abstract class DocumentDatabase : RoomDatabase() {
    abstract fun documents(): DocumentDao
    abstract fun photoImports(): PhotoImportDao
    abstract fun organization(): OrganizationDao
    abstract fun backupCatalog(): BackupCatalogDao
    abstract fun photoCopies(): PhotoCopyDao
    abstract fun photoTrash(): PhotoTrashDao
    abstract fun backupCopyReceipts(): BackupCopyReceiptDao
    abstract fun backupDirectRestoreReceipts(): BackupDirectRestoreReceiptDao
    abstract fun backupImportHistory(): BackupImportHistoryDao
    abstract fun organizationTreeTrash(): OrganizationTreeTrashDao
    abstract fun trashPhotoRetirement(): TrashPhotoRetirementDao
}
