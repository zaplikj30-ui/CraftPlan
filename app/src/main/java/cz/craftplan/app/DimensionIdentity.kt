package cz.craftplan.app

/** Reserved UUID namespaces for existing synthetic documents and render-only fixtures. */
internal object DimensionIdentity {
    // These UUIDs have version 0; manually created dimensions use random version 4 IDs.
    const val PERSISTENT_SYNTHETIC_NAMESPACE = 0x4350535452450353L
    const val TRANSIENT_NAMESPACE = 0x4350535452450354L

    fun isPersistentSynthetic(dimension: PhotoDimension): Boolean =
        dimension.photoId == PhotoId.SYNTHETIC_WORKBENCH &&
            dimension.id.mostSignificantBits == PERSISTENT_SYNTHETIC_NAMESPACE

    fun isTransient(dimension: PhotoDimension): Boolean = dimension.id.mostSignificantBits == TRANSIENT_NAMESPACE
}
