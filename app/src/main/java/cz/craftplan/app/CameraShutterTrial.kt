package cz.craftplan.app

/** Diagnostic only. The persisted photo quality setting is independent of this camera request. */
internal enum class CameraShutterTrial(val jpegQualityOverride: Int? = null) {
    OFF, BASELINE, LATENCY(100);

    fun allowed(debug: Boolean): CameraShutterTrial = if (debug) this else OFF
}

/** Main-thread selection; never persisted and never used to recover or confirm a photo. */
internal object CameraShutterTrialSession {
    var current: CameraShutterTrial = CameraShutterTrial.OFF
}

internal data class CameraShutterIntervals(
    val preparationNs: Long?,
    val requestToExposureStartNs: Long?,
    val exposureStartToResultNs: Long?,
    val totalNs: Long,
)

/** Use one monotonic clock. A callback reports exposure START, not exposure completion or durability. */
internal class CameraShutterTiming(private val pressedNs: Long) {
    private var submittedNs: Long? = null
    private var exposureStartedNs: Long? = null

    fun submitted(now: Long) {
        if (submittedNs == null && now >= pressedNs) submittedNs = now
    }

    fun exposureStarted(now: Long) {
        if (exposureStartedNs == null && submittedNs?.let { now >= it } == true) exposureStartedNs = now
    }

    fun completed(now: Long): CameraShutterIntervals {
        val submission = submittedNs?.takeIf { it <= now }
        val exposure = exposureStartedNs?.takeIf { it <= now && submission != null }
        return CameraShutterIntervals(
            submission?.minus(pressedNs),
            if (exposure != null && submission != null) exposure - submission else null,
            exposure?.let { now - it },
            (now - pressedNs).coerceAtLeast(0),
        )
    }
}
