package cz.craftplan.app

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DocumentSnapshotTest {
    @Test
    fun nativeOrientationRecordsRoundTripWithoutRewritingLegacyMaps() {
        val legacy = StoredPhoto.synthetic.copy(
            id = PhotoId(UUID.randomUUID().toString()), sourceExifOrientation = 2, storedOrientation = 2,
        )
        val oldSnapshot = DocumentSnapshot(emptyList(), true, legacy)
        val oldBytes = SnapshotCodec.encode(oldSnapshot)
        assertEquals(2, oldBytes[3].toInt())
        assertEquals(oldSnapshot, SnapshotCodec.decode(oldBytes))

        val newSnapshot = oldSnapshot.copy(photo = legacy.copy(anchorMapVersion = 2))
        val newBytes = SnapshotCodec.encode(newSnapshot)
        assertEquals(3, newBytes[3].toInt())
        assertEquals(newSnapshot, SnapshotCodec.decode(newBytes))
        newBytes[3] = 2
        assertThrows(IllegalArgumentException::class.java) { SnapshotCodec.decode(newBytes) }
    }

    @Test
    fun legacySnapshotStaysReadableAndPhotoIdentityIsValidated() {
        val legacy = DocumentSnapshot(emptyList(), false)
        val oldBytes = SnapshotCodec.encode(legacy).also { it[3] = 1 }
        assertEquals(legacy, SnapshotCodec.decode(oldBytes))
        val id = PhotoId(UUID.randomUUID().toString())
        val photo = StoredPhoto.synthetic.copy(id = id, mediaId = UUID.randomUUID())
        val imported = DocumentSnapshot(emptyList(), true, photo)
        assertEquals(imported, SnapshotCodec.decode(SnapshotCodec.encode(imported)))
        val mismatched = PhotoDimension(UUID.randomUUID(), PhotoId.SYNTHETIC_WORKBENCH,
            PhotoAnchor(0f, 0f), PhotoAnchor(1f, 1f))
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotCodec.encode(imported.copy(dimensions = listOf(mismatched)))
        }
    }

    @Test
    fun preservesExactValuesAndEveryEditorField() {
        val base = PhotoDimension(
            UUID.randomUUID(), PhotoId.SYNTHETIC_WORKBENCH,
            PhotoAnchor(-0.15f, 0.3f), PhotoAnchor(1.25f, -0.05f),
            displayUnit = LengthUnit.CM, labelSuffix = "parapet", note = "Číslo 1\n poznámka",
            showUnit = false, labelT = -0.51f, labelPrefix = "⌀",
        )
        val document = DocumentSnapshot(
            listOf(
                base.copy(textLabel = "Ověřit"),
                base.copy(id = UUID.randomUUID(), measurement = ManualLengthMeasurement.parse("0 mm")),
                base.copy(id = UUID.randomUUID(), measurement = ManualLengthMeasurement.parse(" 1/3 in ")),
                base.copy(id = UUID.randomUUID(), measurement = ManualLengthMeasurement.parse("2' 1/16\"")),
                base.copy(id = UUID.randomUUID(),
                    measurement = ManualLengthMeasurement.calculate("5 / 3 =", LengthUnit.MM, 4),
                    equationPrefix = "5 ÷ 3 ="),
            ),
            showNotes = false,
        )
        assertEquals(document, SnapshotCodec.decode(SnapshotCodec.encode(document)))
    }

    @Test
    fun reducedMediaKeepsSourceOrientationAndExifSeparateFromStoredGeometry() {
        // Simulates an archived economy snapshot from a profile with a greater target edge.
        val photo = StoredPhoto.synthetic.copy(
            id = PhotoId(UUID.randomUUID().toString()), mediaId = UUID.randomUUID(),
            width = 1800, height = 1350, anchorMapVersion = 2, sourceExifOrientation = 7,
            storedOrientation = 1, quality = "economy", sourceSha256 = "1".repeat(64),
            sourceMetadata = mapOf(SourcePhotoTag.GPS_LATITUDE to "1/1,2/1,3/1",
                SourcePhotoTag.GPS_LATITUDE_REF to "N", SourcePhotoTag.MODEL to "Synthetic camera"),
        )
        val dimension = PhotoDimension(UUID.randomUUID(), photo.id, PhotoAnchor(-.2f, .3f), PhotoAnchor(.8f, 1.2f),
            measurement = ManualLengthMeasurement.parse("1/3 in"))
        val document = DocumentSnapshot(listOf(dimension), true, photo)
        val bytes = SnapshotCodec.encode(document)
        assertEquals(4, bytes[3].toInt())
        assertEquals(document, SnapshotCodec.decode(bytes))
        assertThrows(IllegalArgumentException::class.java) { photo.copy(storedOrientation = 7) }
        assertThrows(IllegalArgumentException::class.java) { photo.copy(width = 0) }
        assertThrows(IllegalArgumentException::class.java) { photo.copy(width = 12_001, height = 10_000) }
        assertThrows(IllegalArgumentException::class.java) { photo.copy(size = MAX_PHOTO_BYTES + 1) }
        assertThrows(IllegalArgumentException::class.java) { photo.copy(quality = "full") }
    }

    @Test
    fun qualityDoesNotUpscaleAndPreservesAspectRatioToPixelRounding() {
        assertEquals(8000 to 6000, PhotoQuality.FULL.dimensions(8000, 6000))
        assertEquals(2250 to 3000, PhotoQuality.MEDIUM.dimensions(6000, 8000))
        assertEquals(1600 to 1067, PhotoQuality.ECONOMY.dimensions(3000, 2000))
        assertEquals(401 to 800, PhotoQuality.ECONOMY.dimensions(401, 800))
        assertEquals(1600 to 1, PhotoQuality.ECONOMY.dimensions(120_000_000, 1))
    }

    @Test
    fun rejectsDuplicateIdsAndUnknownFormat() {
        val dimension = PhotoDimension(UUID.randomUUID(), PhotoId.SYNTHETIC_WORKBENCH,
            PhotoAnchor(0f, 0f), PhotoAnchor(1f, 1f))
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotCodec.encode(DocumentSnapshot(listOf(dimension, dimension), true))
        }
        val bytes = SnapshotCodec.encode(DocumentSnapshot(emptyList(), true))
        bytes[3] = 5
        assertThrows(IllegalArgumentException::class.java) { SnapshotCodec.decode(bytes) }
    }
}
