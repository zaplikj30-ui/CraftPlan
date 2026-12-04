package cz.craftplan.app

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal data class ProductDiagnosticCapture(
    val samples: List<ProductEditorDiagnosticBuffer.Sample>,
    val dropped: Long,
)

internal data class ProductDiagnosticReport(
    val id: UUID,
    val savedAtMillis: Long,
    val capture: ProductDiagnosticCapture,
)

/** Private, bounded and separate from all document storage. Call only on an IO dispatcher. */
internal class ProductDiagnosticHistory(
    private val directory: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val syncDirectory: (File) -> Unit = {},
    private val replace: (File, File) -> Unit = { from, to ->
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    },
) {
    private val file get() = File(directory, "history-v1")

    class Full : IOException()

    fun list(): List<ProductDiagnosticReport> = synchronized(lock) { read() }

    fun save(capture: ProductDiagnosticCapture): List<ProductDiagnosticReport> = synchronized(lock) {
        val existing = read()
        if (existing.size >= LIMIT) throw Full()
        require(capture.samples.size in 1..ProductEditorDiagnosticBuffer.CAPACITY && capture.dropped >= 0)
        val time = clock()
        val id = UUID.randomUUID()
        val next = listOf(ProductDiagnosticReport(id, time, capture)) + existing
        write(next)
        next
    }

    /** Only IDs individually seen and confirmed by the user are removed. */
    fun delete(ids: Set<UUID>): List<ProductDiagnosticReport> = synchronized(lock) {
        val existing = read()
        val next = existing.filterNot { it.id in ids }
        if (next.size != existing.size) write(next)
        next
    }

    private fun read(): List<ProductDiagnosticReport> {
        val path = file
        if (!path.exists()) return emptyList()
        val bytes = path.inputStream().use { it.readNBytes(MAX_BYTES + 1) }
        if (bytes.size > MAX_BYTES) throw IOException("History too large")
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val timingSupported = when (input.readInt()) {
                MAGIC_V1 -> false
                MAGIC_V2 -> true
                else -> throw IOException("Unknown history format")
            }
            val count = input.readInt()
            if (count !in 0..LIMIT) throw IOException("Invalid history count")
            val ids = HashSet<UUID>()
            List(count) {
                val id = UUID(input.readLong(), input.readLong())
                if (!ids.add(id)) throw IOException("Invalid report identity")
                val time = input.readLong()
                val dropped = input.readLong()
                val sampleCount = input.readInt()
                if (dropped < 0 || sampleCount !in 1..ProductEditorDiagnosticBuffer.CAPACITY) {
                    throw IOException("Invalid report size")
                }
                val samples = List(sampleCount) {
                    val event = ProductEditorDiagnosticBuffer.Event.entries.getOrNull(input.readUnsignedByte())
                    val nanos = input.readLong()
                    if (event == null || nanos < 0) throw IOException("Invalid report event")
                    val timing = if (timingSupported) {
                        when (input.readUnsignedByte()) {
                            0 -> null
                            1 -> {
                                val duration = input.readLong()
                                val deadline = input.readLong()
                                if (!event.isLateFrame || deadline <= 0 || duration <= deadline) {
                                    throw IOException("Invalid frame timing")
                                }
                                ProductEditorDiagnosticBuffer.FrameTiming(duration, deadline)
                            }
                            else -> throw IOException("Unknown frame timing flag")
                        }
                    } else null
                    ProductEditorDiagnosticBuffer.Sample(event, nanos, timing)
                }
                ProductDiagnosticReport(id, time, ProductDiagnosticCapture(samples, dropped))
            }.also { if (input.read() != -1) throw IOException("Trailing history bytes") }
        }
    }

    private fun write(reports: List<ProductDiagnosticReport>) {
        if (!directory.isDirectory) {
            if (!directory.mkdir()) throw IOException("No history directory")
            syncDirectory(checkNotNull(directory.parentFile))
        }
        // A fixed temporary sibling is never listed and can be reused after a killed process.
        val temp = File(directory, "history-v1.pending")
        try {
            FileOutputStream(temp).use { raw ->
                val out = DataOutputStream(raw.buffered())
                // Keep untimed archives in the original format. Switch only when
                // necessary, preserving every legacy record and its missing timing.
                val timed = reports.any { it.capture.samples.any { sample -> sample.frameTiming != null } }
                out.writeInt(if (timed) MAGIC_V2 else MAGIC_V1)
                out.writeInt(reports.size)
                reports.forEach { report ->
                    out.writeLong(report.id.mostSignificantBits)
                    out.writeLong(report.id.leastSignificantBits)
                    out.writeLong(report.savedAtMillis)
                    out.writeLong(report.capture.dropped)
                    out.writeInt(report.capture.samples.size)
                    report.capture.samples.forEach { sample ->
                        out.writeByte(sample.event.ordinal)
                        out.writeLong(sample.elapsedNanos)
                        if (timed) {
                            val timing = sample.frameTiming
                            out.writeByte(if (timing == null) 0 else 1)
                            if (timing != null) {
                                out.writeLong(timing.durationNanos)
                                out.writeLong(timing.deadlineNanos)
                            }
                        }
                    }
                }
                out.flush()
                raw.fd.sync()
            }
            replace(temp, file)
            syncDirectory(directory)
        } finally {
            temp.delete()
        }
    }

    companion object {
        const val LIMIT = 16
        private const val MAGIC_V1 = 0x43504431
        private const val MAGIC_V2 = 0x43504432
        // Worst case v2: 8 + 16 * (36 + 128 * 26) = 53,832 bytes.
        private const val MAX_BYTES = 56 * 1024
        private val lock = Any()
    }
}
