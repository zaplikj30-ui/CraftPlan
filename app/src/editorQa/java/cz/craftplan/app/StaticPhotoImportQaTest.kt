package cz.craftplan.app

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.system.Os
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.nio.ByteBuffer
import java.util.zip.CRC32
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StaticPhotoImportQaTest {
    @Test
    fun fullPngSurvivesDeferralAndReopensWithOriginalBytesAndAnchors() = isolated { directory ->
        val bytes = makePng()
        val candidate = storage(directory) { receive(bytes.inputStream()) }
        storage(directory) {
            assertTrue(candidate in list().pending)
            val preview = preview(candidate)
            assertEquals(PhotoMediaFormat.PNG.mime, preview.photo.mimeType)
            assertEquals(96 to 64, preview.bitmap.width to preview.bitmap.height)
            assertEquals(0, Color.alpha(preview.bitmap.getPixel(0, 0)))
            val first = confirmPreview(preview, PhotoConfirmation.EXPLICIT)
            preview.bitmap.recycle()
            val anchor = PhotoDimension(UUID.randomUUID(), candidate.photoId,
                PhotoAnchor(.17f, .29f), PhotoAnchor(.76f, .71f),
                measurement = ManualLengthMeasurement.parse("371 mm"))
            save(DocumentSave(first.version, 2, first.snapshot.copy(dimensions = listOf(anchor))))
        }
        storage(directory) {
            val reloaded = open(candidate.photoId)
            assertArrayEquals(bytes, reloaded.photoBytes)
            assertTrue(reloaded.snapshot.photo.mediaFileName().endsWith(".png"))
            assertEquals(1, directory.listFiles()!!.count { it.name.startsWith("photo-${candidate.photoId.name}-") })
            assertEquals("371 mm", reloaded.snapshot.dimensions.single().measurement?.originalInput)
            assertEquals(PhotoAnchor(.17f, .29f), reloaded.snapshot.dimensions.single().start)
            val bitmap = decodePhoto(reloaded.photoBytes, reloaded.snapshot.photo)
            try {
                assertEquals(0, Color.alpha(bitmap.getPixel(0, 0)))
                assertEquals(96 to 64, bitmap.width to bitmap.height)
            } finally { bitmap.recycle() }
        }
    }

    @Test
    fun reducedPngPublishesOneJpegAndFlattensAlphaOnWhite() = isolated { directory ->
        val bytes = makePng()
        storage(directory) {
            val candidate = receive(bytes.inputStream(), quality = PhotoQuality.ECONOMY)
            val preview = preview(candidate, newExternalImport = true)
            val first = confirmPreview(preview, PhotoConfirmation.EXPLICIT)
            preview.bitmap.recycle()
            assertEquals(PhotoMediaFormat.JPEG.mime, first.snapshot.photo.mimeType)
            assertEquals(sha256(bytes), first.snapshot.photo.sourceSha256)
            assertEquals(1, directory.listFiles()!!.count { it.name.startsWith("photo-${candidate.photoId.name}-") })
            assertFalse(candidate in list().pending)
            val bitmap = decodePhoto(first.photoBytes, first.snapshot.photo)
            try {
                val white = bitmap.getPixel(0, 0)
                assertTrue(Color.red(white) > 245 && Color.green(white) > 245 && Color.blue(white) > 245)
            } finally { bitmap.recycle() }
        }
    }

    @Test
    fun singleHeifReopensExactlyAndCollectionIsNotSilentlyFlattened() = isolated { directory ->
        val still = heifFixture(STILL)
        storage(directory) {
            val candidate = receive(still.inputStream())
            val preview = preview(candidate, newExternalImport = true)
            assertEquals(PhotoMediaFormat.HEIF.mime, preview.photo.mimeType)
            assertEquals(96 to 64, preview.bitmap.width to preview.bitmap.height)
            assertTrue(Color.red(preview.bitmap.getPixel(10, 10)) > 150)
            assertTrue(Color.blue(preview.bitmap.getPixel(80, 48)) > 150)
            confirmPreview(preview, PhotoConfirmation.EXPLICIT)
            preview.bitmap.recycle()
            val reopened = open(candidate.photoId)
            assertArrayEquals(still, reopened.photoBytes)
            assertTrue(reopened.snapshot.photo.mediaFileName().endsWith(".heic"))
            val bitmap = decodePhoto(reopened.photoBytes, reopened.snapshot.photo)
            try {
                assertEquals(96 to 64, bitmap.width to bitmap.height)
                assertTrue(Color.blue(bitmap.getPixel(80, 48)) > 150)
            } finally { bitmap.recycle() }

            val collection = receive(heifFixture(COLLECTION).inputStream())
            val rejection = runCatching { preview(collection, newExternalImport = true) }.exceptionOrNull()
            assertNotNull(rejection)
            assertTrue(rejectInvalidPreview(collection, checkNotNull(rejection as? Exception), freshExternal = true))
            assertEquals(listOf(candidate.photoId), list().confirmed)
            assertFalse(collection in list().pending)
        }
    }

    @Test
    fun rotatedAndMirroredPngKeepsExplicitAxesAndOriginalBytes() = isolated { directory ->
        val raw = makePng()
        storage(directory) {
            for ((orientation, size, corner) in listOf(
                Triple(6, 64 to 96, 3 to 90), // 90° clockwise
                Triple(2, 96 to 64, 5 to 60), // horizontal mirror
            )) {
                val bytes = pngWithExif(raw, orientation)
                val candidate = receive(bytes.inputStream())
                val preview = preview(candidate, newExternalImport = true)
                assertEquals(orientation, preview.photo.storedOrientation)
                assertEquals(96 to 64, preview.photo.width to preview.photo.height)
                assertEquals(size, preview.bitmap.width to preview.bitmap.height)
                assertEquals(Color.BLUE, preview.bitmap.getPixel(corner.first, corner.second))
                confirmPreview(preview, PhotoConfirmation.EXPLICIT)
                preview.bitmap.recycle()
                val saved = open(candidate.photoId)
                assertArrayEquals(bytes, saved.photoBytes)
                val reopened = decodePhoto(saved.photoBytes, saved.snapshot.photo)
                try {
                    assertEquals(Color.BLUE, reopened.getPixel(corner.first, corner.second))
                } finally { reopened.recycle() }
            }
        }
    }

    @Test
    fun rescueCopyOfPngHasIndependentIdentityAndKeepsExactOriginalStage() = isolated { directory ->
        val bytes = makePng()
        storage(directory) {
            val original = receive(bytes.inputStream())
            val source = CaptureSource.Stage(original)
            val copy = readCaptureCopy(source)
            val preview = previewCaptureCopy(copy)
            assertNotEquals(original.photoId, preview.candidate.photoId)
            val confirmed = confirmPreview(preview, PhotoConfirmation.EXPLICIT, source)
            preview.bitmap.recycle()
            assertArrayEquals(bytes, confirmed.photoBytes)
            assertTrue(original in list().pending)
            assertEquals(listOf(copy.candidate.photoId), list().confirmed)
        }
    }

    private fun pngWithExif(png: ByteArray, orientation: Int): ByteArray {
        val tiff = ByteBuffer.allocate(26)
            .putShort(0x4d4d).putShort(42).putInt(8) // big-endian TIFF, IFD0 at offset 8
            .putShort(1).putShort(0x0112).putShort(3).putInt(1)
            .putShort(orientation.toShort()).putShort(0).putInt(0).array()
        val type = "eXIf".toByteArray(Charsets.US_ASCII)
        val crc = CRC32().also { it.update(type); it.update(tiff) }
        val chunk = ByteBuffer.allocate(12 + tiff.size)
            .putInt(tiff.size).put(type).put(tiff).putInt(crc.value.toInt()).array()
        return png.copyOfRange(0, 33) + chunk + png.copyOfRange(33, png.size)
    }

    private fun makePng(): ByteArray {
        val bitmap = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.setPixel(90, 60, Color.BLUE)
            ByteArrayOutputStream().use { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally { bitmap.recycle() }
    }

    private suspend fun <T> storage(directory: File, action: suspend PhotoImports.() -> T): T {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val rename: (File, File) -> Unit = { from, to -> Os.rename(from.absolutePath, to.absolutePath) }
        val db = openDocumentDatabase(app, File(directory, "documents.db"))
        try {
            val tx = RoomDocumentTransactions(db)
            val imports = PhotoImports(directory, ::syncPrivateDirectory,
                ImportStaging(directory, ::syncPrivateDirectory, rename), tx, db.photoImports()) { photo, source ->
                DocumentRepository(tx, PrivatePhotoStore(directory, ::syncPrivateDirectory, rename, photo, source)) {
                    syncPrivateDirectory(directory)
                }
            }
            return imports.action()
        } finally { db.close() }
    }

    private fun isolated(test: suspend (File) -> Unit) {
        val runner = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        val directory = Files.createTempDirectory(runner.targetContext.cacheDir.toPath(), "static-import-qa-").toFile()
        try { runBlocking { test(directory) } } finally { check(directory.deleteRecursively()) }
    }

    private fun heifFixture(encoded: String) = Base64.decode(encoded, Base64.NO_WRAP)
    private companion object {
        // Self-generated HEVC still and two-image collection, 96 x 64. No real photos or EXIF.
        const val STILL = "AAAAHGZ0eXBoZWljAAAAAG1pZjFoZWljbWlhZgAAAVZtZXRhAAAAAAAAACFoZGxyAAAAAAAAAABwaWN0AAAAAAAAAAAAAAAAAAAAACJpbG9jAAAAAERAAAEAAQAAAAABegABAAAAAAAAAJcAAAAjaWluZgAAAAAAAQAAABVpbmZlAgAAAAABAABodmMxAAAAAA5waXRtAAAAAAABAAAA1mlwcnAAAAC3aXBjbwAAAHhodmNDAQNwAAAAkAAAAAAAHvAA/P34+AAADwNgAAEAGEABDAH//wNwAAADAJAAAAMAAAMAHroCQGEAAQArQgEBA3AAAAMAkAAAAwAAAwAeoDCBBZbqSSmubgIaDAgAAAMAyAAAAwAIQGIAAQAHRAHBcrAiQAAAABNjb2xybmNseAABAA0ABoAAAAAUaXNwZQAAAAAAAABgAAAAQAAAABBwaXhpAAAAAAMICAgAAAAXaXBtYQAAAAAAAAABAAEEgQIDBAAAAJ9tZGF0AAAAkygBrwR4PBN3Kt/pxaX//jVTsv7/n8n6s2N/SR///Ovf/++58o2C65e5KcM9HDGJRDNzRjStysjXgI3pZIqelkqKCq10LbvpDy1lVeUYmfdMGS1A2TA3UG8TVvr1rh2XULEipNETOdoqH/+xe6/+ya+4/MOTk39QZ3aKm1COWjl1qulUSVAFPZLDVzneBEVmTwMZfA=="
        const val COLLECTION = "AAAAHGZ0eXBoZWljAAAAAG1pZjFoZWljbWlhZgAAAYRtZXRhAAAAAAAAACFoZGxyAAAAAAAAAABwaWN0AAAAAAAAAAAAAAAAAAAAADRpbG9jAAAAAERAAAIAAQAAAAABqAABAAAAAAAAAJcAAgAAAAACPwABAAAAAAAAASQAAAA4aWluZgAAAAAAAgAAABVpbmZlAgAAAAABAABodmMxAAAAABVpbmZlAgAAAAACAABodmMxAAAAAA5waXRtAAAAAAABAAAA3WlwcnAAAAC3aXBjbwAAAHhodmNDAQNwAAAAkAAAAAAAHvAA/P34+AAADwNgAAEAGEABDAH//wNwAAADAJAAAAMAAAMAHroCQGEAAQArQgEBA3AAAAMAkAAAAwAAAwAeoDCBBZbqSSmubgIaDAgAAAMAyAAAAwAIQGIAAQAHRAHBcrAiQAAAABNjb2xybmNseAABAA0ABoAAAAAUaXNwZQAAAAAAAABgAAAAQAAAABBwaXhpAAAAAAMICAgAAAAeaXBtYQAAAAAAAAACAAEEgQIDBAACBIECAwQAAAHDbWRhdAAAAJMoAa8EeDwTdyrf6cWl//41U7L+/5/J+rNjf0kf//zr3//vufKNguuXuSnDPRwxiUQzc0Y0rcrI14CN6WSKnpZKigqtdC276Q8tZVXlGJn3TBktQNkwN1BvE1b69a4dl1CxIqTREznaKh//sXuv/smvuPzDk5N/UGd2iptQjlo5darpVElQBT2Sw1c53gRFZk8DGXwAAAEgKAGvBHjYMgGJNKfqIN//+Tt///2mqxP1Zwb+kj+++de2/99z5RsF1y+T7dzjj12aTXMJNKn6yC2ILc/8hyyoK3pfJ6ripe9zO+ofSrKq8oyPpl4FpZ/NJKgZ6zMkJmzGTeK1NHJet6j/oV9ef/lK91/+ydfcfzFqdlwj8UYQrEvwkB/cfl2pHwU19NzEtFjXSqS0QJSduDR0gcgHcXGL1Q1aF4TAyj4N6kpS4bydekR97gBUrGhPlhuylVYAQBZGqNZtEnMU9kwIujQBG47Ch4uGbdkj+AKNwgecD+e2T57ruh/hmB84qKHjDjad+sUMPgCxOTmUtzQEoQKwBNiQkxECbCDQCF4TAEOwhf4iavqk/IAFuQxCZvuL4deutz4w"
    }
}
