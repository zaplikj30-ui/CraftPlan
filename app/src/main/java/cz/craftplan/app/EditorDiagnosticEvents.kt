package cz.craftplan.app

internal enum class DiagnosticAction {
    DRAWING, PAN, PINCH_ATTEMPT, PINCH, TAP, SELECT, EDIT_START, EDIT_END, EDIT_BODY, EDIT_LABEL, EDIT_SPAN, OPEN_VALUE,
    COMMIT_VALUE, CANCEL_VALUE, NOTES, LABEL_LOCK, FIT, TOOL, DELETE, UNDO, REDO, GENERATE,
    CLEAR_BATCH, TOOLBAR, ORIENTATION, SCENE, PREPARATION, DRAW, HIT_TEST, FRAME,
}
internal enum class PhotoListDiagnosticStage {
    HOME_LAYOUT, REFRESH_START, RECOVERY_START, RECOVERY_END, LIST_START, LIST_END,
    LIST_LAYOUT, REFRESH_FAILED, REFRESH_CANCELED, RECOVERY_PREVIEW_START, RECOVERY_PREVIEW_END,
}

internal enum class PhotoImportDiagnosticStage {
    REFRESH_WAIT, CAPACITY, CAPACITY_SOURCE_SIZE, CAPACITY_VOLUME, CAPACITY_ALLOCATABLE, CAPACITY_STATFS, SOURCE_OPEN, RECEIVE_TOTAL, STAGE_STREAM, STAGE_FILE_SYNC,
    STAGE_VERIFY, STAGE_RENAME, STAGE_DIRECTORY_SYNC, PREVIEW_TOTAL, PREVIEW_READ_VERIFY,
    CATALOG_LOOKUP, DECODE, CONFIRMATION_EVIDENCE, QUALITY_PROCESS, CONFIRM_TOTAL, LIST_REFRESH,
}

/** One import, one sequential coroutine. Collect timings on IO, publish only on Main. */
internal class PhotoImportTiming(val session: Any, val now: () -> Long) {
    val started = now()
    data class Sample(val stage: PhotoImportDiagnosticStage, val elapsedNs: Long, val completed: Boolean)
    val samples = mutableListOf<Sample>()
}

internal inline fun <T> PhotoImportTiming?.measure(stage: PhotoImportDiagnosticStage, block: () -> T): T {
    if (this == null) return block()
    val start = now()
    var completed = false
    try {
        return block().also { completed = true }
    } finally {
        samples.add(PhotoImportTiming.Sample(stage, (now() - start).coerceAtLeast(0), completed))
    }
}

internal enum class DiagnosticResult { START, APPLIED, UNCHANGED, MISSED, REJECTED, CANCELED }
internal enum class CalculationInputSource { FIELD, NATIVE_FIELD, KEYPAD, INK }
internal enum class CalculationInputDecision { CALCULATE, EDIT, UNCHANGED, INK_BLOCKED, LIMIT_BLOCKED, ECHO_IGNORED }
internal enum class DiagnosticTouch { DOWN, MOVE, UP, POINTER_DOWN, POINTER_UP, CANCEL }
internal enum class PenWindowEvent { DOWN, MOVE, UP, CANCEL, POINTER_DOWN, POINTER_UP, HOVER_ENTER, HOVER_MOVE, HOVER_EXIT }
internal enum class PenDiagnosticStage {
    WINDOW_ATTACHED, WINDOW_UNAVAILABLE, WINDOW_DETACHED,
    ROOT_DOWN, ROOT_ROUTE, ROOT_RELEASE, ROOT_ABORT,
    FIELD_DOWN, FIELD_ALREADY_OWNED, FIELD_RELEASE, FIELD_ABORT,
    TAP, DOUBLE_TAP, HOLD, OPEN_FIELD, OPEN_BLOCKED, LOCAL_COMMA,
}
internal enum class KeypadDiagnosticStage {
    WARMUP_START, WARMUP_END, WARMUP_FAILED, WARMUP_MODEL_CHECK_START, WARMUP_MODEL_CHECK_END,
    SETTINGS_START, SETTINGS_END, MODEL_CHECK_START, MODEL_CHECK_END,
    MODEL_CHECK_DEFERRED, MODEL_CHECK_RELEASED,
    MODEL_TASK_START, MODEL_TASK_CREATED, MODEL_TASK_JOINED, WINDOW_ATTACHED, WINDOW_UNAVAILABLE, WINDOW_DETACHED,
    REVEAL_REQUEST, FIRST_PREPARED, ANIMATION_START, ANIMATION_END, ANIMATION_CANCELED, NATIVE_HANDOFF,
}

internal data class DiagnosticGripBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun contains(x: Float, y: Float): Boolean = x >= left && x < right && y >= top && y < bottom
}

/** Main-thread recorder for the synthetic editor. Its schema cannot carry measurement text or photos. */

internal enum class ProbePhase { IDLE, PAN, ZOOM, OTHER, UNKNOWN }

/** The ViewModel supplies the identity of the open photo only when its bitmap is ready. */
internal data class EditorProbeContext(val photoId: PhotoId?, val dimensionCount: Int)
