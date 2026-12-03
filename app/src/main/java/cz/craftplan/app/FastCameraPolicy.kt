package cz.craftplan.app

internal const val FAST_CAMERA_MAX_AGE_NS = 150_000_000L

// Limit the four retained frames and Camera2 buffers to the tested ~12.5 MP budget.
private const val FAST_CAMERA_MAX_PIXELS = 12_500_000L

internal data class FastCameraSize(val width: Int, val height: Int)

internal fun nativeFastCameraSize(width: Int, height: Int): FastCameraSize? =
    if (width > 0 && height > 0 && width.toLong() * height <= FAST_CAMERA_MAX_PIXELS)
        FastCameraSize(maxOf(width, height), minOf(width, height))
    else null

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
