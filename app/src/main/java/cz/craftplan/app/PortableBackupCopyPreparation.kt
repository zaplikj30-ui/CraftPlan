package cz.craftplan.app

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class PortableBackupCopyPreview(
    val customers: Int,
    val jobs: Int,
    val folders: Int,
    val photos: Int,
    val revisions: Int,
    val photosInTrash: Int,
    val includesTrash: Boolean,
    val mediaBytes: Long,
    val revisionBytes: Long,
    val jobsInTrash: Int = 0,
    val foldersInTrash: Int = 0,
)

/** Only private, verified data crosses the confirmation boundary. This object
 * neither publishes to Room nor accepts a second provider read on confirmation. */
internal class PortableBackupPreparedCopy private constructor(
    private val stage: File,
    private val plan: PortableBackupCopyPlan,
    private val media: Map<UUID, File>,
    val preview: PortableBackupCopyPreview,
    val archiveSha256: String,
    private val owner: Any?,
    private val history: PortableBackupHistoryImportPlan?,
) : Closeable {
    private val claimed = AtomicBoolean(false)

    internal val hasHistory: Boolean get() = history != null

    internal fun encodeHistory(operation: UUID): ByteArray? = history?.let {
        ImportedCopyHistoryCodec.encode(ImportedCopyHistoryEvidence.fromPlan(operation, it))
    }

    internal fun requireOwner(expected: Any) {
        check(owner === expected) { "Backup candidate belongs to a different workspace" }
    }

    /** Provides the verified private stage exactly once. The publisher must
     * enforce its own durable journal, live collision checks and space checks.
     * Call on the storage dispatcher: this streams the media through SHA-256. */
    internal suspend fun <T> consume(
        checkpoint: () -> Unit = {},
        use: suspend (BackupCut, Map<StoredPhoto, File>) -> T,
    ): T {
        check(claimed.compareAndSet(false, true)) { "Backup candidate was already used or discarded" }
        try {
            val context = currentCoroutineContext()
            fun checkActive() {
                context.ensureActive()
                checkpoint()
            }
            checkActive()
            val files = plan.photosBySourceMediaId.map { (id, photo) ->
                val file = media.getValue(id)
                if (!verified(file, photo, ::checkActive)) throw InvalidPortableBackup("Private copy stage changed")
                photo to file
            }.toMap()
            checkActive()
            return use(plan.remapped, files)
        } finally {
            clean(stage, media.values)
        }
    }

    override fun close() {
        if (claimed.compareAndSet(false, true)) clean(stage, media.values)
    }

    companion object {
        internal fun prepare(
            scratch: File,
            availableBytes: () -> Long,
            verifyPhoto: (StoredPhoto, ByteArray) -> Unit,
            control: PortableBackupRestoreControl? = null,
            checkpoint: () -> Unit = {},
            owner: Any? = null,
            allowOrganizationTrash: Boolean = false,
            allowHistoryForFixture: Boolean = false,
            openSource: () -> InputStream,
        ): PortableBackupPreparedCopy {
            fun checkActive() {
                checkpoint()
                control?.checkpoint()
            }
            checkActive()
            // The caller supplies the existing leased, app-private backup
            // scratch area. Same name/contents as restore so its existing
            // process-death cleanup recognizes this disposable stage.
            val stage = Files.createTempDirectory(scratch.toPath(), ".craftplan-restore-").toFile()
            val zip = File(stage, "incoming.zip")
            val media = linkedMapOf<UUID, File>()
            val archiveHash = MessageDigest.getInstance("SHA-256")
            var retained = false
            try {
                DigestInputStream(openSource(), archiveHash).use { source ->
                    FileOutputStream(zip).use { output ->
                        receivePortableBackup(source, output, PortableBackupArchivePolicy.ZIP64_CANDIDATE.maxBytes,
                            availableBytes, ::checkActive) { control?.reportReceived(it) }
                    }
                }
                control?.beginValidation()
                val original = PortableBackupArchive.readZip64ForCopyPreparation(zip, beforeStagingMedia = { bytes ->
                    checkActive()
                    if (availableBytes() < bytes + 16L * 1024 * 1024) throw PhotoSpaceUnavailable()
                }, stageMedia = { photo, bytes ->
                    checkActive()
                    verifyPhoto(photo, bytes)
                    checkActive()
                    val file = File(stage, photo.mediaId.toString())
                    check(media.put(photo.mediaId, file) == null)
                    FileOutputStream(file).use { output ->
                        output.write(bytes)
                        output.fd.sync()
                    }
                }, checkpoint = ::checkActive, allowOrganizationTrash = allowOrganizationTrash,
                    allowHistoryForFixture = allowHistoryForFixture)
                Files.delete(zip.toPath())
                checkActive()
                val digest = archiveHash.digest().joinToString("") { "%02x".format(it) }
                val history = if (allowHistoryForFixture && original.copyOperations.isNotEmpty())
                    planPortableBackupHistoryImport(original, digest, checkpoint = ::checkActive) else null
                val plan = history?.content ?: planPortableBackupCopy(original, checkpoint = ::checkActive,
                    allowOrganizationTrash = allowOrganizationTrash)
                val remapped = plan.remapped
                val trashedNodes = if (remapped.organizationTrash.isEmpty()) emptySet()
                    else OrganizationTrashTree.build(remapped.nodes, remapped.organizationTrash).hiddenIds
                val preview = PortableBackupCopyPreview(
                    customers = remapped.nodes.count { it.kind == OrganizationKind.CUSTOMER },
                    jobs = remapped.nodes.count { it.kind == OrganizationKind.JOB },
                    folders = remapped.nodes.count { it.kind == OrganizationKind.FOLDER },
                    photos = remapped.documents.size,
                    revisions = remapped.documents.sumOf { it.revisions.size },
                    photosInTrash = remapped.trashEntries.count { !it.restoredToRecovery } +
                        remapped.documents.count { it.nodeId in trashedNodes },
                    includesTrash = remapped.includesTrash,
                    mediaBytes = plan.photosBySourceMediaId.values.sumOf { it.size.toLong() },
                    revisionBytes = remapped.documents.sumOf { it.revisions.sumOf { row -> row.snapshot.size.toLong() } },
                    jobsInTrash = remapped.nodes.count { it.id in trashedNodes && it.kind == OrganizationKind.JOB },
                    foldersInTrash = remapped.nodes.count { it.id in trashedNodes && it.kind == OrganizationKind.FOLDER },
                )
                checkActive()
                return PortableBackupPreparedCopy(stage, plan, media.toMap(), preview, digest, owner, history)
                    .also { retained = true }
            } finally {
                if (!retained) clean(stage, media.values + zip)
            }
        }

        private fun clean(stage: File, files: Collection<File>) {
            // Do not turn a verified publication into a reported failure if
            // temporary cleanup fails. The next scratch lease retries it.
            files.forEach { it.delete() }
            stage.delete()
        }

        private fun verified(file: File, photo: StoredPhoto, checkpoint: () -> Unit): Boolean {
            val path = file.toPath()
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) != photo.size.toLong()) return false
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var remaining = photo.size
            Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                while (remaining > 0) {
                    checkpoint()
                    val n = input.read(buffer, 0, minOf(remaining, buffer.size))
                    if (n <= 0) return false
                    hash.update(buffer, 0, n)
                    remaining -= n
                }
                if (input.read() != -1) return false
            }
            return hash.digest().joinToString("") { "%02x".format(it) } == photo.sha256
        }
    }
}
