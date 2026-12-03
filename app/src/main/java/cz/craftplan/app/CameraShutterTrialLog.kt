package cz.craftplan.app

import android.os.SystemClock
import android.util.Log

internal const val CAMERA_SHUTTER_TRIAL_TAG = "CraftPlanShutter"

/** Only the opt-in lab mode measures. No paths, timestamps from EXIF, media IDs or content. */
internal fun cameraShutterTrialFor(builtIn: Boolean): CameraShutterTrial =
    if (BuildConfig.ENABLE_STRESS_TOOLS && builtIn) CameraShutterTrialSession.current else CameraShutterTrial.OFF

internal enum class CameraShutterStage { STAGING, PREVIEW_MODEL, VERIFIED_CONFIRMATION }

internal inline fun <T> CameraShutterTrial.measureStage(stage: CameraShutterStage, run: () -> T): T {
    if (this == CameraShutterTrial.OFF) return run()
    val started = SystemClock.elapsedRealtimeNanos()
    var completed = false
    try {
        return run().also { completed = true }
    } finally {
        Log.i(CAMERA_SHUTTER_TRIAL_TAG,
            "stage=$stage trialSelection=$this success=$completed elapsedNs=${SystemClock.elapsedRealtimeNanos() - started}")
    }
}
