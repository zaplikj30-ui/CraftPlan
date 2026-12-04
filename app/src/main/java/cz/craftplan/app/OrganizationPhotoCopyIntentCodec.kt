package cz.craftplan.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID

/** Small versioned request for the future durable journal. No snapshots, files,
 * labels or paths are stored here; it cannot instruct the caller to publish. */
internal const val ORGANIZATION_COPY_MAX_SOURCES = 2_000

internal object OrganizationPhotoCopyIntentCodec {
    private const val MAGIC = 0x43504349 // CPCI
    private const val VERSION = 1
    private const val MAX_BYTES = 512 * 1024

    fun encode(intent: OrganizationPhotoCopyIntent): ByteArray {
        validate(intent)
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeUTF(intent.operationId.toString())
            out.writeUTF(intent.destination)
            out.writeInt(intent.sources.size)
            for ((head, placement) in intent.sources) {
                out.writeUTF(head.documentId)
                out.writeUTF(head.storageGeneration)
                out.writeUTF(checkNotNull(head.revisionId))
                out.writeOptionalUuid(head.previousRevisionId)
                out.writeOptionalUuid(placement)
            }
        }
        return buffer.toByteArray().also { require(it.size <= MAX_BYTES) }
    }

    fun decode(encoded: ByteArray): OrganizationPhotoCopyIntent {
        require(encoded.size in 1..MAX_BYTES)
        return DataInputStream(ByteArrayInputStream(encoded)).use { input ->
            require(input.readInt() == MAGIC && input.readInt() == VERSION)
            val operationId = UUID.fromString(input.readUuid())
            val destination = input.readUuid()
            val n = input.readInt().also { require(it in 1..ORGANIZATION_COPY_MAX_SOURCES) }
            val sources = List(n) {
                PhotoCopySourcePin(
                    DocumentHead(input.readUuid(), input.readUuid(), input.readUuid(), input.readOptionalUuid()),
                    input.readOptionalUuid(),
                )
            }
            require(input.read() == -1)
            OrganizationPhotoCopyIntent(operationId, destination, sources).also(::validate)
        }
    }

    private fun validate(intent: OrganizationPhotoCopyIntent) {
        requireUuid(intent.destination)
        require(intent.sources.size in 1..ORGANIZATION_COPY_MAX_SOURCES)
        var previousId: String? = null
        for ((head, placement) in intent.sources) {
            requireUuid(head.documentId)
            require(previousId == null || head.documentId > previousId)
            previousId = head.documentId
            requireUuid(head.storageGeneration)
            requireUuid(requireNotNull(head.revisionId))
            head.previousRevisionId?.let(::requireUuid)
            require(head.previousRevisionId != head.revisionId)
            placement?.let(::requireUuid)
        }
    }

    private fun requireUuid(value: String): String {
        require(value.length == 36 && UUID.fromString(value).toString() == value)
        return value
    }

    private fun DataInputStream.readUuid() = requireUuid(readUTF())
    private fun DataInputStream.readOptionalUuid(): String? = when (readUnsignedByte()) {
        0 -> null
        1 -> readUuid()
        else -> throw IllegalArgumentException("Invalid stored copy request")
    }

    private fun DataOutputStream.writeOptionalUuid(value: String?) {
        writeBoolean(value != null)
        if (value != null) writeUTF(value)
    }
}
