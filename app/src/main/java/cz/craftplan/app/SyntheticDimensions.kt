package cz.craftplan.app

import java.util.Random
import java.util.UUID
import kotlin.math.cos
import kotlin.math.sin

internal object SyntheticDimensions {
    val counts = listOf(20, 50, 100, 500, 1_000, 5_000, 10_000)
    val transientCounts = listOf(20, 50, 100, 200, 500, 1_000, 2_000, 5_000, 10_000)
    const val MAX_TRANSIENT_COUNT = 10_000
    private const val TRANSIENT_NAMESPACE = 0x4350535452450354L
    // The reserved namespace has UUID version 0; manually created objects use random version 4.
    private const val NAMESPACE = 0x4350535452450353L
    private const val SEED = 430024L

    fun isTransient(dimension: PhotoDimension): Boolean = dimension.id.mostSignificantBits == TRANSIENT_NAMESPACE

    fun owns(dimension: PhotoDimension): Boolean =
        dimension.photoId == PhotoId.SYNTHETIC_WORKBENCH && dimension.id.mostSignificantBits == NAMESPACE

    fun generate(photoId: PhotoId, count: Int, varied: Boolean = false): List<PhotoDimension> {
        require(photoId == PhotoId.SYNTHETIC_WORKBENCH && count in counts)
        return generateBatch(photoId, count, varied, NAMESPACE) {}
    }

    // Render-only fixtures: never accepted by replaceSynthetic or persisted in a document.
    fun generateTransient(photoId: PhotoId, count: Int, checkCancellation: () -> Unit = {}): List<PhotoDimension> {
        require(count in 1..MAX_TRANSIENT_COUNT)
        return generateBatch(photoId, count, true, TRANSIENT_NAMESPACE, checkCancellation)
    }

    private fun generateBatch(
        photoId: PhotoId, count: Int, varied: Boolean, namespace: Long, checkCancellation: () -> Unit,
    ): List<PhotoDimension> {
        val random = Random(SEED)
        val measures = listOf(
            null,
            ManualLengthMeasurement.parse("0 mm"),
            ManualLengthMeasurement.parse("850,5 mm"),
            ManualLengthMeasurement.parse("1/3 in"),
            ManualLengthMeasurement.parse("1250 µm"),
        )
        return List(count) { index ->
            checkCancellation()
            val clustered = index % 5 == 0
            val start = if (clustered) PhotoAnchor(0.48f + random.nextFloat() * 0.04f, 0.48f + random.nextFloat() * 0.04f)
            else PhotoAnchor(random.nextFloat(), random.nextFloat())
            val angle = random.nextDouble() * 2 * Math.PI
            val span = if (index % 7 == 0) 0.008f else 0.025f + 0.24f * random.nextFloat()
            val end = PhotoAnchor(start.u + span * cos(angle).toFloat(), start.v + span * sin(angle).toFloat())
            PhotoDimension(
                UUID(namespace, index.toLong()), photoId, start, end,
                measurement = if (varied) {
                    checkNotNull(ManualLengthMeasurement.parse("${index + 10},${index % 10} mm"))
                } else measures[index % measures.size],
                note = if (index % 11 == 0) "Syntetická poznámka ${index + 1}" else "",
            )
        }
    }
}
