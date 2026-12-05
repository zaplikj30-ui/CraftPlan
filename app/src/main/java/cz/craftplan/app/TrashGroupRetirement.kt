package cz.craftplan.app

import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

/** Durable acknowledgement for a mixed catalog operation, including empty folders. */
@Entity(tableName = "trash_group_retirement")
internal data class TrashGroupRetirementReceipt(
    @PrimaryKey val operationId: String,
    val workspaceId: String,
    val scopeSha256: String,
    val requestSha256: String,
    val nodeCount: Int,
    val photoCount: Int,
    val membersSha256: String,
    val retainedCopyProofSha256: String? = null,
)

@Entity(tableName = "trash_node_retirement", indices = [Index("operationId")])
internal data class TrashNodeRetirement(@PrimaryKey val nodeId: String, val operationId: String)

internal data class PreparedTrashGroupRetirement(
    val workspaceId: String,
    val operationId: UUID,
    val selected: TrashPurgeSelection,
    val scopeSha256: String,
) {
    fun requestFingerprint(): String = trashGroupHash("craftplan-trash-group-request-1") {
        writeUTF(workspaceId)
        writeUTF(operationId.toString())
        writeUTF(scopeSha256)
        writeSelection(selected)
    }
}

internal fun TrashPurgeSelection.canonicalGroupSelection(): TrashPurgeSelection =
    TrashPurgeSelection(photos.sortedBy { it.photoId }, branches.sortedBy { it.rootId })

/** Scope has already passed complete manifest verification. In particular
 * media metadata and measurements are included in every snapshot digest.
 * Encode fixed fields with explicit null and list boundaries, not toString(). */
internal fun TrashPurgePreview.Scope.groupRetirementFingerprint(): String =
    trashGroupHash("craftplan-trash-group-scope-1") {
        writeSelection(selection)
        writeRows(nodes, DataOutputStream::writeNode)
        writeRows(contextNodes, DataOutputStream::writeNode)
        writeRows(contextTrashMarkers, DataOutputStream::writeBranch)
        writeRows(photosKeepingMissingOriginal, DataOutputStream::writePhotoMarker)
        writeRows(documents) { item ->
            writeUTF(item.head.documentId)
            writeUTF(item.head.storageGeneration)
            writeNullable(item.head.revisionId)
            writeNullable(item.head.previousRevisionId)
            writeNullable(item.placement)
            writeUTF(item.media.mediaId.toString())
            writeUTF(item.media.mediaFileName())
            writeInt(item.media.size)
            writeRows(item.revisionDigests) { (revision, digest) ->
                writeUTF(revision)
                writeUTF(digest)
            }
        }
        retainedCopyProofSha256?.let { writeUTF(it) }
    }

/** Bind the exact original members and their immutable local file proofs.
 * The phase is validated separately and may eventually transition. */
internal fun trashGroupMembersFingerprint(
    nodes: List<TrashNodeRetirement>, photos: List<TrashPhotoRetirementReceipt>,
    retainedCopyProofSha256: String? = null,
): String = trashGroupHash("craftplan-trash-group-members-1") {
    writeRows(nodes.sortedBy { it.nodeId }) {
        writeUTF(it.nodeId)
        writeUTF(it.operationId)
    }
    writeRows(photos.sortedBy { it.documentId }) {
        writeUTF(it.documentId)
        writeUTF(it.operationId)
        writeUTF(it.mediaId)
        writeUTF(it.mediaSha256)
        writeInt(it.mediaBytes)
        writeNullable(it.cleanupName)
        writeNullable(it.cleanupFileKey)
        writeNullable(it.batchOperation)
    }
    retainedCopyProofSha256?.let { writeUTF(it) }
}

internal fun trashGroupHash(domain: String, write: DataOutputStream.() -> Unit): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use {
        it.writeUTF(domain)
        it.write()
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun DataOutputStream.writeSelection(selection: TrashPurgeSelection) {
    val canonical = selection.canonicalGroupSelection()
    writeRows(canonical.photos, DataOutputStream::writePhotoMarker)
    writeRows(canonical.branches, DataOutputStream::writeBranch)
}

private fun DataOutputStream.writeNode(node: OrganizationNode) {
    writeUTF(node.id)
    writeNullable(node.parentId)
    writeInt(node.kindCode)
    writeNullable(node.name)
    writeNullable(node.address)
    writeNullable(node.note)
    writeLong(node.createdAt)
}

private fun DataOutputStream.writeBranch(marker: OrganizationTrashMarker) {
    writeUTF(marker.rootId)
    writeNullable(marker.originalParentId)
    writeUTF(marker.token)
    writeLong(marker.trashedAt)
}

private fun DataOutputStream.writePhotoMarker(marker: PhotoTrashEntry) {
    writeUTF(marker.photoId)
    writeNullable(marker.originalNodeId)
    writeUTF(marker.token)
    writeLong(marker.trashedAt)
    writeBoolean(marker.restoredToRecovery)
}

private fun DataOutputStream.writeNullable(value: String?) {
    writeBoolean(value != null)
    value?.let(::writeUTF)
}

private inline fun <T> DataOutputStream.writeRows(rows: List<T>, write: DataOutputStream.(T) -> Unit) {
    writeInt(rows.size)
    rows.forEach { write(it) }
}

/** Linear walk: reverse parent-first order so no live FK is removed. */
internal fun List<OrganizationNode>.trashLeavesFirst(): List<OrganizationNode> {
    val ids = mapTo(hashSetOf()) { it.id }
    val children = groupBy { it.parentId }
    val queue = ArrayDeque(filter { it.parentId !in ids })
    val ordered = arrayListOf<OrganizationNode>()
    while (queue.isNotEmpty()) {
        val node = queue.removeFirst()
        ordered += node
        queue.addAll(children[node.id].orEmpty())
    }
    if (ordered.size != size || ids.size != size) throw TrashPhotoRetirementConflict()
    return ordered.asReversed()
}
