package cz.craftplan.app

import android.graphics.ImageDecoder
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import java.nio.ByteBuffer

/** New non-JPEG originals are opened in the decoder's display-oriented coordinate plane. */
internal fun previewStaticImport(
    candidate: ImportCandidate,
    bytes: ByteArray,
    existing: StoredPhoto?,
    maximumEdge: Int = 2048,
): ImportPreview {
    require(maximumEdge > 0 && bytes.size in 1..MAX_PHOTO_BYTES)
    var resolved: StoredPhoto? = null
    val bitmap = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val format = PhotoMediaFormat.fromMime(info.mimeType)?.takeIf { it != PhotoMediaFormat.JPEG }
                ?: throw ImportValidationFailure(ImportRejection.UNSUPPORTED_PHOTO_FORMAT)
            if (info.isAnimated) throw ImportValidationFailure(ImportRejection.UNSUPPORTED_PHOTO_FORMAT)
            val (width, height) = info.size.let { it.width to it.height }
            if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PHOTO_PIXELS) {
                throw ImportValidationFailure(ImportRejection.PHOTO_PIXEL_LIMIT)
            }
            val singleStill = when (format) {
                PhotoMediaFormat.PNG -> hasStaticPngHeader(bytes)
                PhotoMediaFormat.HEIF -> isSingleHeifImage(bytes)
                PhotoMediaFormat.JPEG -> false
            }
            if (!singleStill) throw ImportValidationFailure(ImportRejection.UNSUPPORTED_PHOTO_FORMAT)
            val photo = existing ?: StoredPhoto(
                candidate.photoId, photoMediaId(candidate.photoId), candidate.digest, bytes.size,
                width, height, null, 2, 1, PhotoQuality.FULL.storedName, format.mime,
            )
            require(photo.id == candidate.photoId && photo.sha256 == candidate.digest && photo.size == bytes.size &&
                photo.mimeType == format.mime && photo.width == width && photo.height == height)
            resolved = photo
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val edge = maxOf(width, height)
            if (edge > maximumEdge) {
                fun scaled(n: Int) = (n.toLong() * maximumEdge / edge).toInt().coerceAtLeast(1)
                decoder.setTargetSize(scaled(width), scaled(height))
            }
            // Never accept a partial bitmap for a newly supported file type.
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
    return ImportPreview(candidate, checkNotNull(resolved), bitmap, false)
}

/** Classify only the container prefix before its first image-data chunk, never decode pixels.
 * APNG's animation control chunk must precede IDAT; Android validates the actual image. */
internal fun hasStaticPngHeader(bytes: ByteArray): Boolean {
    val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    if (bytes.size < signature.size || signature.indices.any { bytes[it] != signature[it] }) return false
    val input = ByteBuffer.wrap(bytes).apply { position(signature.size) }
    var first = true
    while (input.remaining() >= 12) {
        val length = input.int
        val type = input.int
        if (length < 0 || length > input.remaining() - 4) return false
        if (first && (type != 0x49484452 || length != 13)) return false // IHDR
        if (type == 0x6163544c || type == 0x6663544c || type == 0x66644154 || type == 0x49454e44) return false
        if (type == 0x49444154) return true // IDAT
        input.position(input.position() + length + 4)
        first = false
    }
    return false
}

/** Native container metadata, separate from pixel decode. Do not silently flatten a collection or movie. */
private fun isSingleHeifImage(bytes: ByteArray): Boolean {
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
    return try {
        source.use {
            MediaMetadataRetriever().use { metadata ->
                metadata.setDataSource(source)
                metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_IMAGE) == "yes" &&
                    metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_IMAGE_COUNT) == "1" &&
                    metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes"
            }
        }
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: IllegalStateException) {
        false
    }
}
