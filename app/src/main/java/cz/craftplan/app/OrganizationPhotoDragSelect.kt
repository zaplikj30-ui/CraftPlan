package cz.craftplan.app

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest

/** Only a hold starting on an eligible photo takes ownership. Taps, folder
 * interactions and a regular swipe before the hold still belong to the grid. */
@Composable
internal fun rememberOrganizationPhotoDragSelect(
    grid: LazyGridState, scope: OrganizationPhotoScope, projection: OrganizationPhotoProjection, enabled: Boolean,
    addRange: (PhotoId, PhotoId) -> Unit,
): Modifier {
    val select by rememberUpdatedState(addRange)
    val idsByKey = remember(projection) { projection.eligible.associateBy { "photo:${it.name}" } }
    val edge = with(LocalDensity.current) { 48.dp.toPx() }
    val maxScrollPerSecond = with(LocalDensity.current) { 750.dp.toPx() }
    var active by remember(grid, scope, projection, enabled) { mutableStateOf<PhotoDrag?>(null) }

    fun hit(p: Offset): PhotoId? {
        val layout = grid.layoutInfo
        if (p.x < 0f || p.x >= layout.viewportSize.width ||
            p.y < 0f || p.y >= layout.viewportSize.height) return null
        return layout.visibleItemsInfo.firstNotNullOfOrNull { item ->
            val left = item.offset.x
            val top = item.offset.y - layout.viewportStartOffset
            if (p.x >= left && p.x < left + item.size.width &&
                p.y >= top && p.y < top + item.size.height) idsByKey[item.key] else null
        }
    }

    fun extend(drag: PhotoDrag, position: Offset) {
        val target = hit(position) ?: return
        if (target == drag.last) return
        select(drag.anchor, target)
        drag.last = target
    }

    // Slow continuous scroll at the edge, but only after the finger actually
    // starts to drag. A stationary long press alone selects a single photo.
    LaunchedEffect(grid, scope, projection, enabled, edge, maxScrollPerSecond) {
        if (!enabled) return@LaunchedEffect
        snapshotFlow { active?.movingPosition != null }.collectLatest { dragging ->
            if (!dragging) return@collectLatest
            var lastFrame = 0L
            while (true) {
                val now = withFrameNanos { it }
                val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1e9).toFloat().coerceIn(0f, .05f)
                lastFrame = now
                val drag = active ?: continue
                val p = drag.movingPosition ?: continue
                val viewport = grid.layoutInfo.viewportSize
                if (viewport.height < 2 || p.x < 0f || p.x >= viewport.width) continue
                val band = minOf(edge, viewport.height / 3f)
                val direction = when {
                    p.y < band -> -((band - p.y) / band).coerceIn(0f, 1f)
                    p.y > viewport.height - band -> ((p.y - viewport.height + band) / band).coerceIn(0f, 1f)
                    else -> 0f
                }
                if (dt == 0f || direction == 0f) continue
                if (direction > 0f && !grid.canScrollForward || direction < 0f && !grid.canScrollBackward) continue
                grid.scrollBy(dt * direction * maxScrollPerSecond)
                if (active === drag) {
                    val latest = drag.movingPosition ?: continue
                    extend(drag, Offset(latest.x, latest.y.coerceIn(0f, (viewport.height - 1).toFloat())))
                }
            }
        }
    }

    if (!enabled) return Modifier
    return Modifier.pointerInput(grid, scope, projection) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (down.type != PointerType.Touch && down.type != PointerType.Stylus) return@awaitEachGesture
            val anchor = hit(down.position) ?: return@awaitEachGesture
            val hold = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            if (hold.id != down.id || hit(hold.position) != anchor) return@awaitEachGesture
            val drag = PhotoDrag(anchor)
            active = drag
            select(anchor, anchor)
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val held = event.changes.find { it.id == down.id } ?: break
                    if (held.isConsumed) break
                    held.consume()
                    if (!held.pressed || event.changes.any { it.id != down.id && it.pressed }) break
                    if (held.position != held.previousPosition) {
                        drag.movingPosition = held.position
                        extend(drag, held.position)
                    }
                }
            } finally { active = null }
        }
    }
}

private class PhotoDrag(val anchor: PhotoId) {
    var last: PhotoId = anchor
    var movingPosition by mutableStateOf<Offset?>(null)
}
