package cz.craftplan.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

internal data class CameraOrientationSample(val x: Float, val y: Float, val z: Float, val w: Float?, val roll: Float?)

internal class CameraControlOrientation(initialDisplay: Int) {
    var displayDegrees by mutableIntStateOf(initialDisplay)
    var confirmedDegrees by mutableStateOf<Int?>(null)
    var source by mutableStateOf<String?>(null)
    var sample by mutableStateOf<CameraOrientationSample?>(null)
}

@Composable
internal fun rememberCameraControlOrientation(
    activity: ComponentActivity,
    diagnosticsEnabled: Boolean,
): CameraControlOrientation {
    val orientation = remember(activity) {
        val display = activity.window.decorView.display ?: activity.display
        CameraControlOrientation(display?.rotation?.let(::surfaceDegrees) ?: 0)
    }
    val collectDiagnostics by rememberUpdatedState(diagnosticsEnabled)
    LaunchedEffect(diagnosticsEnabled) {
        if (!diagnosticsEnabled) orientation.sample = null
    }
    DisposableEffect(activity) {
        val sensors = activity.getSystemService(SensorManager::class.java)
        val displays = activity.getSystemService(DisplayManager::class.java)
        val handler = Handler(Looper.getMainLooper())
        val matrix = FloatArray(9)
        var selected: Sensor? = null
        var lastDiagnostic = Long.MIN_VALUE
        fun currentDisplay() = activity.window.decorView.display ?: activity.display
        fun updateDisplay() {
            currentDisplay()?.let { orientation.displayDegrees = surfaceDegrees(it.rotation) }
        }
        val displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (currentDisplay()?.displayId == displayId) updateDisplay()
            }
        }
        val sensorListener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor != selected) return
                val values = event.values
                val gravity = event.sensor.type == Sensor.TYPE_GRAVITY
                if (!gravity) SensorManager.getRotationMatrixFromVector(matrix, values)
                // Row 3 of device-to-world rotation is world-up in device coordinates.
                val x = if (gravity) values[0] else matrix[6]
                val y = if (gravity) values[1] else matrix[7]
                val z = if (gravity) values[2] else matrix[8]
                val roll = cameraGravityRoll(x, y, z)
                if (roll != null) {
                    orientation.confirmedDegrees = confirmedCameraDirection(
                        orientation.confirmedDegrees ?: orientation.displayDegrees, roll,
                    )
                }
                if (collectDiagnostics &&
                    (lastDiagnostic == Long.MIN_VALUE || event.timestamp - lastDiagnostic >= 200_000_000L)
                ) {
                    lastDiagnostic = event.timestamp
                    orientation.sample = CameraOrientationSample(
                        values[0], values[1], values[2], if (gravity) null else values.getOrNull(3), roll,
                    )
                }
            }
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    updateDisplay()
                    lastDiagnostic = Long.MIN_VALUE
                    selected = listOf(Sensor.TYPE_GRAVITY, Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR)
                        .asSequence()
                        .mapNotNull { sensors?.getDefaultSensor(it) }
                        .firstOrNull {
                            sensors?.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_UI, handler) == true
                        }
                    orientation.source = selected?.stringType
                }
                Lifecycle.Event.ON_PAUSE -> {
                    selected = null
                    sensors?.unregisterListener(sensorListener)
                    orientation.sample = null
                }
                else -> Unit
            }
        }
        displays?.registerDisplayListener(displayListener, handler)
        activity.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            selected = null
            sensors?.unregisterListener(sensorListener)
            displays?.unregisterDisplayListener(displayListener)
            activity.lifecycle.removeObserver(lifecycleObserver)
        }
    }
    return orientation
}
