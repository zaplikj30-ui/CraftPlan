package cz.craftplan.app

internal const val FAST_CAMERA_MAX_AGE_NS = 150_000_000L

internal fun fastCameraEligible(
    debug: Boolean, enabled: Boolean, rear: Boolean, zoom: Float, flashOff: Boolean, torchActive: Boolean,
): Boolean = debug && enabled && rear && zoom == 1f && flashOff && !torchActive

internal fun fastCameraFrameEligible(
    sensorNs: Long?, pressNs: Long, focusReady: Boolean, exposureReady: Boolean, comparableClock: Boolean,
): Boolean = comparableClock && focusReady && exposureReady && sensorNs != null && sensorNs > 0 &&
    sensorNs in (pressNs - FAST_CAMERA_MAX_AGE_NS)..pressNs

/** Enqueue acknowledged before talking to the camera worker; teardown can always finish the lease. */
internal class FastCameraCompletion<T : Any> {
    private val pending = java.util.concurrent.atomic.AtomicReference<T?>(null)

    fun claim(value: T): Boolean = pending.compareAndSet(null, value)
    fun finish(value: T): Boolean = pending.compareAndSet(value, null)
    fun cancelPending(): T? = pending.getAndSet(null)
}
