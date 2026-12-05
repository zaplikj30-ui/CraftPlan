package cz.craftplan.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/** Separate local evidence, never a request, live Gallery receipt or Trash authority. */
internal data class ImportedCopyHistoryEvidence(
    val importOperation: UUID,
    val archiveId: String,
    val archiveCutId: String,
    val archiveSha256: String,
    val audit: List<ImportedBackupCopyAudit>,
    // IDs were once allocated here, unlike targets already missing in the source.
    val locallyRetiredTargets: Set<String> = emptySet(),
    // Explicitly left out of a previous exported selection, not deleted.
    val omittedArchiveTargets: Set<String> = emptySet(),
) {
    companion object {
        fun fromPlan(operation: UUID, plan: PortableBackupHistoryImportPlan) =
            ImportedCopyHistoryEvidence(operation, plan.archiveId, plan.archiveCutId, plan.archiveSha256, plan.audit)
    }
}

/** Advance only the local projection, based on positive evidence from the
 * same read transaction as the full cut. No storage is modified by this function. */
internal fun projectCompletedHistoryRetirements(
    cut: BackupCut,
    evidence: ImportedCopyHistoryEvidence,
    confirmedRemovedPhotos: Set<String>,
    confirmedRemovedNodes: Set<String>,
): ImportedCopyHistoryEvidence {
    val livePhotos = cut.documents.mapTo(hashSetOf()) { it.head.documentId }
    val liveNodes = cut.nodes.mapTo(hashSetOf()) { it.id }
    val retiredTargets = evidence.locallyRetiredTargets.toMutableSet()
    for (record in evidence.audit) for (link in record.links) {
        val target = link.localTargetId ?: continue
        if (target !in livePhotos && target !in retiredTargets) {
            if (target !in confirmedRemovedPhotos) throw InvalidPortableBackup("History target disappeared without retirement proof")
            retiredTargets += target
        }
    }
    return evidence.copy(locallyRetiredTargets = retiredTargets, audit = evidence.audit.map { entry ->
        val destination = entry.localDestinationId?.let {
            if (it in liveNodes) it
            else if (it in confirmedRemovedNodes) null
            else throw InvalidPortableBackup("History destination disappeared without retirement proof")
        }
        entry.copy(localDestinationId = destination, links = entry.links.map { link ->
            val source = link.localSourceId
            if (source == null || source in livePhotos) link
            else when (source) {
                in retiredTargets -> link.copy(localSourceRevisionId = null)
                in confirmedRemovedPhotos -> link.copy(localSourceId = null, localSourceRevisionId = null)
                else -> throw InvalidPortableBackup("History source disappeared without retirement proof")
            }
        })
    })
}

/** Export scope is a projection of the validated full catalog, not a local deletion. */
internal fun projectHistoryWithoutTrash(
    full: BackupCut,
    selected: BackupCut,
    history: List<ImportedCopyHistoryEvidence>,
): List<ImportedCopyHistoryEvidence> {
    check(full.includesTrash && !selected.includesTrash)
    val selectedPhotos = selected.documents.mapTo(hashSetOf()) { it.head.documentId }
    val omittedPhotos = full.documents.mapNotNullTo(hashSetOf()) {
        it.head.documentId.takeUnless(selectedPhotos::contains)
    }
    val selectedNodes = selected.nodes.mapTo(hashSetOf()) { it.id }
    return history.map { evidence ->
        val omitted = evidence.omittedArchiveTargets.toMutableSet()
        val audit = evidence.audit.map { entry ->
            entry.copy(localDestinationId = entry.localDestinationId?.takeIf(selectedNodes::contains),
                links = entry.links.map { link ->
                    var projected = link
                    if (link.localTargetId in omittedPhotos) {
                        omitted += link.archiveTargetId
                        projected = projected.copy(localTargetId = null)
                    }
                    if (link.localSourceId in omittedPhotos) {
                        projected = projected.copy(localSourceId = null, localSourceRevisionId = null)
                    }
                    projected
                })
        }
        evidence.copy(audit = audit, omittedArchiveTargets = omitted)
    }
}

/** Internal envelope prototype. Both encoding and decoding are bounded. The
 * checksum detects damaged storage; it does not authenticate a backup provider. */
internal object ImportedCopyHistoryCodec {
    private const val MAGIC = 0x43504845 // CPHE; distinct from Gallery CPCI
    private const val VERSION = 1
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_INTENT = 512 * 1024
    private const val SHA_BYTES = 32
    private const val MAX_ORIGINS = MAX_BACKUP_DOCUMENTS + MAX_BACKUP_RETIRED_COPY_TARGETS

    fun encode(evidence: ImportedCopyHistoryEvidence): ByteArray = checked {
        val records = validate(evidence)
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeId(evidence.importOperation.toString())
            out.writeId(evidence.archiveId)
            out.writeId(evidence.archiveCutId)
            out.writeUTF(evidence.archiveSha256)
            out.writeInt(evidence.audit.size)
            for ((index, item) in evidence.audit.withIndex()) {
                val operation = item.archiveOperation
                out.writeInt(records[index].size)
                out.write(records[index])
                out.writeUTF(operation.receipt.fingerprint)
                out.writeOptionalId(item.localDestinationId)
                for (link in item.links) {
                    out.writeId(link.archiveTargetId)
                    out.writeByte(when {
                        link.archiveTargetId in operation.retiredTargetIds -> 0
                        link.archiveTargetId in evidence.omittedArchiveTargets -> 3
                        link.localTargetId in evidence.locallyRetiredTargets -> 2
                        else -> 1
                    })
                    if (link.localTargetId != null) out.writeId(link.localTargetId)
                    out.writeOptionalId(link.localSourceId)
                    out.writeOptionalId(link.localSourceRevisionId)
                }
                checkFormat(buffer.size() <= MAX_BYTES - SHA_BYTES, "Imported history is too large")
            }
        }
        val payload = buffer.toByteArray()
        payload + digest(payload)
    }

    /** Caller supplies the original, locally recorded import operation and
     * source SHA. Never accepts an envelope as proof of a new import. */
    fun decode(encoded: ByteArray, expectedOperation: UUID, expectedArchiveSha256: String): ImportedCopyHistoryEvidence =
        checked {
            checkFormat(encoded.size in (SHA_BYTES + 1)..MAX_BYTES, "History size differs")
            val payload = encoded.copyOf(encoded.size - SHA_BYTES)
            checkFormat(MessageDigest.isEqual(digest(payload), encoded.copyOfRange(payload.size, encoded.size)),
                "History checksum differs")
            DataInputStream(ByteArrayInputStream(payload)).use { input ->
                checkFormat(input.readInt() == MAGIC && input.readInt() == VERSION, "Unknown history envelope")
                val operation = UUID.fromString(input.readId())
                val archiveId = input.readId()
                val cutId = input.readId()
                val archiveSha = input.readUTF()
                checkFormat(operation == expectedOperation && archiveSha == expectedArchiveSha256,
                    "History belongs to another import")
                val retiredLocally = hashSetOf<String>()
                val omitted = hashSetOf<String>()
                var origins = 0
                val count = input.readInt()
                checkFormat(count in 1..MAX_ORIGINS, "Wrong history operation count")
                val audit = List(count) {
                    val bytes = input.readInt()
                    checkFormat(bytes in 1..MAX_INTENT && bytes <= input.available(), "Invalid history intent length")
                    val intent = OrganizationPhotoCopyIntentCodec.decode(input.readNBytes(bytes))
                    origins += intent.sources.size
                    checkFormat(origins <= MAX_ORIGINS, "Wrong history origin count")
                    val fingerprint = input.readUTF()
                    val destination = input.readOptionalId()
                    val retiredAtSource = hashSetOf<String>()
                    val receiptLinks = mutableListOf<PhotoCopyOrigin>()
                    val links = intent.sources.map { pin ->
                        val archiveTarget = input.readId()
                        val localTarget = when (input.readUnsignedByte()) {
                            0 -> { retiredAtSource += archiveTarget; null }
                            1 -> input.readId()
                            2 -> input.readId().also {
                                checkFormat(retiredLocally.add(it), "Repeated locally retired target")
                            }
                            3 -> {
                                checkFormat(omitted.add(archiveTarget), "Repeated omitted archive target")
                                null
                            }
                            else -> invalid("Unknown history target state")
                        }
                        receiptLinks += PhotoCopyOrigin(archiveTarget, pin.head.documentId, checkNotNull(pin.head.revisionId))
                        ImportedBackupCopyLink(archiveTarget, localTarget, input.readOptionalId(), input.readOptionalId())
                    }
                    val receipt = PhotoCopyReceipt(intent.operationId, fingerprint, intent.destination, receiptLinks)
                    ImportedBackupCopyAudit(BackupCopyOperation(intent, receipt, retiredAtSource), destination, links)
                }
                checkFormat(input.read() == -1, "Trailing history data")
                ImportedCopyHistoryEvidence(operation, archiveId, cutId, archiveSha, audit, retiredLocally, omitted)
                    .also(::validate)
            }
        }

    private fun validate(evidence: ImportedCopyHistoryEvidence): List<ByteArray> {
        uuid(evidence.archiveId); uuid(evidence.archiveCutId)
        checkFormat(evidence.archiveSha256.length == 64 &&
            evidence.archiveSha256.all { it in "0123456789abcdef" }, "Invalid source checksum")
        checkFormat(evidence.audit.size in 1..MAX_ORIGINS, "Wrong history operation count")
        val archivedIds = hashSetOf(evidence.archiveId, evidence.archiveCutId, evidence.importOperation.toString())
        val declared = hashSetOf<String>()
        val copies = ArrayList<BackupCopyOperation>(evidence.audit.size)
        val encoded = ArrayList<ByteArray>(evidence.audit.size)
        var origins = 0
        for (item in evidence.audit) {
            val op = item.archiveOperation
            val intentBytes = OrganizationPhotoCopyIntentCodec.encode(op.intent)
            origins += op.intent.sources.size
            checkFormat(origins <= MAX_ORIGINS && item.links.size == op.intent.sources.size &&
                op.receipt.origins.size == item.links.size, "Wrong history origin count")
            archivedIds += op.intent.operationId.toString()
            archivedIds += op.intent.destination
            for (pin in op.intent.sources) {
                archivedIds += pin.head.documentId
                archivedIds += pin.head.storageGeneration
                pin.head.revisionId?.let(archivedIds::add)
                pin.head.previousRevisionId?.let(archivedIds::add)
                pin.placement?.let(archivedIds::add)
            }
            for (origin in op.receipt.origins) {
                archivedIds += origin.targetId
                if (origin.targetId !in op.retiredTargetIds) declared += origin.targetId
            }
            copies += op
            encoded += intentBytes
        }
        PortableBackupArchive.verifyCopyMetadata(copies, declared)
        checkFormat(declared.size <= MAX_BACKUP_DOCUMENTS, "Too many live archive targets")

        val forward = hashMapOf<Pair<String, String>, String?>()
        val reverse = hashMapOf<String, Pair<String, String>>()
        fun bind(type: String, archiveId: String, localId: String?) {
            val key = type to archiveId
            checkFormat(!forward.containsKey(key) || forward[key] == localId, "Inconsistent local history mapping")
            forward[key] = localId
            if (localId != null) {
                uuid(localId)
                checkFormat(localId !in archivedIds, "Archived ID cannot be local history")
                val previous = reverse.putIfAbsent(localId, key)
                checkFormat(previous == null || previous == key, "Reused local history identity")
            }
        }
        val retired = hashSetOf<String>()
        val live = hashSetOf<String>()
        val omitted = hashSetOf<String>()
        for (item in evidence.audit) {
            val op = item.archiveOperation
            bind("node", op.intent.destination, item.localDestinationId)
            for ((origin, link) in op.receipt.origins.zip(item.links)) {
                checkFormat(origin.targetId == link.archiveTargetId, "History target order differs")
                val retiredAtSource = origin.targetId in op.retiredTargetIds
                val intentionallyOmitted = origin.targetId in evidence.omittedArchiveTargets
                checkFormat(!(retiredAtSource && intentionallyOmitted) &&
                    (retiredAtSource || intentionallyOmitted) == (link.localTargetId == null), "Wrong target state")
                if (intentionallyOmitted) omitted += origin.targetId
                checkFormat(link.localSourceRevisionId == null || link.localSourceId != null,
                    "Source revision has no local photo")
                bind("photo", origin.sourceId, link.localSourceId)
                bind("revision", origin.sourceRevision, link.localSourceRevisionId)
                bind("photo", origin.targetId, link.localTargetId)
                link.localTargetId?.let {
                    if (it in evidence.locallyRetiredTargets) retired += it else live += it
                }
            }
        }
        checkFormat(retired == evidence.locallyRetiredTargets && live.intersect(retired).isEmpty(),
            "Unmatched retired local targets")
        checkFormat(omitted == evidence.omittedArchiveTargets, "Unmatched omitted archive targets")
        return encoded
    }

    private fun uuid(value: String): UUID = UUID.fromString(value).also {
        checkFormat(it.toString() == value, "Invalid history identity")
    }
    private fun DataOutputStream.writeId(value: String) {
        val id = uuid(value)
        writeLong(id.mostSignificantBits)
        writeLong(id.leastSignificantBits)
    }
    private fun DataInputStream.readId() = UUID(readLong(), readLong()).toString()
    private fun DataOutputStream.writeOptionalId(value: String?) {
        writeBoolean(value != null)
        if (value != null) writeId(value)
    }
    private fun DataInputStream.readOptionalId(): String? = when (readUnsignedByte()) {
        0 -> null
        1 -> readId()
        else -> invalid("Unknown optional history identifier")
    }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun checkFormat(condition: Boolean, reason: String) { if (!condition) invalid(reason) }
    private fun invalid(reason: String): Nothing = throw InvalidPortableBackup(reason)
    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (error: InvalidPortableBackup) {
        throw error
    } catch (error: IllegalArgumentException) {
        throw InvalidPortableBackup("Invalid imported history evidence", error)
    } catch (error: IOException) {
        throw InvalidPortableBackup("Invalid imported history evidence", error)
    }
}
