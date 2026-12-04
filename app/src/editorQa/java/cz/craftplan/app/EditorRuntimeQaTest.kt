package cz.craftplan.app

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.Trace
import android.text.TextPaint
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.derivedStateOf
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Disposable-emulator tests. Fixture setup and model assertions use the actual
 * editor ViewModel, not reflection or a replacement renderer. Gestures are
 * delivered through Android UiAutomation; no synthetic customer media.
 */
class EditorRuntimeQaTest {
    private val instrumentation: Instrumentation
        get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var activity: MainActivity
    private lateinit var state: PhotoEditorState
    private var emptyFixtureConfirmed = false
    private var originalRequireSelection = false

    private fun <T> main(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private fun waitFor(description: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (main(condition)) return
            SystemClock.sleep(50)
        }
        fail("Timeout: " + description)
    }

    private fun findEditor(view: View): PhotoEditorView? {
        if (view is PhotoEditorView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            findEditor(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun editor(): PhotoEditorView =
        checkNotNull(findEditor(activity.window.decorView)) { "Actual editor view missing" }

    private fun waitSaved() {
        waitFor("confirmed synthetic revision", 60_000) {
            state.saveStatus == DocumentSaveStatus.SAVED && !state.hasUnsavedChanges
        }
    }

    private fun openSynthetic() {
        main { state.openPhoto(PhotoId.SYNTHETIC_WORKBENCH) }
        waitFor("synthetic editor attached") {
            state.currentPhoto?.id == PhotoId.SYNTHETIC_WORKBENCH &&
                findEditor(activity.window.decorView)?.let { it.isAttachedToWindow && it.width > 0 && it.height > 0 } == true
        }
        waitSaved()
    }

    @Before
    fun openDisposableFixture() {
        check(InstrumentationRegistry.getArguments().getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Disposable Android emulator required" }
        check(BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        check(instrumentation.targetContext.packageName == "cz.craftplan.app")
        activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ) as MainActivity
        state = main { ViewModelProvider(activity)[PhotoEditorState::class.java] }
        openSynthetic()
        main {
            check(state.scene.dimensions.isEmpty()) { "Refusing to overwrite pre-existing synthetic work" }
            emptyFixtureConfirmed = true
            originalRequireSelection = state.dimensionsRequireSelection
            state.updateDimensionsRequireSelection(true)
        }
        fit()
    }

    @After
    fun closeDisposableFixture() {
        if (!::activity.isInitialized) return
        try {
            if (::state.isInitialized && emptyFixtureConfirmed) {
                main {
                    state.stopDiagnostics()
                    check(state.currentPhoto?.id == PhotoId.SYNTHETIC_WORKBENCH)
                    // Only the fresh synthetic fixture was opened by this test.
                    state.valueDraft = null
                    state.updateDimensionsRequireSelection(originalRequireSelection)
                    if (state.scene.dimensions.isNotEmpty()) {
                        check(state.applyDimensionChange(
                            state.scene.copy(dimensions = emptyList(), selectedId = null, tool = DimensionTool.SELECT)
                        ))
                    }
                }
                waitSaved()
                main { state.closePhoto() }
            }
        } finally {
            main { activity.finish() }
        }
    }

    @Test
    fun editorRequestsLightCaptionControlsWithoutChangingStatusBarContrast() {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM)
        val lightCaption = android.view.WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
        val transparentCaption = android.view.WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND
        val lightStatus = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
        waitFor("Android window requests light caption controls in the actual editor") {
            val appearance = activity.window.insetsController?.systemBarsAppearance ?: return@waitFor false
            (appearance and (lightCaption or transparentCaption or lightStatus)) == transparentCaption
        }
    }

    private fun fit() {
        val request = main {
            state.requestFit()
            state.fitRequest
        }
        waitFor("fit applied to actual View") { editor().fitRequest == request }
        SystemClock.sleep(180)
    }

    private fun setTool(tool: DimensionTool) {
        main { state.scene = state.scene.copy(tool = tool, selectedId = null) }
        waitFor("drawing tool applied") { editor().scene.tool == tool && editor().scene.selectedId == null }
    }

    private fun install(dimensions: List<PhotoDimension>, selected: UUID? = null) {
        main {
            check(state.scene.photoId == PhotoId.SYNTHETIC_WORKBENCH)
            check(state.applyDimensionChange(
                state.scene.copy(dimensions = dimensions, selectedId = selected, tool = DimensionTool.SELECT)
            ))
        }
        waitFor("scene published to View") { editor().scene.dimensions == dimensions }
        waitSaved()
        fit()
    }

    private data class Point(val x: Float, val y: Float)
    private data class ViewBounds(val left: Int, val top: Int, val width: Int, val height: Int) {
        fun point(u: Float, v: Float) = Point(left + u * width, top + v * height)
        fun photo(u: Float, v: Float): Point {
            val scale = minOf(width / 1200f, height / 800f)
            return Point(
                left + (width - 1200f * scale) / 2f + u * 1200f * scale,
                top + (height - 800f * scale) / 2f + v * 800f * scale,
            )
        }
    }
    private fun bounds(): ViewBounds = main {
        val view = editor()
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        ViewBounds(location[0], location[1], view.width, view.height)
    }

    private fun touchEvent(
        down: Long, action: Int, points: List<Point>, stylus: Boolean = false, flags: Int = 0,
    ): MotionEvent {
        val properties = Array(points.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = i
                toolType = if (stylus) MotionEvent.TOOL_TYPE_STYLUS else MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(points.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = points[i].x
                y = points[i].y
                pressure = 1f
                size = .1f
            }
        }
        return MotionEvent.obtain(
            down, SystemClock.uptimeMillis(), action, points.size, properties, coords,
            0, 0, 1f, 1f, 0, 0,
            if (stylus) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN, flags,
        )
    }

    private fun inject(down: Long, action: Int, points: List<Point>, stylus: Boolean = false) {
        val event = touchEvent(down, action, points, stylus)
        try {
            check(instrumentation.uiAutomation.injectInputEvent(event, true)) { "Android rejected input event $action" }
        } finally {
            event.recycle()
        }
    }

    private fun drag(from: Point, to: Point, cancel: Boolean = false, stylus: Boolean = false, steps: Int = 12) {
        val down = SystemClock.uptimeMillis()
        inject(down, MotionEvent.ACTION_DOWN, listOf(from), stylus)
        for (i in 1..steps) {
            SystemClock.sleep(16)
            val t = i.toFloat() / steps
            inject(down, MotionEvent.ACTION_MOVE, listOf(Point(from.x + (to.x-from.x)*t, from.y + (to.y-from.y)*t)), stylus)
        }
        inject(down, if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, listOf(to), stylus)
    }

    private fun tap(point: Point) {
        val down = SystemClock.uptimeMillis()
        inject(down, MotionEvent.ACTION_DOWN, listOf(point))
        SystemClock.sleep(40)
        inject(down, MotionEvent.ACTION_UP, listOf(point))
    }

    private fun pinch(b: ViewBounds, steps: Int = 16, outward: Boolean = true) {
        val center = b.point(.5f, .52f)
        fun points(radius: Float) = listOf(Point(center.x-radius, center.y), Point(center.x+radius, center.y))
        val r0 = b.width * if (outward) .14f else .30f
        val r1 = b.width * if (outward) .30f else .14f
        val down = SystemClock.uptimeMillis()
        inject(down, MotionEvent.ACTION_DOWN, points(r0).take(1))
        inject(down, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), points(r0))
        for (i in 1..steps) {
            SystemClock.sleep(16)
            inject(down, MotionEvent.ACTION_MOVE, points(r0 + (r1-r0)*i/steps))
        }
        inject(down, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), points(r1))
        inject(down, MotionEvent.ACTION_UP, points(r1).take(1))
    }

    private fun beginDiagnostics() {
        main {
            state.resetDiagnostics()
            if (!state.diagnosticsEnabled) state.toggleDiagnostics()
            state.startDiagnostics()
            check(state.diagnosticsRecording)
        }
        SystemClock.sleep(150)
    }

    private fun endDiagnostics(): String = main {
        state.stopDiagnostics()
        state.diagnostics.export("editor-qa", null, "disposable-emulator", Build.VERSION.SDK_INT)
    }

    private fun assertAction(report: String, action: String) {
        assertTrue("No $action APPLIED in actual editor diagnostics", report.lineSequence().any { "action $action APPLIED" in it })
    }

    private fun fixture(start: PhotoAnchor, end: PhotoAnchor, value: String? = null): PhotoDimension =
        PhotoDimension(UUID.randomUUID(), PhotoId.SYNTHETIC_WORKBENCH, start, end).let {
            if (value == null) it else it.withManualLength(value)
        }

    private fun drawOne(stylus: Boolean = false): PhotoDimension {
        setTool(DimensionTool.SINGLE)
        val b = bounds()
        drag(b.photo(.22f,.48f), b.photo(.75f,.48f), stylus = stylus)
        waitFor("real input committed one dimension") { state.scene.dimensions.size == 1 }
        waitSaved()
        return main { state.scene.dimensions.single() }
    }

    @Test
    fun drawCancelAndExactAnchors() {
        setTool(DimensionTool.SINGLE)
        val b = bounds()
        drag(b.photo(.22f,.48f), b.photo(.75f,.48f), cancel = true)
        main {
            assertTrue(state.scene.dimensions.isEmpty())
            assertFalse(state.history.canUndo)
        }
        val dimension = drawOne()
        assertEquals(MeasurementState.UNMEASURED, dimension.measurementState)
        assertEquals(PhotoId.SYNTHETIC_WORKBENCH, dimension.photoId)
        assertEquals(.22f, dimension.start.u, .025f)
        assertEquals(.75f, dimension.end.u, .025f)
        assertEquals(.48f, dimension.start.v, .025f)
        assertEquals(.48f, dimension.end.v, .025f)
    }

    @Test
    fun stylusStreamCreatesUnmeasuredDimension() {
        val dimension = drawOne(stylus = true)
        assertEquals(MeasurementState.UNMEASURED, dimension.measurementState)
        assertTrue(dimension.start.u < dimension.end.u)
    }

    @Test
    fun nearbyEndpointSelectionAndMovePreserveOtherAnchorAndValue() {
        val a = fixture(PhotoAnchor(.25f,.40f), PhotoAnchor(.25f,.65f), "1250,123456789 mm")
        val b = fixture(PhotoAnchor(.35f,.40f), PhotoAnchor(.35f,.65f), "1/3 in")
        assertNotNull(a.measurement)
        assertNotNull(b.measurement)
        install(listOf(a,b), a.id)
        val box = bounds()
        tap(box.photo(.35f,.40f))
        waitFor("nearby exact endpoint selected") { state.scene.selectedId == b.id && editor().scene.selectedId == b.id }
        main { assertEquals(listOf(a,b), state.scene.dimensions) }
        drag(box.photo(.35f,.65f), box.photo(.48f,.72f))
        waitFor("endpoint edit committed") { state.scene.find(b.id)?.end != b.end }
        waitSaved()
        main {
            val changed = checkNotNull(state.scene.find(b.id))
            assertEquals(a, state.scene.find(a.id))
            assertEquals(b.start, changed.start)
            assertEquals(b.measurement, changed.measurement)
            assertEquals(b.displayUnit, changed.displayUnit)
            assertEquals(.48f, changed.end.u, .035f)
            assertEquals(.72f, changed.end.v, .035f)
        }
    }

    @Test
    fun canceledEndpointEditRetainsExactOriginal() {
        val d = fixture(PhotoAnchor(.22f,.42f), PhotoAnchor(.70f,.42f), "850,123456789 mm")
        install(listOf(d), d.id)
        val history = main { state.history }
        val b = bounds()
        drag(b.photo(.70f,.42f), b.photo(.78f,.56f), cancel = true)
        main {
            assertEquals(listOf(d), state.scene.dimensions)
            assertEquals(history, state.history)
        }
        waitSaved()
    }

    @Test
    fun pinchDuringDrawingDoesNotCreateDimension() {
        setTool(DimensionTool.SINGLE)
        beginDiagnostics()
        pinch(bounds())
        val report = endDiagnostics()
        assertAction(report,"PINCH")
        main {
            assertTrue(state.scene.dimensions.isEmpty())
            assertFalse(state.history.canUndo)
        }
        waitSaved()
    }

    @Test
    fun exactValueUndoPanRedoAndDurableReopen() {
        val original = drawOne()
        val parsed = checkNotNull(ManualLengthMeasurement.parse("1/3 in"))
        main {
            state.openValue(original)
            state.valueDraft = checkNotNull(state.valueDraft).type("1/3 in")
            assertTrue(state.confirmValue())
        }
        waitSaved()
        val measured = main { checkNotNull(state.scene.find(original.id)) }
        assertEquals(parsed.length, measured.measurement?.length)
        assertEquals(original.start, measured.start)
        assertEquals(original.end, measured.end)
        main {
            state.undo()
            assertEquals(original, state.scene.find(original.id))
            assertTrue(state.history.canRedo)
            state.scene = state.scene.select(null)
        }
        waitSaved()
        waitFor("selection cleared in View") { editor().scene.selectedId == null }
        beginDiagnostics()
        val b = bounds()
        drag(b.point(.28f,.58f), b.point(.54f,.58f))
        assertAction(endDiagnostics(),"PAN")
        main {
            assertEquals(original, state.scene.find(original.id))
            assertTrue(state.history.canRedo)
            state.redo()
            assertEquals(measured, state.scene.find(original.id))
        }
        waitSaved()
        main { state.closePhoto() }
        openSynthetic()
        main { assertEquals(listOf(measured), state.scene.dimensions) }
    }

    @Test
    fun realZeroIsNotUnmeasured() {
        val d = drawOne()
        main {
            assertEquals(MeasurementState.UNMEASURED, d.measurementState)
            state.openValue(d)
            state.valueDraft = checkNotNull(state.valueDraft).type("0 mm")
            assertTrue(state.confirmValue())
        }
        waitSaved()
        val zero = main { state.scene.dimensions.single() }
        assertEquals(MeasurementState.MEASURED, zero.measurementState)
        assertEquals(checkNotNull(ManualLengthMeasurement.parse("0 mm")).length, zero.measurement?.length)
        main {
            state.undo()
            assertEquals(MeasurementState.UNMEASURED, state.scene.dimensions.single().measurementState)
            state.redo()
            assertEquals(zero, state.scene.dimensions.single())
        }
        waitSaved()
    }

    /**
     * Component-level pixel check, deliberately software Canvas. Not a claim
     * about GPU output or physical S Pen. The real View draws its own magnifier.
     */
    @Test
    fun magnifierRendersAndCancelRestoresCanvas() = main {
        val bitmap = Bitmap.createBitmap(1200,800,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.DKGRAY) }
        val view = PhotoEditorView(instrumentation.targetContext, bitmap, StoredPhoto.synthetic)
        view.layout(0,0,1200,800)
        view.scene = DimensionScene().prepareSingle()
        fun raster(): Bitmap = Bitmap.createBitmap(1200,800,Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        val before = raster()
        val down = SystemClock.uptimeMillis()
        fun event(action: Int,x: Float,y: Float) {
            val e = MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0)
            try { view.dispatchTouchEvent(e) } finally { e.recycle() }
        }
        var held: Bitmap? = null
        var after: Bitmap? = null
        try {
            event(MotionEvent.ACTION_DOWN,600f,550f)
            event(MotionEvent.ACTION_MOVE,780f,550f)
            val inProgress = raster()
            held = inProgress
            var changed = 0
            // Top corner is away from the held dimension at y=550.
            for(y in 0 until 360 step 3) for(x in 0 until 1200 step 3) {
                if(before.getPixel(x,y) != inProgress.getPixel(x,y)) changed++
            }
            assertTrue("Magnifier did not change top-region pixels", changed > 50)
            assertTrue(view.scene.dimensions.isEmpty())
            event(MotionEvent.ACTION_CANCEL,780f,550f)
            val canceled = raster()
            after = canceled
            assertTrue("Canceled preview remained visible",before.sameAs(canceled))
            assertTrue(view.scene.dimensions.isEmpty())
        } finally {
            event(MotionEvent.ACTION_CANCEL,780f,550f)
            before.recycle()
            held?.recycle()
            after?.recycle()
            bitmap.recycle()
        }
    }

    private fun readAppUi(): List<AccessibilityNodeInfo>? {
        val automation = instrumentation.uiAutomation
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) automation.clearCache()
        val root = automation.rootInActiveWindow ?: return null
        if (!root.refresh() || root.packageName?.toString() != instrumentation.targetContext.packageName) return null
        // Compose exposes virtual descendants but does not support find-by-text.
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        val visible = mutableListOf<AccessibilityNodeInfo>()
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 1_000) {
            val node = queue.removeFirst()
            if (node !== root && !node.refresh()) return null
            if (node.isVisibleToUser) visible.add(node)
            for (index in 0 until node.childCount) {
                queue.add(node.getChild(index, 0) ?: return null)
            }
        }
        return visible.takeIf { queue.isEmpty() }
    }

    private fun uiText(node: AccessibilityNodeInfo, text: String): Boolean =
        node.text?.toString() == text || node.contentDescription?.toString() == text

    private fun <T : Any> waitForAppUi(description: String, find: (List<AccessibilityNodeInfo>) -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 30_000
        do {
            instrumentation.waitForIdleSync()
            readAppUi()?.let(find)?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Missing visible app UI: $description")
    }

    @Test
    fun saveStatusRemainsByToolbarWhenCollapsedAndExpanded() {
        val originalExtra = main { state.toolbarExtraExpanded }
        val app = instrumentation.targetContext
        val editorBounds = main {
            val view = editor()
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
        }
        fun bottomStatus(id: Int, beforeY: Int = Int.MAX_VALUE): Rect {
            val label = app.getString(id)
            val bounds = waitForAppUi(label) { nodes ->
                nodes.firstOrNull { uiText(it, label) }?.let { node ->
                    Rect().apply { node.getBoundsInScreen(this) }.takeIf { !it.isEmpty && it.bottom < beforeY }
                }
            }
            assertTrue("Save status must be outside either top magnifier corner: $bounds",
                bounds.top > editorBounds.centerY())
            assertTrue("Status should stay on the end side of the toolbar: $bounds",
                bounds.centerX() > editorBounds.centerX())
            assertTrue("Status must remain inside the editor: $bounds", editorBounds.contains(bounds))
            return bounds
        }
        try {
            main { state.setToolbarExtraExpansion(false) }
            bottomStatus(R.string.document_saved)
            main { state.editGesture(true) }
            waitFor("editing status") { state.saveStatus == DocumentSaveStatus.EDITING }
            val collapsed = bottomStatus(R.string.document_editing)
            main { state.setToolbarExtraExpansion(true) }
            waitFor("extra toolbar open") { state.toolbarExtraExpanded }
            bottomStatus(R.string.document_editing, beforeY = collapsed.bottom)
            main { state.editGesture(false) }
            waitSaved()
            bottomStatus(R.string.document_saved)
        } finally {
            main { state.editGesture(false); state.setToolbarExtraExpansion(originalExtra) }
        }
    }

    @Test
    fun firstCameraChoiceListsBothCamerasWithoutRecommendation() {
        val app = instrumentation.targetContext
        fun tapText(id: Int) {
            val label = app.getString(id)
            var node = waitForAppUi(label) { nodes -> nodes.firstOrNull { uiText(it, label) } }
            while (!node.isClickable) {
                node = checkNotNull(node.getParent(0)) { "No clickable $label" }
                check(node.refresh()) { "Clickable $label became obsolete" }
            }
            assertTrue("Control is enabled and visible: $label", node.isEnabled && node.isVisibleToUser)
            assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        main {
            check(state.photoCamera == null) { "Expected fresh camera choice in the disposable fixture" }
            state.closePhoto()
        }
        try {
            tapText(R.string.organization_add)
            tapText(R.string.photo_camera_shoot)
            val both = listOf(R.string.photo_camera_craftplan, R.string.photo_camera_phone).map(app::getString)
            val nodes = waitForAppUi("both visible camera options") { visible ->
                visible.takeIf { both.all { label -> visible.any { uiText(it, label) } } }
            }
            val recommendation = "Doporučeno"
            assertFalse("The first camera chooser must not recommend one option", nodes.any {
                it.text?.toString()?.contains(recommendation) == true ||
                    it.contentDescription?.toString()?.contains(recommendation) == true
            })
            tapText(R.string.cancel_value)
            main { assertNull("Dismiss must not choose a camera", state.photoCamera) }
        } finally {
            openSynthetic()
        }
    }

    @Test
    fun closingEditorPermanentlyReleasesViewAndReopenUsesNewView() {
        val old = main { editor() }
        val bitmap = main { checkNotNull(state.photo) }
        main { state.closePhoto() }
        try {
            waitFor("permanent release") { old.isReleased && findEditor(activity.window.decorView) == null }
            main {
                old.releaseEditor() // Idempotent.
                assertFalse("Shared photo must not be recycled", bitmap.isRecycled)
                assertTrue(old.scene.dimensions.isEmpty())
                assertTrue(old.testOverlay.isEmpty())
                assertNull(old.diagnostics)
                assertNull(old.testProbe)
            }
        } finally {
            openSynthetic()
        }
        main {
            assertNotSame(old, editor())
            assertFalse(editor().isReleased)
            assertFalse(checkNotNull(state.photo).isRecycled)
        }
    }

    // Attach a real child View, but deliver directly to its handler to model
    // detach before a framework CANCEL has arrived.
    private fun withAttachedEditor(test: (PhotoEditorView) -> Unit) = main {
        val host = FrameLayout(activity)
        val bitmap = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888)
        val view = PhotoEditorView(activity, bitmap, StoredPhoto.synthetic)
        host.addView(view)
        activity.addContentView(host, ViewGroup.LayoutParams(1200, 800))
        view.layout(0, 0, 1200, 800)
        try {
            assertTrue(view.isAttachedToWindow)
            test(view)
            assertFalse(bitmap.isRecycled)
        } finally {
            host.removeView(view)
            view.releaseEditor()
            (host.parent as? ViewGroup)?.removeView(host)
        }
    }

    private fun reattach(view: PhotoEditorView) {
        val host = view.parent as ViewGroup
        host.removeView(view)
        assertFalse(view.isAttachedToWindow)
        host.addView(view)
        view.layout(0, 0, 1200, 800)
        assertTrue(view.isAttachedToWindow)
        assertFalse(view.isReleased)
    }

    private fun sendTouch(view: PhotoEditorView, down: Long, action: Int, vararg points: Point, flags: Int = 0): Boolean {
        val event = touchEvent(down, action, points.toList(), flags = flags)
        return try { view.onTouchEvent(event) } finally { event.recycle() }
    }

    @Test
    fun detachCancelsDrawingAndFreshDownCanCommitAfterReattach() = withAttachedEditor { view ->
        val scene = DimensionScene().prepareSingle()
        view.scene = scene
        val editing = mutableListOf<Boolean>()
        view.onGestureEditing = { editing += it }
        var commits = 0
        view.onCreateDimension = { commits++; true }
        val down = SystemClock.uptimeMillis() - 100
        val start = Point(470f, 450f)
        val end = Point(730f, 450f)
        assertTrue(sendTouch(view, down, MotionEvent.ACTION_DOWN, start))
        assertTrue(sendTouch(view, down, MotionEvent.ACTION_MOVE, end))
        val before = view.motionTestViewport()
        reattach(view)
        assertFalse(sendTouch(view, down, MotionEvent.ACTION_MOVE, end))
        assertFalse(sendTouch(view, down, MotionEvent.ACTION_UP, end))
        assertEquals(listOf(true, false), editing)
        assertEquals(0, commits)
        assertSame(scene, view.scene)
        assertEquals(before, view.motionTestViewport())

        val fresh = down + 50
        assertTrue(sendTouch(view, fresh, MotionEvent.ACTION_DOWN, start))
        assertFalse(sendTouch(view, down, MotionEvent.ACTION_UP, end))
        assertTrue(sendTouch(view, fresh, MotionEvent.ACTION_MOVE, end))
        assertTrue(sendTouch(view, fresh, MotionEvent.ACTION_UP, end))
        assertEquals(1, commits)
        assertEquals(listOf(true, false, true, false), editing)
    }

    @Test
    fun detachStopsPanAndOnlyNewDownMayMoveViewport() = withAttachedEditor { view ->
        val initial = view.motionTestViewport()
        val scene = view.scene
        val down = SystemClock.uptimeMillis() - 100
        val start = Point(400f, 450f)
        val moved = Point(460f, 450f)
        assertTrue(sendTouch(view, down, MotionEvent.ACTION_DOWN, start))
        assertTrue(sendTouch(view, down, MotionEvent.ACTION_MOVE, moved))
        val before = view.motionTestViewport()
        assertNotEquals(initial, before)
        reattach(view)
        assertFalse(sendTouch(view, down, MotionEvent.ACTION_MOVE, Point(560f, 450f)))
        assertFalse(sendTouch(view, down, MotionEvent.ACTION_UP, moved))
        assertEquals(before, view.motionTestViewport())
        assertSame(scene, view.scene)

        val fresh = down + 50
        sendTouch(view, fresh, MotionEvent.ACTION_DOWN, moved)
        assertFalse(sendTouch(view, down, MotionEvent.ACTION_MOVE, Point(560f, 450f)))
        sendTouch(view, fresh, MotionEvent.ACTION_MOVE, start)
        sendTouch(view, fresh, MotionEvent.ACTION_UP, start)
        assertNotEquals(before, view.motionTestViewport())
    }

    @Test
    fun detachResetsPinchAndFreshDownCanStartAnotherPinch() = withAttachedEditor { view ->
        val scene = view.scene
        val pointerDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val pointerUp = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val down = SystemClock.uptimeMillis() - 100
        fun pinchStart(time: Long) {
            sendTouch(view, time, MotionEvent.ACTION_DOWN, Point(470f, 380f))
            sendTouch(view, time, pointerDown, Point(470f, 380f), Point(730f, 380f))
            for (spread in listOf(175f, 235f, 300f, 370f, 450f, 510f)) {
                sendTouch(view, time, MotionEvent.ACTION_MOVE, Point(600f - spread, 380f), Point(600f + spread, 380f))
            }
        }
        val initialScale = view.motionTestViewport().first
        pinchStart(down)
        val before = view.motionTestViewport()
        assertTrue(before.first > initialScale)
        reattach(view)
        val left = Point(70f, 380f)
        val right = Point(1130f, 380f)
        assertFalse(sendTouch(view, down, MotionEvent.ACTION_MOVE, left, right))
        assertFalse(sendTouch(view, down, pointerUp, left, right))
        assertFalse(sendTouch(view, down, MotionEvent.ACTION_UP, left))
        assertEquals(before, view.motionTestViewport())
        assertSame(scene, view.scene)

        val fresh = down + 50
        pinchStart(fresh)
        val afterPinch = view.motionTestViewport()
        assertTrue(afterPinch.first > before.first)
        assertTrue(sendTouch(view, fresh, pointerUp, Point(90f, 380f), Point(1110f, 380f),
            flags = MotionEvent.FLAG_CANCELED))
        assertTrue(sendTouch(view, fresh, MotionEvent.ACTION_MOVE, Point(70f, 380f)))
        assertTrue(sendTouch(view, fresh, MotionEvent.ACTION_UP, Point(70f, 380f)))
        assertEquals(afterPinch, view.motionTestViewport())
        assertSame(scene, view.scene)
    }

    @Test
    fun focusLossVisibilityAndCancelUseIdempotentGestureEnd() = withAttachedEditor { view ->
        view.scene = DimensionScene().prepareSingle()
        val diagnostics = EditorDiagnostics().apply { start() }
        view.diagnostics = diagnostics
        val editing = mutableListOf<Boolean>()
        view.onGestureEditing = { editing += it }
        view.onCreateDimension = { error("Interrupted draw was committed") }
        val start = Point(470f, 450f)
        val end = Point(730f, 450f)
        for ((index, interrupt) in listOf<(Long) -> Unit>(
            { view.dispatchWindowFocusChanged(false) },
            { view.dispatchWindowVisibilityChanged(View.INVISIBLE) },
            { time -> sendTouch(view, time, MotionEvent.ACTION_CANCEL, end) },
            { time -> sendTouch(view, time, MotionEvent.ACTION_UP, end, flags = MotionEvent.FLAG_CANCELED) },
        ).withIndex()) {
            val down = SystemClock.uptimeMillis() - 100 + index
            sendTouch(view, down, MotionEvent.ACTION_DOWN, start)
            sendTouch(view, down, MotionEvent.ACTION_MOVE, end)
            interrupt(down)
            assertFalse(sendTouch(view, down, MotionEvent.ACTION_CANCEL, end))
            assertFalse(sendTouch(view, down, MotionEvent.ACTION_UP, end))
        }
        assertEquals(List(4) { listOf(true, false) }.flatten(), editing)
        diagnostics.stop()
        val report = diagnostics.export("editor-qa", null, "component", Build.VERSION.SDK_INT)
        assertEquals(4, report.lineSequence().count { "action DRAWING CANCELED" in it })
    }

    private data class Frame(
        val vsync: Long, val duration: Long, val deadline: Long, val first: Long, val dropped: Int,
        val phases: List<Long>,
    )

    private class FrameCollector(private val phaseMetrics: Boolean) {
        private val frames = mutableListOf<Frame>()
        fun listener(): Window.OnFrameMetricsAvailableListener = Window.OnFrameMetricsAvailableListener { _, data, dropped ->
            val sample = Frame(data.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                data.getMetric(FrameMetrics.TOTAL_DURATION), data.getMetric(FrameMetrics.DEADLINE),
                data.getMetric(FrameMetrics.FIRST_DRAW_FRAME), dropped,
                if (phaseMetrics) listOf(
                    data.getMetric(FrameMetrics.DRAW_DURATION),
                    data.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION),
                    data.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION),
                    data.getMetric(FrameMetrics.GPU_DURATION),
                ) else emptyList(),
            )
            synchronized(frames) { frames.add(sample) }
        }
        fun reset() = synchronized(frames) { frames.clear() }
        fun between(start: Long,end: Long): List<Frame> = synchronized(frames) {
            frames.filter { it.vsync in start..end && it.duration > 0 && it.first == 0L }
        }
    }

    @Test
    fun diagnosticSessionPreservesProbeTransitionsAndConsumesColdStart() = main {
        val context = instrumentation.targetContext
        val name = "editor-diagnostics-qa-" + UUID.randomUUID()
        val source = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val closed = EditorProbeContext(null, 99)
        val synthetic = EditorProbeContext(PhotoId.SYNTHETIC_WORKBENCH, 12)
        val importedId = PhotoId(UUID.randomUUID().toString())
        val photo = EditorProbeContext(importedId, 8)
        try {
            val session = EditorDiagnosticSession()
            assertTrue(source.edit().putBoolean("test_msdf_enabled", true)
                .putBoolean("test_performance_enabled", true).commit())
            session.restorePreferences(source, closed)
            assertEquals(0L, session.testProbeSessionId)
            session.setTestProbeForeground(true, closed)
            assertEquals(0L, session.testProbeSessionId)

            session.updateTestRamEnabled(true, source, closed)
            val closedId = session.testProbeSessionId
            assertTrue(closedId > 0L)
            assertTrue(session.testProbe.export().contains(
                "session=$closedId scope=CLOSED mode=NA performance=false ram=true",
            ))
            assertTrue(session.testProbe.export().contains("count_initial=0"))

            session.resetTextMode(photoOpen = true)
            assertEquals(closedId, session.testProbeSessionId)
            session.refreshTestProbeSession(synthetic)
            val openId = session.testProbeSessionId
            assertTrue(openId > closedId)
            assertFalse(session.testProbe.renderDetailsEnabled(closedId, DimensionTextMode.F))
            assertTrue(session.testProbe.renderDetailsEnabled(openId, DimensionTextMode.F))
            assertTrue(session.testProbe.export().contains("count_initial=12"))
            session.setTestProbeForeground(true, synthetic)
            session.updateTestPerformanceEnabled(true, source, synthetic)
            assertEquals(openId, session.testProbeSessionId)

            session.toggleDiagnostics()
            session.startDiagnostics()
            assertTrue(session.diagnosticsRecording)
            session.chooseDimensionTextMode(DimensionTextMode.B, PhotoId.SYNTHETIC_WORKBENCH, synthetic)
            assertEquals(openId, session.testProbeSessionId)
            assertEquals(DimensionTextMode.F, session.dimensionTextMode)
            val defaultReducedZoom = session.testReducedZoom
            session.updateTestReducedZoom(!defaultReducedZoom, synthetic)
            assertFalse(session.diagnosticsRecording)
            val zoomId = session.testProbeSessionId
            assertTrue(zoomId > openId)
            session.chooseDimensionTextMode(DimensionTextMode.B, PhotoId.SYNTHETIC_WORKBENCH, synthetic)
            assertTrue(session.testProbe.renderDetailsEnabled(session.testProbeSessionId, DimensionTextMode.B))
            session.chooseDimensionTextMode(DimensionTextMode.B, importedId, photo)
            assertEquals(DimensionTextMode.A, session.dimensionTextMode)
            assertTrue(session.testProbe.export().contains("scope=PHOTO mode=A performance=true ram=true"))

            val photoId = session.testProbeSessionId
            session.setTestProbeForeground(false, photo)
            assertEquals(0L, session.testProbeSessionId)
            assertFalse(session.testProbe.renderDetailsEnabled(photoId, DimensionTextMode.A))
            session.resetTextMode(photoOpen = false)
            session.refreshTestProbeSession(closed)
            assertEquals(0L, session.testProbeSessionId)

            assertTrue(session.toggleColdStartDiagnostics(source))
            assertTrue(source.getBoolean(COLD_START_DIAGNOSTICS_KEY, false))
            val restarted = EditorDiagnosticSession()
            restarted.restorePreferences(source, closed)
            assertFalse(source.contains(COLD_START_DIAGNOSTICS_KEY))
            assertFalse(restarted.diagnosticsColdStartArmed)
            assertTrue(restarted.diagnosticsRecording)
            assertTrue(restarted.diagnostics.recording)
            assertTrue(restarted.testPerformanceEnabled)
            assertTrue(restarted.testRamEnabled)
            assertTrue(restarted.testMsdfEnabled)
            assertEquals(defaultReducedZoom, restarted.testReducedZoom)
            assertEquals(0L, restarted.testProbeSessionId)
            restarted.resetDiagnostics()
            assertFalse(restarted.diagnosticsRecording)
            assertFalse(restarted.diagnostics.recording)
        } finally {
            source.edit().clear().commit()
            context.deleteSharedPreferences(name)
        }
    }

    @Test
    fun editorPreferencesRestoreLegacyValuesAndRetainTheOriginalSource() = main {
        val context = instrumentation.targetContext
        val name = "editor-preferences-qa-" + UUID.randomUUID()
        val source = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val other = context.getSharedPreferences("$name-other", Context.MODE_PRIVATE)
        try {
            val defaults = EditorPreferences()
            defaults.restore(other) {}
            assertNull(defaults.photoCamera)
            assertEquals(PhotoQualityPreferences(), defaults.photoQualityPreferences)
            assertEquals(ToolbarLayout.Default, defaults.toolbarLayout)
            assertEquals(EditorStatusBarSettings(), defaults.statusBarSettings)
            assertEquals(DimensionAppearance(), defaults.dimensionAppearance)
            assertFalse(defaults.toolbarExpanded)
            assertFalse(defaults.toolbarExtraExpanded)
            assertFalse(defaults.dimensionsRequireSelection)
            assertFalse(defaults.labelsLocked)
            assertTrue(defaults.cameraPreviewEnabled)
            assertTrue(defaults.toolbarHintsEnabled)

            val customLayout = ToolbarLayout.Default.move(ToolbarIcon.SETTINGS, ToolbarDrop(ToolbarRow.EXTRA))
            assertTrue(source.edit()
                .putString("photo_camera", "phone")
                .putString("photo_camera_quality", "medium")
                .putString("photo_import_quality", "economy")
                .putBoolean("toolbar_expanded", true)
                .putBoolean("toolbar_extra_expanded", true)
                .putString("toolbar_icon_layout", customLayout.toPreference())
                .putBoolean("dimensions_require_selection", true)
                .putBoolean("camera_preview_enabled", false)
                .putBoolean("toolbar_hints_enabled", false)
                .putBoolean("labels_locked", true)
                .putBoolean("status_bar_hide_landscape", false)
                .putBoolean("dimension_label_inline", false)
                .putBoolean("dimension_label_transparent", false)
                .putInt("dimension_geometry_size", 165)
                .putInt("dimension_label_size", 180)
                .putInt("dimension_inline_drag_tolerance_degrees", 20)
                .putString("dimension_geometry_color", "RED")
                .putString("dimension_label_color", "BLUE")
                .commit())

            val owner = EditorPreferences()
            val observedExpansion = derivedStateOf { owner.toolbarExpanded to owner.toolbarExtraExpanded }
            assertEquals(false to false, observedExpansion.value)
            val originalQualities = PhotoQualityPreferences(PhotoQuality.MEDIUM, PhotoQuality.ECONOMY)
            owner.restore(source) {
                assertSame(source, owner.preferences)
                assertEquals(PhotoCamera.PHONE, owner.photoCamera)
                assertEquals(originalQualities, owner.photoQualityPreferences)
                assertFalse(owner.toolbarExpanded)
                assertFalse(source.contains("dimension_appearance_calibration"))
            }
            assertEquals(true to true, observedExpansion.value)
            assertEquals(customLayout, owner.toolbarLayout)
            assertTrue(owner.dimensionsRequireSelection)
            assertTrue(owner.labelsLocked)
            assertFalse(owner.cameraPreviewEnabled)
            assertFalse(owner.toolbarHintsEnabled)
            assertEquals(EditorStatusBarSettings(landscapeOverride = false), owner.statusBarSettings)

            val migrated = DimensionAppearance(
                inline = false, geometryPercent = 150, labelPercent = 150,
                geometryColor = DimensionColor.RED, labelColor = DimensionColor.BLUE,
            )
            assertEquals(migrated, owner.dimensionAppearance)
            assertEquals(1, source.getInt("dimension_appearance_calibration", 0))
            val restored = EditorPreferences()
            restored.restore(source) {}
            assertEquals(migrated, restored.dimensionAppearance)
            assertEquals(customLayout, restored.toolbarLayout)

            owner.restore(other) { fail("Already initialized owner must not restore again") }
            assertSame(source, owner.preferences)
            owner.setDefaultPhotoQuality(forCamera = true, quality = PhotoQuality.FULL)
            assertEquals("full", source.getString("photo_camera_quality", null))
            assertEquals("economy", source.getString("photo_import_quality", null))
            owner.setDefaultPhotoQuality(forCamera = false, quality = PhotoQuality.MEDIUM)
            assertEquals(PhotoQualityPreferences(PhotoQuality.FULL, PhotoQuality.MEDIUM), owner.photoQualityPreferences)
            assertEquals("medium", source.getString("photo_import_quality", null))
            assertFalse(other.contains("photo_camera_quality"))

            owner.setToolbarExpansion(false, false) {
                assertEquals(false to false, observedExpansion.value)
                assertTrue(source.getBoolean("toolbar_expanded", false))
                assertTrue(source.getBoolean("toolbar_extra_expanded", false))
            }
            assertFalse(source.getBoolean("toolbar_expanded", true))
            assertFalse(source.getBoolean("toolbar_extra_expanded", true))
            owner.setToolbarExpansion(false, false) { fail("Unchanged expansion must not notify") }
            owner.setToolbarExtraExpansion(false) { fail("Unchanged extra expansion must not notify") }
            owner.toggleLabelLock {
                assertFalse(owner.labelsLocked)
                assertTrue(source.getBoolean("labels_locked", false))
            }
            assertFalse(source.getBoolean("labels_locked", true))

            // A sentinel distinguishes skipping the write from merely writing the same value again.
            source.edit().putString("toolbar_icon_layout", "sentinel").putString("dimension_label_color", "PINK").apply()
            owner.moveToolbarIcon(ToolbarIcon.SETTINGS, ToolbarDrop(ToolbarRow.EXTRA, ToolbarIcon.SETTINGS))
            owner.updateDimensionAppearance(migrated)
            assertEquals("sentinel", source.getString("toolbar_icon_layout", null))
            assertEquals("PINK", source.getString("dimension_label_color", null))
            owner.resetToolbarLayout()
            assertEquals(ToolbarLayout.Default.toPreference(), source.getString("toolbar_icon_layout", null))

            owner.setStatusBarHidden(portrait = true, hidden = true)
            assertEquals(EditorStatusBarSettings(portraitOverride = true, landscapeOverride = false), owner.statusBarSettings)
            assertTrue(source.getBoolean("status_bar_hide_portrait", false))
            assertFalse(source.contains("show_notes"))
        } finally {
            source.edit().clear().commit()
            other.edit().clear().commit()
            context.deleteSharedPreferences(name)
            context.deleteSharedPreferences("$name-other")
        }
    }

    @Test
    fun preparesLabelsWithStableLayersAndMatchingTypography() = main {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 15f
            textAlign = Paint.Align.CENTER
        }
        val prepared = PreparedDimensionLabels(1f, paint)
        val unmeasured = PhotoDimension(UUID.randomUUID(), PhotoId.SYNTHETIC_WORKBENCH,
            PhotoAnchor(0.2f, 0.3f), PhotoAnchor(0.7f, 0.3f))
        val zero = unmeasured.copy(id = UUID.randomUUID()).withManualLength("0 mm")
        val measured = unmeasured.copy(id = UUID.randomUUID()).withManualLength("850,5 mm")
        val overlay = unmeasured.copy(id = UUID.randomUUID(), note = "測")
        val longNote = "parapet   velmi dlouhá poznámka k fotografii"
        val withNote = measured.copy(note = longNote)
        val committed = listOf(unmeasured, zero, withNote)
        val lineHeight = paint.descent() - paint.ascent()

        prepared.update(committed, emptyList(), 800, true, { false }, { null })
        assertSame(prepared.committed, prepared.rendered)
        assertEquals(prepared.empty(false), prepared.committed.getValue(unmeasured.id))
        val zeroLabel = prepared.committed.getValue(zero.id)
        assertEquals("0 mm", zeroLabel.text)
        assertEquals(dimensionLabelGeometry(1f, paint.measureText("0 mm"), lineHeight, false, false),
            zeroLabel.geometry)
        val fullLabel = prepared.committed.getValue(measured.id)
        assertTrue(fullLabel.text.orEmpty().startsWith("850,5 mm parapet velmi"))
        val committedLabels = prepared.committed

        val atlas = checkNotNull(MsdfDimensionAtlas.load(instrumentation.targetContext.assets))
        val atlasPaint = TextPaint(paint).apply { typeface = atlas.typeface }
        val alternateFont: (String) -> TextPaint? = { text -> atlasPaint.takeIf { atlas.supports(text) } }
        prepared.update(null, listOf(overlay), 800, true, { false }, alternateFont)
        assertSame(committedLabels, prepared.committed)
        assertSame(zeroLabel, prepared.rendered.getValue(zero.id))
        val overlayLabels = prepared.overlay
        val overlayLabel = overlayLabels.getValue(overlay.id)
        assertEquals("測", overlayLabel.text)
        assertFalse(overlayLabel.usesMsdfFont)
        assertNotNull(overlayLabel.geometry.ruler)
        assertNotNull(overlayLabel.geometry.text)

        prepared.update(committed, null, 150, true, { false }, { null })
        val shortened = prepared.committed.getValue(measured.id).text.orEmpty()
        assertTrue(shortened.startsWith("850,5 mm "))
        assertTrue(shortened.endsWith("…"))
        assertTrue(shortened.length < fullLabel.text.orEmpty().length)

        prepared.update(committed, null, 800, false, { it.id == zero.id }, alternateFont)
        assertSame(overlayLabels, prepared.overlay)
        val inlineZero = prepared.committed.getValue(zero.id)
        assertTrue(inlineZero.usesMsdfFont)
        assertEquals("0 mm", inlineZero.text)
        assertEquals(
            dimensionLabelGeometry(1f, atlasPaint.measureText("0 mm"),
                atlasPaint.descent() - atlasPaint.ascent(), false, false).centeredOnLine(),
            inlineZero.geometry,
        )
        val hiddenNote = prepared.committed.getValue(measured.id)
        assertEquals("850,5 mm", hiddenNote.text)
        assertNotNull(hiddenNote.geometry.notebook)
        assertEquals(longNote, withNote.note)

        prepared.clear()
        assertTrue(prepared.committed.isEmpty())
        assertTrue(prepared.overlay.isEmpty())
        assertTrue(prepared.rendered.isEmpty())
        assertSame(overlayLabel, overlayLabels.getValue(overlay.id))
    }

    @Test
    fun msdfActivatesOnHardwareForSupportedSyntheticLabels() {
        val dimension = fixture(PhotoAnchor(.3f, .4f), PhotoAnchor(.7f, .62f), "120.5 mm")
        install(listOf(dimension))
        val color = DimensionColor.PINK
        main { state.updateTestAppearance(dimension.id, state.dimensionAppearance.copy(labelColor = color)) }

        fun capture(mode: DimensionTextMode): Set<Int> {
            main { state.chooseDimensionTextMode(mode) }
            waitFor("renderer frame $mode") {
                editor().dimensionTextMode == mode &&
                    (mode != DimensionTextMode.F || (editor().isHardwareAccelerated && editor().msdfLastFrameHits > 0))
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(350)
            val bounds = bounds()
            val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                val pixels = IntArray(bounds.width * bounds.height)
                image.getPixels(pixels, 0, bounds.width, bounds.left, bounds.top, bounds.width, bounds.height)
                fun close(actual: Int, expected: Int) = kotlin.math.abs(actual - expected) <= 28
                return pixels.indices.filterTo(mutableSetOf()) { index ->
                    val pixel = pixels[index]
                    close(Color.red(pixel), Color.red(color.argb)) &&
                        close(Color.green(pixel), Color.green(color.argb)) &&
                        close(Color.blue(pixel), Color.blue(color.argb))
                }
            } finally { image.recycle() }
        }

        fit()
        val referenceViewport = main { editor().motionTestViewport() }
        val reference = capture(DimensionTextMode.F_REFERENCE)
        val actual = capture(DimensionTextMode.F)
        assertTrue("Reference label foreground missing", reference.size >= 24)
        assertTrue("MSDF label foreground differs from the matched reference",
            actual.intersect(reference).size >= reference.size * .5)
        beginDiagnostics()
        main { editor().invalidate() }
        waitFor("recorded MSDF frame") {
            state.diagnostics.recordedDimensionTextMode == DimensionTextMode.F && editor().msdfLastFrameHits > 0
        }
        val report = endDiagnostics()
        assertTrue(report.lineSequence().any {
            it.startsWith("dimension_text_msdf ") && " fallbacks=0 " in it &&
                Regex(""" hits=[1-9]\d* """).containsMatchIn(it)
        })
        assertEquals(referenceViewport, main { editor().motionTestViewport() })
    }

    private fun pssKb(): Int = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss

    private fun captureLabelParity(output: File, bounds: ViewBounds, pose: String, modeUnderTest: DimensionTextMode) {
        fun capture(mode: DimensionTextMode): IntArray {
            main { state.chooseDimensionTextMode(mode) }
            waitFor("visual sample $mode ready") {
                editor().dimensionTextMode == mode &&
                    (!mode.usesAtlas || (editor().dimensionTextAtlasReady && editor().dimensionTextAtlasLastFrameHits > 0))
            }
            // Let the changed AndroidView frame reach the display before taking the screenshot.
            instrumentation.waitForIdleSync()
            SystemClock.sleep(350)
            val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            val crop = Bitmap.createBitmap(bitmap, bounds.left, bounds.top, bounds.width, bounds.height)
            val pixels = IntArray(bounds.width * bounds.height)
            crop.getPixels(pixels, 0, bounds.width, 0, 0, bounds.width, bounds.height)
            if (mode != DimensionTextMode.C) {
                File(output, "label-parity-$pose-${mode.name}.png").outputStream().use {
                    check(crop.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
            if (crop !== bitmap) crop.recycle()
            bitmap.recycle()
            return pixels
        }

        val noText = capture(DimensionTextMode.C)
        val reference = capture(DimensionTextMode.A)
        val candidate = capture(modeUnderTest)
        var ink = 0L
        var error = 0L
        val shifts = intArrayOf(0, 8, 16)
        for (index in reference.indices) {
            for (shift in shifts) {
                val a = (reference[index] ushr shift) and 255
                val c = (noText[index] ushr shift) and 255
                val h = (candidate[index] ushr shift) and 255
                ink += kotlin.math.abs(a - c)
                error += kotlin.math.abs(a - h)
            }
        }
        check(ink > 0) { "Visual reference has no text ink" }
        val atlasHits = main { editor().dimensionTextAtlasLastFrameHits }
        check(atlasHits > 0) { "Visual candidate did not render atlas labels" }
        File(output, "label-parity.csv").appendText("$pose,$ink,$error,$atlasHits\n")
    }

    /**
     * One deterministic input matrix, 48 measured cases (4 sizes × 2 modes ×
     * 2 gestures × 3 repetitions), alternating A/C order. FrameMetrics is
     * window-level timing, not presentation/GPU time. Raw trace is collected
     * for independent FrameTimeline analysis on the host.
     */
    @Test
    fun referenceMotionMatrix() {
        val arguments = InstrumentationRegistry.getArguments()
        val scope = arguments.getString("craftplanMotionScope")
        val candidate = when (arguments.getString("craftplanMotionCandidate", "C")) {
            "C" -> DimensionTextMode.C
            "G" -> DimensionTextMode.G
            "H" -> DimensionTextMode.H
            "I" -> DimensionTextMode.I
            else -> error("Invalid motion comparator")
        }
        val byGesture = scope == "gestures" && candidate == DimensionTextMode.I
        check(scope == "smoke" || scope == "full" || (scope == "screen" && candidate.usesAtlas) || byGesture) {
            "Explicit motion scope required"
        }
        val additionalOutput = checkNotNull(InstrumentationRegistry.getArguments()
            .getString("additionalTestOutputDir")) { "AGP additional test output directory missing" }
        val output = File(additionalOutput, "craftplan-motion-$scope")
        check(output.mkdirs() || output.isDirectory)
        val cases = File(output,"cases.csv")
        val frames = File(output,"frames.csv")
        val diagnostics = File(output,"diagnostics.txt")
        check(!cases.exists() && !frames.exists() && !diagnostics.exists()) { "Refusing stale benchmark output" }
        val caseHeader = "case_id,count,mode,gesture,repeat,start_ns,end_ns,frames,known_deadlines,misses,dropped_callbacks,pss_kb,width,height,density_dpi,refresh_hz,marker_pid,marker_tid,trace_start_ns,trace_end_ns"
        val frameHeader = "case_id,vsync_ns,duration_ns,deadline_ns,dropped_callbacks"
        cases.writeText(caseHeader + (if (byGesture) ",fit_scale,end_scale,end_left_px,end_top_px" else "") + "\n")
        frames.writeText(frameHeader + (if (byGesture) ",draw_ns,command_issue_ns,swap_ns,gpu_ns" else "") + "\n")
        diagnostics.writeText("")
        val thread = HandlerThread("CraftPlanQaFrameMetrics").apply { start() }
        val collector = FrameCollector(byGesture)
        val listener = collector.listener()
        var listenerInstalled = false
        try {
            main { activity.window.addOnFrameMetricsAvailableListener(listener,Handler(thread.looper)) }
            listenerInstalled = true
            val counts = when (scope) {
                "smoke" -> listOf(20)
                "screen" -> listOf(20, 500)
                "gestures" -> listOf(50, 500)
                else -> listOf(20, 50, 100, 500)
            }
            val repetitions = when (scope) {
                "smoke" -> 1
                "screen", "gestures" -> 2
                else -> 3
            }
            val gestures = if (byGesture) listOf("fitpan", "zoompan", "zoomin", "zoomout") else listOf("pan", "zoom")
            for(count in counts) {
                main { state.generateStressBatch(PhotoId.SYNTHETIC_WORKBENCH,count,varied=true) }
                val expected = SyntheticDimensions.generate(PhotoId.SYNTHETIC_WORKBENCH,count,varied=true)
                waitFor("exact varied batch $count",60_000) {
                    !state.stressBusy && state.scene.dimensions == expected && editor().scene.dimensions == expected
                }
                waitSaved()
                assertEquals(count,expected.map { it.measurement }.distinct().size)
                if ((scope == "screen" && count == 20) ||
                    (scope == "full" && candidate == DimensionTextMode.I && count in listOf(20, 500))
                ) {
                    if (count == 20) {
                        File(output, "label-parity.csv").writeText("pose,reference_ink,candidate_error,atlas_hits\n")
                    }
                    val suffix = if (count == 20) "" else "-$count"
                    fit()
                    captureLabelParity(output, bounds(), "fit$suffix", candidate)
                    pinch(bounds())
                    captureLabelParity(output, bounds(), "zoom$suffix", candidate)
                }
                for(repeat in 1..repetitions) for(gesture in gestures) {
                    val modes = when {
                        scope == "smoke" && candidate == DimensionTextMode.C -> listOf(DimensionTextMode.A)
                        repeat % 2 == 1 -> listOf(DimensionTextMode.A, candidate)
                        else -> listOf(candidate, DimensionTextMode.A)
                    }
                    for(mode in modes) {
                        main {
                            state.chooseDimensionTextMode(mode)
                            state.scene = state.scene.select(null).copy(tool=DimensionTool.SELECT)
                        }
                        waitFor("renderer mode and selection") {
                            editor().dimensionTextMode == mode && editor().scene.selectedId == null &&
                                editor().scene.tool == DimensionTool.SELECT &&
                                (!mode.usesAtlas || editor().dimensionTextAtlasReady)
                        }
                        val b = bounds()
                        val isPan = gesture in listOf("pan", "fitpan", "zoompan")
                        val startMagnified = gesture in listOf("zoompan", "zoomout")
                        fun prepare(): Float {
                            fit()
                            val fitScale = if (byGesture) main { editor().motionTestViewport().first } else 0f
                            if (startMagnified) {
                                pinch(b, steps = 24)
                                instrumentation.waitForIdleSync()
                            }
                            return fitScale
                        }
                        fun motion() {
                            if (isPan) drag(b.point(.28f,.58f),b.point(.54f,.58f),steps=24)
                            else pinch(b,steps=24,outward=gesture != "zoomout")
                        }
                        prepare()
                        motion()
                        val fitScale = prepare()
                        beginDiagnostics()
                        if (candidate == DimensionTextMode.G || candidate.usesAtlas) {
                            main { editor().invalidate() }
                            waitFor("recorded initial renderer viewport") {
                                state.diagnostics.recordedDimensionTextMode == mode
                            }
                        }
                        val id = "CP_QA_"+count+"_"+mode.name+"_"+gesture+"_"+repeat
                        val markerPid = android.os.Process.myPid()
                        val markerTid = android.os.Process.myTid()
                        collector.reset()
                        // FrameMetrics uses nanoTime; Perfetto uses Android BOOTTIME.
                        val started = System.nanoTime()
                        val traceStarted = SystemClock.elapsedRealtimeNanos()
                        Trace.beginSection(id)
                        try { motion() } finally { Trace.endSection() }
                        val traceEnded = SystemClock.elapsedRealtimeNanos()
                        val ended = System.nanoTime()
                        SystemClock.sleep(350)
                        val report = endDiagnostics()
                        assertAction(report, if (isPan) "PAN" else "PINCH")
                        assertTrue(report.contains("dimension_text mode="+mode.name+" count="+count+" "))
                        val endViewport = main {
                            assertEquals(expected, state.scene.dimensions)
                            if (byGesture) editor().motionTestViewport() else null
                        }
                        val viewportColumns = endViewport?.let { listOf(fitScale, it.first, it.second, it.third) }.orEmpty()
                        val samples = collector.between(started,ended)
                        assertTrue("No measured window frames for $id",samples.isNotEmpty())
                        val known = samples.count { it.deadline > 0 }
                        assertTrue("No deadlines for $id",known>0)
                        val misses = samples.count { it.deadline>0 && it.duration>=it.deadline }
                        val display = main {
                            val v=editor()
                            v.resources.displayMetrics.densityDpi to checkNotNull(v.display).refreshRate
                        }
                        cases.appendText((listOf(id,count,mode.name,gesture,repeat,started,ended,samples.size,known,misses,
                            samples.sumOf{it.dropped},pssKb(),b.width,b.height,display.first,display.second,
                            markerPid,markerTid,traceStarted,traceEnded) + viewportColumns).joinToString(",")+"\n")
                        frames.appendText(samples.joinToString("") {
                            (listOf(id,it.vsync,it.duration,it.deadline,it.dropped) + it.phases).joinToString(",")+"\n"
                        })
                        diagnostics.appendText("\n===== $id =====\n$report\n")
                    }
                }
            }
        } finally {
            main { state.stopDiagnostics() }
            if(listenerInstalled) main { activity.window.removeOnFrameMetricsAvailableListener(listener) }
            thread.quitSafely()
        }
    }
}
