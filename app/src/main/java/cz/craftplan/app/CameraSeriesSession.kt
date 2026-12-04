package cz.craftplan.app

/**
 * One explicit Quick Measurement series, in memory only. Never infer membership
 * from a restored camera result, a preference, or a staged recovery candidate.
 */
internal class CameraSeriesSession(val camera: PhotoCamera, val nodeId: String? = null) {
    private var attempt: PhotoId? = null
    private var ready = false
    private var continueAfterSave: Boolean? = null

    fun bind(id: PhotoId) {
        check(!ready)
        attempt = id
        continueAfterSave = null
    }

    fun matches(id: PhotoId) = attempt == id && !ready

    /** Only an unresolved confirmation retry keeps the last explicit choice for this attempt. */
    fun saveIntent(id: PhotoId, requestedContinue: Boolean, retryingConfirmation: Boolean): Boolean? {
        if (!matches(id)) return null
        if (retryingConfirmation) continueAfterSave?.let { return it }
        return requestedContinue.also { continueAfterSave = it }
    }

    fun confirm(id: PhotoId): Boolean {
        if (!matches(id)) return false
        attempt = null
        ready = true
        return true
    }

    fun take(camera: PhotoCamera): Boolean {
        if (!ready || this.camera != camera) return false
        ready = false
        return true
    }
}
