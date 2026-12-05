package cz.craftplan.app

internal const val ORGANIZATION_THUMBNAIL_EDGE = 256
internal const val ORGANIZATION_PREVIEW_EDGE = 1600

/** Local presentation setting, independent of gallery source and organizational context. */
internal enum class OrganizationViewMode(val preference: String, val minimumTileDp: Int?) {
    LARGE("large", 176),
    SMALL("small", 104),
    LIST("list", null),
    NAMES("names", null);

    val showsThumbnail: Boolean get() = this != NAMES

    companion object {
        fun fromPreference(value: String?): OrganizationViewMode =
            entries.firstOrNull { it.preference == value } ?: NAMES
    }
}

internal fun legacyThumbnailSample(width: Int, height: Int, maximumEdge: Int): Int {
    require(width > 0 && height > 0 && maximumEdge > 0)
    val edge = maxOf(width, height)
    var sample = 1
    while ((edge.toLong() + sample - 1) / sample > maximumEdge && sample < (1 shl 30)) sample *= 2
    return sample
}
