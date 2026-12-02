@file:Suppress("UNUSED_PARAMETER")

package cz.craftplan.app

import java.util.UUID

/** Release has no recording implementation. These taps never collect or export data. */
internal class EditorDiagnostics {
    val recording get() = false
    val recordingIdentity: Any? get() = null
    val isolateInkCheck get() = false
    val keepRecordingForImportPicker get() = false
    val metrics get() = EditorStressMetrics

    fun dimensionTextModeDrawn(mode: DimensionTextMode, count: Int, scale: Float, left: Float, top: Float) = Unit

    fun dimensionTextCacheFrame(entries: Int, bytes: Int, hits: Int, records: Int, fallbacks: Int) = Unit

    fun dimensionVectorFrame(entries: Int, hits: Int, builds: Int, fallbacks: Int, duringGesture: Boolean) = Unit

    fun dimensionAtlasFrame(entries: Int, bytes: Int, buildNs: Long, hits: Int, fallbacks: Int, duringGesture: Boolean) = Unit

    fun action(
        action: DiagnosticAction, result: DiagnosticResult,
        target: UUID? = null, detail: Number? = null,
    ) = Unit

    fun touch(
        kind: DiagnosticTouch, input: EditorPointerKind, x: Float, y: Float, pointers: Int,
        width: Int, height: Int, landscape: Boolean, dispatchDelayMs: Long, canceled: Boolean = false,
    ) = Unit

    fun toolbarWindowTouch(
        kind: DiagnosticTouch, input: EditorPointerKind, x: Float, y: Float,
        pointers: Int, canceled: Boolean, bounds: DiagnosticGripBounds?, toolbarState: Int,
        sharedBounds: DiagnosticGripBounds? = null,
    ) = Unit

    fun toolbarGripStart(input: EditorPointerKind, side: Boolean, x: Float, y: Float,
        width: Int, height: Int, threshold: Float, expanded: Boolean, shared: Boolean = false,
    ) = Unit

    fun toolbarGripEnd(reason: ToolbarGripOutcome, dx: Float, dy: Float, maxTravel: Float,
        expandedBefore: Boolean, expandedAfter: Boolean, shared: Boolean = false,
    ) = Unit

    fun photoListStage(stage: PhotoListDiagnosticStage, elapsedNs: Long? = null,
        count: Int? = null, pending: Int? = null,
    ) = Unit

    fun finishPhotoImportTiming(timing: PhotoImportTiming?, completed: Boolean) = Unit

    fun photoPublication(timing: PhotoImportTiming?, photo: StoredPhoto) = Unit

    fun calculationInput(
        field: DimensionField, source: CalculationInputSource, systemInput: Boolean,
        enabled: Boolean, decision: CalculationInputDecision,
        previous: String, next: String, selectionCollapsed: Boolean,
        caretAtEnd: Boolean, composingBefore: Boolean, composingAfter: Boolean,
    ) = Unit

    fun calculationResult(field: DimensionField, source: CalculationInputSource,
        success: Boolean, draftMatchedPrevious: Boolean, resultLength: Int?, fieldMatchesResult: Boolean?,
    ) = Unit

    fun keypadStage(stage: KeypadDiagnosticStage, detail: Number? = null) = Unit

    fun nativeImeOpen(field: DimensionField, attempt: Int, insetsRequest: Boolean,
        acknowledged: Boolean, composeVisible: Boolean, composeBottomPx: Int,
        nativeVisible: Boolean?, nativeBottomPx: Int?,
    ) = Unit

    fun penGesture(stage: PenDiagnosticStage, field: DimensionField? = null,
        eventMs: Long? = null, pending: Boolean? = null, enabled: Boolean? = null,
        ticket: Boolean? = null, kind: PenContactKind? = null, durationMs: Long? = null,
        displacementDp: Float? = null, pathDp: Float? = null, rawAction: Int? = null,
        consumed: Boolean? = null, selection: Boolean? = null, continuing: Boolean? = null,
    ) = Unit

    fun penShape(field: DimensionField?, kind: PenContactKind, points: List<PenPoint>, density: Float) = Unit

    fun keypadHeight(heightPx: Int) = Unit

    fun operation(action: DiagnosticAction, elapsedNs: Long) = Unit

    fun beginExternalImportPicker() = Unit

    fun finishExternalImportPicker() = Unit

    fun beginPhotoImportTiming(): PhotoImportTiming? = null

    fun rasterDetailsForRecording(): DimensionRasterDetails? = null

    fun inkCandidateObserver(field: DimensionField, strokeCount: Int, endMs: Long?,
        preContext: String): ((List<String>) -> Unit)? = null

    fun expired() = false
}

internal object EditorStressMetrics {
    fun beginGesture() = Unit
    fun prepareScene(elapsedNs: Long) = Unit
    fun draw(startedNs: Long, finishedNs: Long, duringGesture: Boolean) = Unit
    fun hit(elapsedNs: Long) = Unit
}
