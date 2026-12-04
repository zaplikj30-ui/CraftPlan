package cz.craftplan.app

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test

class StaticPhotoImportTest {
    @Test
    fun onlyStaticPngHasAnAdmissibleHeader() {
        val ihdr = chunk("IHDR", ByteArray(13))
        val idat = chunk("IDAT", ByteArray(4))
        val prefix = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0xd, 0xa, 0x1a, 0xa)
        val end = chunk("IEND", ByteArray(0))
        val staticImage = prefix + ihdr + idat + end
        assertNotNull(inspectPng(staticImage))
        assertNull(inspectPng(prefix + ihdr + chunk("acTL", ByteArray(8)) + idat + end))
        assertNull(inspectPng(staticImage.copyOf(staticImage.size - 1)))
        assertNull(inspectPng(prefix + ihdr + byteArrayOf(0x7f, -1, -1, -1) + idat + end))
        assertNull(inspectPng(prefix + idat + end))
        val exif = chunk("eXIf", byteArrayOf(1, 2, 3))
        val original = prefix + ihdr + exif + idat + end
        val decoded = checkNotNull(inspectPng(original))
        assertTrue(decoded.hasExif)
        assertArrayEquals(staticImage, decoded.decodeBytes)
        assertArrayEquals(prefix + ihdr + exif + idat + end, original)
        assertEquals(ImportRejection.PHOTO_GEOMETRY_UNVERIFIED,
            assertThrows(ImportValidationFailure::class.java) {
                inspectPng(prefix + ihdr + exif + idat + exif + end)
            }.reason)

    }

    @Test
    fun acceptsOnlyNeutralHeifContainerProperties() {
        fun box(type: String, payload: ByteArray): ByteArray =
            java.nio.ByteBuffer.allocate(8 + payload.size)
                .putInt(8 + payload.size).put(type.toByteArray(Charsets.US_ASCII)).put(payload).array()
        fun meta(property: ByteArray): ByteArray =
            box("meta", ByteArray(4) + box("iprp", box("ipco", property)))
        assertTrue(hasNeutralHeifProperties(meta(box("irot", byteArrayOf(0)))))
        assertFalse(hasNeutralHeifProperties(meta(box("irot", byteArrayOf(2)))))
        assertFalse(hasNeutralHeifProperties(meta(box("imir", byteArrayOf(0)))))
        assertFalse(hasNeutralHeifProperties(meta(box("clap", ByteArray(32)))))
        assertFalse(hasNeutralHeifProperties(meta(box("iscl", ByteArray(16)))))
        assertFalse(hasNeutralHeifProperties(meta(box("zzzz", ByteArray(4)))))
        assertFalse(hasNeutralHeifProperties(meta(ByteArray(0)) + box("moov", ByteArray(0))))
        assertTrue(hasNeutralHeifProperties(meta(box("hvcC", ByteArray(4)) + box("ispe", ByteArray(12)) +
            box("pixi", ByteArray(7)) + box("colr", ByteArray(11)))))
        assertFalse(hasNeutralHeifProperties(meta(ByteArray(0)) + meta(ByteArray(0))))
        assertFalse(hasNeutralHeifProperties(meta(ByteArray(0)).copyOf(10)))
    }

    @Test
    fun fullOriginalsKeepTypeAndAnchorsWithoutChangingJpegVersions() {
        for (format in listOf(PhotoMediaFormat.PNG, PhotoMediaFormat.HEIF)) {
            val photo = StoredPhoto.synthetic.copy(
                id = PhotoId(UUID.randomUUID().toString()), anchorMapVersion = 2,
                mediaId = UUID.randomUUID(), mimeType = format.mime, width = 64, height = 96,
            )
            val dimension = PhotoDimension(UUID.randomUUID(), photo.id, PhotoAnchor(.1f, .25f), PhotoAnchor(.5f, .75f))
            val snapshot = DocumentSnapshot(listOf(dimension), true, photo)
            val bytes = SnapshotCodec.encode(snapshot)
            assertEquals(5, bytes[3].toInt())
            assertEquals(snapshot, SnapshotCodec.decode(bytes))
            assertTrue(photo.mediaFileName().endsWith(".${format.suffix}"))
            assertThrows(IllegalArgumentException::class.java) { photo.copy(storedOrientation = 6) }
            assertThrows(IllegalArgumentException::class.java) { photo.copy(mimeType = "image/avif") }
            bytes[3] = 3
            assertThrows(IllegalArgumentException::class.java) { SnapshotCodec.decode(bytes) }
        }
        assertTrue(StoredPhoto.synthetic.mediaFileName().endsWith(".jpg"))
        assertEquals(PhotoMediaFormat.HEIF, PhotoMediaFormat.fromMime("image/heic"))
        assertNull(PhotoMediaFormat.fromMime("image/heif-sequence"))
    }

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val name = type.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().also { it.update(name); it.update(data) }
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use {
            it.writeInt(data.size)
            it.write(name)
            it.write(data)
            it.writeInt(crc.value.toInt())
        }
        return buffer.toByteArray()
    }
}
