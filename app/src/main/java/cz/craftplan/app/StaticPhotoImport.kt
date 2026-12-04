package cz.craftplan.app

import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.CRC32

internal fun previewStaticImport(
    candidate: ImportCandidate,
    bytes: ByteArray,
    existing: StoredPhoto?,
    maximumEdge: Int = 2048,
    target: Pair<Int, Int>? = null,
    colorSpace: ColorSpace? = null,
): ImportPreview {
    require(maximumEdge > 0 && bytes.size in 1..MAX_PHOTO_BYTES)
    val isPng = hasPngSignature(bytes)
    val png = if (isPng) inspectPng(bytes) else null
    if (isPng && png == null) throw ImportValidationFailure(ImportRejection.UNSUPPORTED_PHOTO_FORMAT)
    // Keep source bytes intact. Strip only optional eXIf from the *decoder input*;
    // older and newer Android codecs need not interpret that chunk alike.
    val orientation = if (png?.hasExif == true) sourceExif(bytes) else null
    if (!isPng) {
        if (!hasHeifBrand(bytes)) throw ImportValidationFailure(ImportRejection.UNSUPPORTED_PHOTO_FORMAT)
        // Inspect container metadata before ImageDecoder acquires a pixel decoder.
        verifyNeutralSingleHeif(bytes)
    }
    val decodeBytes = png?.decodeBytes ?: bytes
    var resolved: StoredPhoto? = null
    val raw = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(decodeBytes))) { decoder, info, _ ->
            val format = PhotoMediaFormat.fromMime(info.mimeType)?.takeIf { it != PhotoMediaFormat.JPEG }
                ?: throw ImportValidationFailure(ImportRejection.UNSUPPORTED_PHOTO_FORMAT)
            if (info.isAnimated || (format == PhotoMediaFormat.PNG) != isPng) {
                throw ImportValidationFailure(ImportRejection.UNSUPPORTED_PHOTO_FORMAT)
            }
            val (width, height) = info.size.let { it.width to it.height }
            if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PHOTO_PIXELS) {
                throw ImportValidationFailure(ImportRejection.PHOTO_PIXEL_LIMIT)
            }
            val photo = existing ?: StoredPhoto(
                candidate.photoId, photoMediaId(candidate.photoId), candidate.digest, bytes.size,
                width, height, orientation, 2, orientation ?: 1, PhotoQuality.FULL.storedName, format.mime,
            )
            require(photo.id == candidate.photoId && photo.sha256 == candidate.digest && photo.size == bytes.size &&
                photo.mimeType == format.mime && photo.width == width && photo.height == height &&
                photo.sourceExifOrientation == orientation && photo.storedOrientation == (orientation ?: 1))
            resolved = photo
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            if (colorSpace != null) decoder.setTargetColorSpace(colorSpace)
            val edge = maxOf(width, height)
            if (target != null) {
                val (decodeWidth, decodeHeight) = photoDimensions(target.first, target.second, photo.storedOrientation)
                decoder.setTargetSize(decodeWidth, decodeHeight)
            } else if (edge > maximumEdge) {
                fun scaled(n: Int) = (n.toLong() * maximumEdge / edge).toInt().coerceAtLeast(1)
                decoder.setTargetSize(scaled(width), scaled(height))
            }
            decoder.setOnPartialImageListener { false }
        }
    } catch (error: ImageDecoder.DecodeException) {
        val malformed = error.error == ImageDecoder.DecodeException.SOURCE_MALFORMED_DATA
        val incomplete = error.error == ImageDecoder.DecodeException.SOURCE_INCOMPLETE
        throw ImportValidationFailure(
            when {
                malformed -> ImportRejection.JPEG_DECODE_MALFORMED
                incomplete -> ImportRejection.JPEG_TRUNCATED
                else -> ImportRejection.JPEG_DECODE_FAILED
            },
            decoderConfirmedMalformed = malformed, decoderConfirmedIncomplete = incomplete,
        )
    }
    val photo = checkNotNull(resolved)
    return ImportPreview(candidate, photo, applyPhotoOrientation(raw, photo.storedOrientation), false)
}

private fun sourceExif(bytes: ByteArray): Int? = try {
    sourceOrientation(ExifInterface(ByteArrayInputStream(bytes)).getAttribute(ExifInterface.TAG_ORIENTATION))
} catch (_: IOException) {
    throw ImportValidationFailure(ImportRejection.PHOTO_GEOMETRY_UNVERIFIED)
} catch (_: IllegalArgumentException) {
    throw ImportValidationFailure(ImportRejection.PHOTO_GEOMETRY_UNVERIFIED)
}

private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
private fun hasPngSignature(bytes: ByteArray): Boolean =
    bytes.size >= pngSignature.size && pngSignature.indices.all { bytes[it] == pngSignature[it] }

internal data class PngDecodeInput(val decodeBytes: ByteArray, val hasExif: Boolean)

/** Only classify the bounded PNG envelope. Pixel integrity and decoding remain native. */
internal fun inspectPng(bytes: ByteArray): PngDecodeInput? {
    if (!hasPngSignature(bytes)) return null
    val input = ByteBuffer.wrap(bytes).apply { position(pngSignature.size) }
    var first = true
    var hasIdat = false
    var exifStart = -1
    var exifEnd = -1
    while (input.remaining() >= 12) {
        val start = input.position()
        val length = input.int
        val type = input.int
        if (length < 0 || length > input.remaining() - 4) return null
        if (first && (type != 0x49484452 || length != 13)) return null // IHDR
        val end = input.position() + length + 4
        when (type) {
            0x6163544c, 0x6663544c, 0x66644154 -> return null // animation
            0x49444154 -> hasIdat = true
            0x65584966 -> { // eXIf: reject duplicate or unverifiable orientation metadata.
                if (exifStart != -1) throw ImportValidationFailure(ImportRejection.PHOTO_GEOMETRY_UNVERIFIED)
                val crc = CRC32().also { it.update(bytes, start + 4, length + 4) }
                if (crc.value.toInt() != input.getInt(end - 4)) {
                    throw ImportValidationFailure(ImportRejection.PHOTO_GEOMETRY_UNVERIFIED)
                }
                exifStart = start
                exifEnd = end
            }
            0x49454e44 -> { // IEND: trailing bytes are not an image chunk.
                if (!hasIdat || length != 0) return null
                if (exifStart < 0) return PngDecodeInput(bytes, false)
                val clean = ByteArray(bytes.size - (exifEnd - exifStart))
                bytes.copyInto(clean, endIndex = exifStart)
                bytes.copyInto(clean, destinationOffset = exifStart, startIndex = exifEnd)
                return PngDecodeInput(clean, true)
            }
        }
        input.position(end)
        first = false
    }
    return null
}

private fun hasHeifBrand(bytes: ByteArray): Boolean {
    if (bytes.size < 16) return false
    val data = ByteBuffer.wrap(bytes)
    val size = data.int
    if (data.int != 0x66747970 || size !in 16..bytes.size || size % 4 != 0 || size > 4096) return false
    val major = data.int
    data.int // minor version
    val brands = buildSet {
        add(major)
        while (data.position() < size) add(data.int)
    }
    return 0x61766966 !in brands && 0x61766973 !in brands &&
        brands.any { it == 0x68656963 || it == 0x68656978 || it == 0x68657663 ||
            it == 0x68657678 || it == 0x6d696631 || it == 0x6d736631 }
}

private fun verifyNeutralSingleHeif(bytes: ByteArray) {
    val source = object : MediaDataSource() {
        override fun getSize(): Long = bytes.size.toLong()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0 || position >= bytes.size) return -1
            val count = minOf(size, bytes.size - position.toInt())
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            return count
        }
        override fun close() = Unit
    }
    val (image, count, video, rotation) = try {
        source.use {
            MediaMetadataRetriever().use { metadata ->
                metadata.setDataSource(source)
                HeifSummary(
                    metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_IMAGE),
                    metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_IMAGE_COUNT)?.toIntOrNull(),
                    metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO),
                    metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_IMAGE_ROTATION)?.toIntOrNull(),
                )
            }
        }
    } catch (_: IOException) {
        throw ImportValidationFailure(ImportRejection.PHOTO_GEOMETRY_UNVERIFIED)
    } catch (_: IllegalArgumentException) {
        throw ImportValidationFailure(ImportRejection.PHOTO_GEOMETRY_UNVERIFIED)
    } catch (_: IllegalStateException) {
        throw ImportValidationFailure(ImportRejection.PHOTO_GEOMETRY_UNVERIFIED)
    }
    if ((count != null && count > 1) || video == "yes") {
        throw ImportValidationFailure(ImportRejection.UNSUPPORTED_PHOTO_FORMAT)
    }
    if (image != "yes" || count != 1 || (rotation != null && rotation != 0) ||
        !hasNeutralHeifProperties(bytes) || (sourceExif(bytes) ?: 1) != 1
    ) throw ImportValidationFailure(ImportRejection.PHOTO_GEOMETRY_UNVERIFIED)
}

private data class HeifSummary(val hasImage: String?, val count: Int?, val hasVideo: String?, val rotation: Int?)

/** Strict ISO BMFF box envelope for the admitted HEIF subset. No image parsing.
 * Accept one top-level item metadata box with one property container. Reject
 * mirror, non-identity rotation/cropping or ambiguous item metadata. */
internal fun hasNeutralHeifProperties(bytes: ByteArray): Boolean {
    val data = ByteBuffer.wrap(bytes)
    var budget = 8192
    fun children(start: Int, end: Int, visitor: (Int, Int, Int) -> Boolean): Boolean {
        var offset = start
        while (offset < end) {
            if (--budget < 0 || end - offset < 8) return false
            val compact = data.getInt(offset).toLong() and 0xffffffffL
            val type = data.getInt(offset + 4)
            val header = if (compact == 1L) 16 else 8
            if (end - offset < header) return false
            val length = if (compact == 1L) data.getLong(offset + 8) else compact
            if (length < header || length > end.toLong() - offset) return false
            val next = offset + length.toInt()
            if (!visitor(type, offset + header, next)) return false
            offset = next
        }
        return true
    }
    var meta = 0
    var iprp = 0
    var ipco = 0
    val safe = children(0, bytes.size) { top, begin, end ->
        if (top == 0x6d6f6f76) false // moov: only file-level still images in this dialect
        else if (top != 0x6d657461) true else if (++meta != 1 || end - begin < 4 || data.getInt(begin) != 0) false
        else children(begin + 4, end) { item, sub, limit ->
            if (item != 0x69707270) true else if (++iprp != 1) false else children(sub, limit) { prop, from, until ->
                if (prop != 0x6970636f) true else if (++ipco != 1) false else children(from, until) { type, payload, last ->
                    when (type) {
                        0x69726f74 -> last - payload == 1 && bytes[payload] == 0.toByte() // irot
                        0x68766343, 0x69737065, 0x70697869, 0x636f6c72 -> true // hvcC, ispe, pixi, colr
                        // Includes imir, clap, iscl, and all unknown future properties.
                        else -> false
                    }
                }
            }
        }
    }
    return safe && meta == 1 && iprp == 1 && ipco == 1
}
