package cz.craftplan.app

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
    modifier: Modifier = Modifier,
) {
    var xFraction by rememberSaveable { mutableFloatStateOf(1f) }
    var yFraction by rememberSaveable { mutableFloatStateOf(0.2f) }
    if (!visible) return

    val size = 48.dp
    val description = stringResource(R.string.product_diagnostics_recording)
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val travelX = with(density) { (maxWidth - size).coerceAtLeast(0.dp).toPx() }
        val travelY = with(density) { (maxHeight - size).coerceAtLeast(0.dp).toPx() }
        Surface(
            modifier = Modifier.absoluteOffset {
                IntOffset((xFraction * travelX).roundToInt(), (yFraction * travelY).roundToInt())
            }.size(size)
                .semantics { contentDescription = description }
                .pointerInput(travelX, travelY) {
                    detectDragGestures { change, delta ->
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
