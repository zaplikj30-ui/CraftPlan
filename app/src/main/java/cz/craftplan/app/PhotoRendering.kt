package cz.craftplan.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/** Maps raw JPEG axes into the canonical top-left photo coordinates. */
private data class PhotoAxes(val xx: Int, val xy: Int, val yx: Int, val yy: Int)

private fun photoAxes(orientation: Int): PhotoAxes = when (orientation) {
    1 -> PhotoAxes(1, 0, 0, 1)
    2 -> PhotoAxes(-1, 0, 0, 1)
    3 -> PhotoAxes(-1, 0, 0, -1)
    4 -> PhotoAxes(1, 0, 0, -1)
    5 -> PhotoAxes(0, 1, 1, 0)
    6 -> PhotoAxes(0, -1, 1, 0)
    7 -> PhotoAxes(0, -1, -1, 0)
    8 -> PhotoAxes(0, 1, -1, 0)
    else -> throw IllegalArgumentException("Unsupported EXIF orientation")
}

// Both EXIF readers may synthesize the undefined value "0" for an absent tag.
internal fun sourceOrientation(tag: String?): Int? =
    tag?.let {
        val value = requireNotNull(it.toIntOrNull())
        require(value in 0..8)
        value.takeUnless { it == 0 }
    }

internal enum class ImportRejection {
    CAMERA_OUTPUT_WRITING, CAMERA_OUTPUT_EMPTY, CAMERA_OUTPUT_CHANGED, CAMERA_SOURCE_PROTECTED, PHOTO_SIZE_LIMIT, PHOTO_PIXEL_LIMIT, STAGED_INTEGRITY, JPEG_SIGNATURE, JPEG_TRUNCATED,
    JPEG_HEADER_INVALID, JPEG_DECODE_MALFORMED, JPEG_DECODE_FAILED, JPEG_METADATA_INVALID,
    UNSUPPORTED_PHOTO_FORMAT, PHOTO_GEOMETRY_UNVERIFIED,
}

internal class ImportValidationFailure(
    val reason: ImportRejection,
    val decoderConfirmedMalformed: Boolean = false,
    val decoderConfirmedIncomplete: Boolean = false,
) : IllegalArgumentException()

internal enum class PhotoMediaFormat(val mime: String, val suffix: String) {
    JPEG("image/jpeg", "jpg"), PNG("image/png", "png"), HEIF("image/heif", "heic");

    companion object {
        val pickerMimeTypes = arrayOf(JPEG.mime, PNG.mime, "image/heic", HEIF.mime)

        fun fromMime(mime: String?): PhotoMediaFormat? =
            if (mime == "image/heic") HEIF else entries.firstOrNull { it.mime == mime }
    }
}

private data class DecodedJpeg(val bitmap: Bitmap, val partial: Boolean)

internal fun previewJpeg(
    candidate: ImportCandidate, bytes: ByteArray, existing: StoredPhoto?,
    verifyMalformedHeader: Boolean = false,
): ImportPreview {
    val photo = existing ?: try {
        inspectJpeg(candidate, bytes)
    } catch (failure: ImportValidationFailure) {
        // A failed bounds probe is an admission failure, not proof of source damage.
        // For a possibly irreplaceable camera/recovery source, independently check it.
        if (verifyMalformedHeader && failure.reason == ImportRejection.JPEG_HEADER_INVALID &&
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte()
        ) {
            // The same strict decoder also handles a failed header probe.
            // A complete result is not proof of corruption; raw bounds remain required.
            decodeJpeg(bytes, null, maximumEdge = 768).bitmap.recycle()
            // If Android can decode it, do not classify inconsistent raw bounds
            // as proven image damage. Geometry cannot yet be safely established.
            throw ImportValidationFailure(ImportRejection.JPEG_METADATA_INVALID)
        }
        throw failure
    }
    require(photo.id == candidate.photoId && photo.sha256 == candidate.digest && photo.size == bytes.size)
    val decoded = if (photo.anchorMapVersion == 1) {
        // A legacy candidate must pass the same admission policy; keep its
        // catalogued orientation and use native decode as the validation probe.
        val probe = decodeJpeg(bytes, photo, minimumSample = 8)
        probe.bitmap.recycle()
        DecodedJpeg(decodeLegacyPhoto(bytes, photo), probe.partial)
    } else decodeJpeg(bytes, photo)
    return ImportPreview(candidate, photo, decoded.bitmap, decoded.partial)
}

internal fun decodeRecoveryPreview(
    copy: CaptureCopy, allowPartial: Boolean = false, allowStaticImport: Boolean = false,
): RecoveryImage<Bitmap> {
    if (allowStaticImport && !isJpegSource(copy.bytes)) {
        return RecoveryImage(previewStaticImport(copy.candidate, copy.bytes, null, maximumEdge = 768).bitmap, false)
    }
    val decoded = decodeJpeg(copy.bytes, inspectJpeg(copy.candidate, copy.bytes),
        maximumEdge = 768, allowPartial = allowPartial)
    return RecoveryImage(decoded.bitmap, decoded.partial)
}

private fun inspectJpeg(candidate: ImportCandidate, bytes: ByteArray): StoredPhoto {
    // Header-only probe supplies raw dimensions. ImageDecoder returns oriented dimensions.
    val bounds = jpegBounds(bytes)
    val orientation = try {
        val exif = ExifInterface(ByteArrayInputStream(bytes))
        sourceOrientation(exif.getAttribute(ExifInterface.TAG_ORIENTATION))
    } catch (_: IOException) {
        throw ImportValidationFailure(ImportRejection.JPEG_METADATA_INVALID)
    } catch (_: IllegalArgumentException) {
        throw ImportValidationFailure(ImportRejection.JPEG_METADATA_INVALID)
    }
    val mediaId = photoMediaId(candidate.photoId)
    return StoredPhoto(candidate.photoId, mediaId, candidate.digest, bytes.size, bounds.outWidth, bounds.outHeight,
        orientation, 2, orientation ?: 1, "full", "image/jpeg")
}

internal fun photoMediaId(id: PhotoId): UUID =
    UUID.nameUUIDFromBytes("craftplan-photo:${id.name}".toByteArray(Charsets.US_ASCII))

internal fun isJpegSource(bytes: ByteArray): Boolean =
    bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte()

internal fun decodePhoto(bytes: ByteArray, photo: StoredPhoto): Bitmap = when {
    // Older versions accepted damaged JPEGs; preserve access to existing work.
    photo.anchorMapVersion == 1 -> decodeLegacyPhoto(bytes, photo)
    photo.mimeType == PhotoMediaFormat.JPEG.mime -> decodeJpeg(bytes, photo, allowPartial = true).bitmap
    else -> previewStaticImport(ImportCandidate(photo.id, photo.sha256), bytes, photo).bitmap
}

/** Small in-memory derivative. The legacy JPEG uses its stored orientation explicitly. */
internal fun decodeOrganizationThumbnail(bytes: ByteArray, photo: StoredPhoto): Bitmap {
    val edge = ORGANIZATION_THUMBNAIL_EDGE
    if (photo.mimeType != PhotoMediaFormat.JPEG.mime) {
        return previewStaticImport(ImportCandidate(photo.id, photo.sha256), bytes, photo, maximumEdge = edge).bitmap
    }
    if (photo.anchorMapVersion == 2) {
        return decodeJpegSource(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), photo, maximumEdge = edge).bitmap
    }
    val bounds = jpegBounds(bytes)
    require(bounds.outWidth == photo.width && bounds.outHeight == photo.height)
    val sample = legacyThumbnailSample(photo.width, photo.height, edge)
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        ?: throw IOException("JPEG thumbnail cannot be decoded")
    return applyPhotoOrientation(raw, photo.storedOrientation)
}

/** Maps extents between the raw JPEG axes and the canonical editor axes in either direction. */
internal fun photoDimensions(width: Int, height: Int, orientation: Int): Pair<Int, Int> {
    require(orientation in 1..8)
    return if (orientation >= 5) height to width else width to height
}

/** Partial decoding is a compatibility path for already-published work only. */
internal fun canShowPartialJpeg(error: Int, allowPartial: Boolean = false): Boolean =
    allowPartial && (error == ImageDecoder.DecodeException.SOURCE_INCOMPLETE ||
        error == ImageDecoder.DecodeException.SOURCE_MALFORMED_DATA)

/** Decode the verified full stage at the requested size, with ImageDecoder applying EXIF.
 * The v4 snapshot owns the source metadata; the output JPEG describes only its own pixels. */
internal fun encodeReducedPhoto(source: File, output: File, photo: StoredPhoto, quality: PhotoQuality): StoredPhoto {
    require(quality != PhotoQuality.FULL)
    val (width, height) = photoDimensions(photo.width, photo.height, photo.storedOrientation)
    val target = quality.dimensions(width, height)
    val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
    val bitmap = if (photo.mimeType == PhotoMediaFormat.JPEG.mime) {
        decodeJpegSource(ImageDecoder.createSource(source), photo, targetSize = target, targetColorSpace = srgb).bitmap
    } else {
        val bytes = source.inputStream().use { it.readNBytes(photo.size + 1) }
        previewStaticImport(ImportCandidate(photo.id, photo.sha256), bytes, photo,
            target = target, colorSpace = srgb).bitmap
    }
    try {
        require(bitmap.width to bitmap.height == target && bitmap.colorSpace == srgb)
        if (Build.VERSION.SDK_INT >= 34) bitmap.setGainmap(null)
        output.outputStream().buffered().use { stream ->
            val bounded = object : FilterOutputStream(stream) {
                private var size = 0
                private fun account(count: Int) {
                    if (count > MAX_PHOTO_BYTES - size) throw ImportValidationFailure(ImportRejection.PHOTO_SIZE_LIMIT)
                    size += count
                }
                override fun write(value: Int) {
                    account(1)
                    out.write(value)
                }
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    account(length)
                    out.write(bytes, offset, length)
                }
            }
            val flattened = if (photo.mimeType == PhotoMediaFormat.PNG.mime && bitmap.hasAlpha()) {
                Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(Color.WHITE)
                    Canvas(this).drawBitmap(bitmap, 0f, 0f, null)
                    setHasAlpha(false)
                }
            } else bitmap
            try {
                if (!flattened.compress(Bitmap.CompressFormat.JPEG, quality.jpegQuality, bounded)) {
                    throw IOException("JPEG encoding failed")
                }
            } finally {
                if (flattened !== bitmap) flattened.recycle()
            }
        }
    } finally {
        bitmap.recycle()
    }
    val exif = if (photo.mimeType == PhotoMediaFormat.JPEG.mime) ExifInterface(source.absolutePath)
        else try { ExifInterface(source.absolutePath) } catch (_: IOException) { null }
    val provenance = if (exif == null) emptyMap() else buildMap {
        for (tag in SourcePhotoTag.entries) {
            // AndroidX logs malformed GPS timestamp arrays when formatting them. The tag
            // must contain exactly three 8-byte rationals before invoking that formatter.
            if (tag == SourcePhotoTag.GPS_TIMESTAMP && exif.getAttributeRange(tag.exifName)?.get(1) != 24L) continue
            val value = exif.getAttribute(tag.exifName)
            if (!value.isNullOrBlank() && value.length <= MAX_SOURCE_PHOTO_TAG_LENGTH) put(tag, value)
        }
    }
    val hash = MessageDigest.getInstance("SHA-256")
    var size = 0
    output.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            if (size > MAX_PHOTO_BYTES) throw ImportValidationFailure(ImportRejection.PHOTO_SIZE_LIMIT)
            hash.update(buffer, 0, count)
        }
    }
    val result = photo.copy(sha256 = hash.digest().joinToString("") { "%02x".format(it) }, size = size,
        width = target.first, height = target.second, storedOrientation = 1, anchorMapVersion = 2,
        quality = quality.storedName, mimeType = PhotoMediaFormat.JPEG.mime,
        sourceMetadata = provenance, sourceSha256 = photo.sha256)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(output.absolutePath, bounds)
    require(bounds.outWidth == result.width && bounds.outHeight == result.height)
    require((sourceOrientation(ExifInterface(output.absolutePath).getAttribute(ExifInterface.TAG_ORIENTATION)) ?: 1) == 1)
    decodeJpegSource(ImageDecoder.createSource(output), result).bitmap.recycle()
    return result
}

private fun decodeJpeg(
    bytes: ByteArray, photo: StoredPhoto?, minimumSample: Int = 1, maximumEdge: Int? = null,
    allowPartial: Boolean = false,
): DecodedJpeg {
    return decodeJpegSource(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), photo,
        minimumSample, maximumEdge, allowPartial)
}

private fun decodeJpegSource(
    source: ImageDecoder.Source, photo: StoredPhoto?, minimumSample: Int = 1, maximumEdge: Int? = null,
    allowPartial: Boolean = false, targetSize: Pair<Int, Int>? = null, targetColorSpace: ColorSpace? = null,
): DecodedJpeg {
    val expectedSize = photo?.let { photoDimensions(it.width, it.height, it.storedOrientation) }
    var partial = false
    val bitmap = try {
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val expectedFormat = PhotoMediaFormat.fromMime(photo?.mimeType ?: PhotoMediaFormat.JPEG.mime)
            if (PhotoMediaFormat.fromMime(info.mimeType) != expectedFormat ||
                expectedFormat != PhotoMediaFormat.JPEG && info.isAnimated
            ) {
                throw ImportValidationFailure(ImportRejection.JPEG_SIGNATURE)
            }
            val width = info.size.width
            val height = info.size.height
            if (photo != null && (photo.anchorMapVersion == 2 || targetSize != null) && expectedSize != (width to height)) {
                throw ImportValidationFailure(ImportRejection.JPEG_METADATA_INVALID)
            }
            if (width.toLong() * height > MAX_PHOTO_PIXELS) {
                throw ImportValidationFailure(ImportRejection.PHOTO_PIXEL_LIMIT)
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            if (targetColorSpace == null) decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
            else decoder.setTargetColorSpace(targetColorSpace)
            val edge = maxOf(width, height)
            if (targetSize != null) {
                decoder.setTargetSize(targetSize.first, targetSize.second)
            } else if (maximumEdge != null && edge > maximumEdge) {
                fun scaled(size: Int) = (size.toLong() * maximumEdge / edge).toInt().coerceAtLeast(1)
                decoder.setTargetSize(scaled(width), scaled(height))
            } else {
                decoder.setTargetSampleSize(maxOf(minimumSample, jpegSampleSize(width, height)))
            }
            decoder.setOnPartialImageListener { error ->
                canShowPartialJpeg(error.error, allowPartial).also { partial = it }
            }
        }
    } catch (error: ImageDecoder.DecodeException) {
        val reason = when (error.error) {
            ImageDecoder.DecodeException.SOURCE_INCOMPLETE -> ImportRejection.JPEG_TRUNCATED
            ImageDecoder.DecodeException.SOURCE_MALFORMED_DATA -> ImportRejection.JPEG_DECODE_MALFORMED
            else -> ImportRejection.JPEG_DECODE_FAILED
        }
        throw ImportValidationFailure(reason,
            decoderConfirmedMalformed = error.error == ImageDecoder.DecodeException.SOURCE_MALFORMED_DATA,
            decoderConfirmedIncomplete = error.error == ImageDecoder.DecodeException.SOURCE_INCOMPLETE)
    }
    return DecodedJpeg(bitmap, partial)
}

private fun decodeLegacyPhoto(bytes: ByteArray, photo: StoredPhoto): Bitmap {
    val bounds = jpegBounds(bytes)
    require(bounds.outWidth == photo.width && bounds.outHeight == photo.height)
    val options = BitmapFactory.Options().apply { inSampleSize = jpegSampleSize(photo.width, photo.height) }
    val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        ?: throw IOException("JPEG cannot be decoded")
    return applyPhotoOrientation(raw, photo.storedOrientation)
}

internal fun applyPhotoOrientation(raw: Bitmap, orientation: Int): Bitmap {
    if (orientation == 1) return raw
    val axes = photoAxes(orientation)
    val matrix = Matrix().apply {
        setValues(floatArrayOf(
            axes.xx.toFloat(), axes.xy.toFloat(), 0f,
            axes.yx.toFloat(), axes.yy.toFloat(), 0f,
            0f, 0f, 1f,
        ))
    }
    return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, false).also {
        if (it !== raw) raw.recycle()
    }
}

private fun jpegSampleSize(width: Int, height: Int): Int {
    var sample = 1
    val longEdge = maxOf(width, height).toLong()
    while ((longEdge + sample - 1) / sample > 2048) sample *= 2
    return sample
}

private fun jpegBounds(bytes: ByteArray): BitmapFactory.Options {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outMimeType != "image/jpeg" || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
        throw ImportValidationFailure(ImportRejection.JPEG_HEADER_INVALID)
    }
    if (bounds.outWidth.toLong() * bounds.outHeight > MAX_PHOTO_PIXELS) {
        throw ImportValidationFailure(ImportRejection.PHOTO_PIXEL_LIMIT)
    }
    return bounds
}
