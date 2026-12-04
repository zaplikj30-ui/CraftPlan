package cz.craftplan.app

/** Diagnostic only. The persisted photo quality setting is independent of this camera request. */
internal enum class CameraShutterTrial(val jpegQualityOverride: Int? = null, val deviceZslRequest: Boolean? = null) {
    OFF, BASELINE, LATENCY(100), BUFFERED(100),
    DEVICE_DEFAULT(100), DEVICE_OFF(100, false), DEVICE_ON(100, true);

    val isDeviceZslTrial: Boolean
        get() = this == DEVICE_DEFAULT || this == DEVICE_OFF || this == DEVICE_ON

    fun allowed(debug: Boolean): CameraShutterTrial = if (debug) this else OFF

    fun effective(
        bufferedSupported: Boolean, flashOff: Boolean, torchActive: Boolean, deviceZslSupported: Boolean = false,
    ): CameraShutterTrial = when {
        this == BUFFERED && (!bufferedSupported || !flashOff || torchActive) -> BASELINE
        isDeviceZslTrial && (!deviceZslSupported || !flashOff || torchActive) -> BASELINE
        else -> this
    }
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

internal data class BufferedCaptureEvidence(val confirmed: Boolean, val sensorMinusPressNs: Long?)

/** One bound use case, only one shutter request in flight. No timing across incomparable clocks. */
internal class BufferedCaptureProbe {
    private var pressedNs: Long? = null
    private var evidence: BufferedCaptureEvidence? = null

    @Synchronized fun begin(now: Long) {
        pressedNs = now
        evidence = null
    }

    @Synchronized fun recordReprocess(sensorNs: Long?, realtimeClock: Boolean) {
        val pressed = pressedNs ?: return
        if (evidence == null) evidence =
            BufferedCaptureEvidence(true, sensorNs?.takeIf { realtimeClock && it > 0 }?.minus(pressed))
    }

    @Synchronized fun finish(): BufferedCaptureEvidence {
        val result = evidence ?: BufferedCaptureEvidence(false, null)
        pressedNs = null
        evidence = null
        return result
    }
}


internal data class DeviceZslEvidence(
    val requestZsl: Boolean?, val resultZsl: Boolean?, val reprocess: Boolean, val sensorMinusPressNs: Long?,
)

/** Diagnostic output only. Never delays image delivery or invents a comparable sensor clock. */
internal class DeviceZslCaptureProbe {
    private var pressedNs: Long? = null
    private var evidence: DeviceZslEvidence? = null

    @Synchronized fun begin(pressed: Long) {
        pressedNs = pressed
        evidence = null
    }

    @Synchronized fun record(
        requestZsl: Boolean?, resultZsl: Boolean?, reprocess: Boolean, sensorNs: Long?,
        realtimeClock: Boolean, stillCapture: Boolean = true,
    ) {
        val pressed = pressedNs ?: return
        if (!stillCapture || evidence != null) return
        evidence = DeviceZslEvidence(requestZsl, resultZsl, reprocess,
            sensorNs?.takeIf { realtimeClock && it > 0 }?.minus(pressed))
    }

    @Synchronized fun finish(): DeviceZslEvidence? = evidence.also {
        pressedNs = null
        evidence = null
    }
}
