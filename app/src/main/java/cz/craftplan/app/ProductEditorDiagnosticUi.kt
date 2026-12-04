package cz.craftplan.app

import android.content.Context
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Only the marker accepts pointer input, not its parent. */
@Composable
internal fun ProductEditorDiagnosticFlag(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var xFraction by rememberSaveable { mutableFloatStateOf(1f) }
    var yFraction by rememberSaveable { mutableFloatStateOf(0.2f) }
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var moved by rememberSaveable { mutableStateOf(false) }
    fun fraction(value: Float, fallback: Float) = if (value.isFinite()) value.coerceIn(0f, 1f) else fallback
    LaunchedEffect(visible) {
        if (visible && !moved) {
            val position = withContext(Dispatchers.IO) {
                runCatching { readProductDiagnosticMarker(context) }.getOrNull()
            }
            if (!moved && position != null) {
                xFraction = fraction(position.first, 1f)
                yFraction = fraction(position.second, 0.2f)
            }
        }
    }
    if (!visible) return

    val size = 48.dp
    val description = stringResource(R.string.product_diagnostics_recording)
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val travelX = with(density) { (maxWidth - size).coerceAtLeast(0.dp).toPx() }
        val travelY = with(density) { (maxHeight - size).coerceAtLeast(0.dp).toPx() }
        Surface(
            onClick = onClick,
            modifier = Modifier.absoluteOffset {
                IntOffset((xFraction * travelX).roundToInt(), (yFraction * travelY).roundToInt())
            }.size(size)
                .semantics { contentDescription = description }
                .pointerInput(travelX, travelY) {
                    detectDragGestures(onDragEnd = {
                        val x = xFraction
                        val y = yFraction
                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                storeProductDiagnosticMarker(context, x, y)
                            }
                        }
                    }) { change, delta ->
                        moved = true
                        change.consume()
                        if (travelX > 0) xFraction = (xFraction + delta.x / travelX).coerceIn(0f, 1f)
                        if (travelY > 0) yFraction = (yFraction + delta.y / travelY).coerceIn(0f, 1f)
                    }
                },
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.tertiaryContainer,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text("⚑", style = MaterialTheme.typography.titleLarge)
            }
        }
    }
}

// Only invoked on IO, never as part of saving a photograph or starting diagnostics.
internal fun readProductDiagnosticMarker(context: Context): Pair<Float, Float> {
    val preferences = context.getSharedPreferences("f39-marker", Context.MODE_PRIVATE)
    return preferences.getFloat("x", 1f) to preferences.getFloat("y", 0.2f)
}

internal fun storeProductDiagnosticMarker(context: Context, x: Float, y: Float): Boolean =
    context.getSharedPreferences("f39-marker", Context.MODE_PRIVATE).edit()
        .putFloat("x", x).putFloat("y", y).commit()
