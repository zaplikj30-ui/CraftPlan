package cz.craftplan.app

internal enum class PhotoQuality(val storedName: String, val maximumEdge: Int, val jpegQuality: Int) {
    FULL("full", 0, 100),
    MEDIUM("medium", 3000, 90),
    ECONOMY("economy", 1600, 82);

    fun dimensions(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val edge = maxOf(width, height)
        if (this == FULL || edge <= maximumEdge) return width to height
        fun scale(size: Int) = ((size.toLong() * maximumEdge + edge / 2) / edge).toInt().coerceAtLeast(1)
        return scale(width) to scale(height)
    }

    companion object {
        fun fromStoredName(value: String) = entries.singleOrNull { it.storedName == value }
    }
}

/** Only source provenance. These fields never describe the raster of the saved JPEG. */
internal enum class SourcePhotoTag(val exifName: String) {
    MAKE("Make"), MODEL("Model"), LENS_MAKE("LensMake"), LENS_MODEL("LensModel"),
    DATETIME("DateTime"), DATETIME_ORIGINAL("DateTimeOriginal"), DATETIME_DIGITIZED("DateTimeDigitized"),
    OFFSET_TIME("OffsetTime"), OFFSET_TIME_ORIGINAL("OffsetTimeOriginal"), OFFSET_TIME_DIGITIZED("OffsetTimeDigitized"),
    SUBSEC_TIME("SubSecTime"), SUBSEC_TIME_ORIGINAL("SubSecTimeOriginal"), SUBSEC_TIME_DIGITIZED("SubSecTimeDigitized"),
    GPS_LATITUDE("GPSLatitude"), GPS_LATITUDE_REF("GPSLatitudeRef"),
    GPS_LONGITUDE("GPSLongitude"), GPS_LONGITUDE_REF("GPSLongitudeRef"),
    GPS_ALTITUDE("GPSAltitude"), GPS_ALTITUDE_REF("GPSAltitudeRef"),
    GPS_DATESTAMP("GPSDateStamp"), GPS_TIMESTAMP("GPSTimeStamp"),
    EXPOSURE_TIME("ExposureTime"), F_NUMBER("FNumber"),
    FOCAL_LENGTH("FocalLength"), ISO("PhotographicSensitivity"),
}

internal const val MAX_SOURCE_PHOTO_TAG_LENGTH = 256
