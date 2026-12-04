package cz.craftplan.app

import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.Window
import android.view.WindowInsets as AndroidWindowInsets
import android.view.WindowInsetsController
import android.view.ViewTreeObserver
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.foundation.layout.union
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import kotlin.math.roundToInt
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.UUID

/**
 * The activity and each editor dialog own their own window policy. Closing a
 * dialog must not request visible bars over the still-active photo editor.
 */
@Composable
private fun EditorStatusBarEffect(
    window: Window?,
    active: Boolean,
    hidden: Boolean,
    restoreOnDispose: Boolean = true,
) {
    DisposableEffect(window, active, hidden, restoreOnDispose) {
        if (!active || window == null) {
            onDispose { }
        } else {
            val decor = window.decorView
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            var previousAppearance: Int? = null
            var previousBehavior: Int? = null
            fun applyPolicy() {
                // A dialog can compose before its decor is attached.
                val controller = window.insetsController ?: return
                if (previousAppearance == null) {
                    previousAppearance = controller.systemBarsAppearance and mask
                    previousBehavior = controller.systemBarsBehavior
                }
                controller.setSystemBarsAppearance(0, mask)
                controller.systemBarsBehavior = if (hidden) {
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                } else {
                    WindowInsetsController.BEHAVIOR_DEFAULT
                }
                if (hidden) controller.hide(AndroidWindowInsets.Type.statusBars())
                else controller.show(AndroidWindowInsets.Type.statusBars())
            }
            val observer = decor.viewTreeObserver
            val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                if (focused) applyPolicy()
            }
            observer.addOnWindowFocusChangeListener(listener)
            applyPolicy()
            onDispose {
                if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
                else decor.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
                if (restoreOnDispose) {
                    window.insetsController?.let { controller ->
                        controller.show(AndroidWindowInsets.Type.statusBars())
                        previousBehavior?.let { controller.systemBarsBehavior = it }
                        previousAppearance?.let { controller.setSystemBarsAppearance(it, mask) }
                    }
                }
            }
        }
    }
}

/** Configure the dialog's own window, never the activity or IME window. */
@Suppress("DEPRECATION")
@Composable
internal fun EditorDialogStatusBarEffect(hidden: Boolean) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    DisposableEffect(window) {
        // Android 13/14 still use this window color; newer edge-to-edge windows
        // are transparent by platform policy.
        window?.statusBarColor = android.graphics.Color.TRANSPARENT
        onDispose { }
    }
    EditorStatusBarEffect(window, active = true, hidden = hidden, restoreOnDispose = false)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CraftPlan(
    editorState: PhotoEditorState, window: Window, onCapture: () -> Unit,
    onBuiltInCapture: () -> Unit, onCameraSeries: (PhotoCamera) -> Unit, onStopCameraWait: () -> Unit,
) {
    val photo = editorState.photo
    val photoOpen = photo != null
    var productPanelOpen by rememberSaveable { mutableStateOf(false) }
    val productEditorVisible = photoOpen && editorState.scene.photoId != PhotoId.SYNTHETIC_WORKBENCH
    val productFrameSampler = rememberProductFrameJankSampler(
        editorState, window, productEditorVisible && editorState.productDiagnosticsRecording,
    )
    LaunchedEffect(editorState, productEditorVisible) {
        editorState.setProductDiagnosticsEditorVisible(productEditorVisible)
        if (!productEditorVisible) productPanelOpen = false
    }
    LaunchedEffect(photoOpen) { if (!photoOpen) editorState.refreshImports() }
    var confirmLeave by remember { mutableStateOf(false) }
    if (BuildConfig.ENABLE_STRESS_TOOLS) {
        DiagnosticsRecordingEffects(editorState, window)
        EditorPerformanceProbeEffects(editorState, window)
    }
    PrepareDimensionDialog(editorState.diagnostics.takeIf { BuildConfig.ENABLE_STRESS_TOOLS && editorState.diagnosticsRecording })
    BackHandler(enabled = photoOpen && editorState.valueDraft == null) {
        if (editorState.hasUnsavedChanges) confirmLeave = true else editorState.closePhoto()
    }
    LaunchedEffect(editorState.saveStatus) {
        if (!editorState.hasUnsavedChanges) confirmLeave = false
    }
    if (confirmLeave && editorState.hasUnsavedChanges) {
        val writing = editorState.saveStatus == DocumentSaveStatus.SAVING
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text(stringResource(R.string.document_leave_title)) },
            text = { Text(stringResource(if (writing) R.string.document_leave_wait else R.string.document_leave_warning)) },
            confirmButton = {
                TextButton(onClick = { confirmLeave = false }) { Text(stringResource(R.string.document_stay)) }
            },
            dismissButton = if (!writing) {
                {
                    TextButton(onClick = {
                        confirmLeave = false
                        editorState.closePhoto()
                    }) { Text(stringResource(R.string.document_leave)) }
                }
            } else null,
        )
    }
    val configuration = LocalConfiguration.current
    val portrait = configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
    val hideStatusBar = editorState.statusBarSettings.hidden(portrait)
    EditorStatusBarEffect(window, photoOpen, hideStatusBar)
    CaptionContrast(window, editorOpen = photoOpen)

    // The entire editor toolbar can sit behind the transparent gesture navigation bar.
    // Draw the photo beneath the status bar. Reserve stable horizontal insets,
    // desktop caption controls and the existing bottom navigation/IME space.
    val contentInsets = if (photoOpen) {
        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
            .union(WindowInsets.statusBarsIgnoringVisibility.only(WindowInsetsSides.Horizontal))
            .union(WindowInsets.captionBar.only(WindowInsetsSides.Top))
            .union(WindowInsets.navigationBars.only(WindowInsetsSides.Top))
            .union(WindowInsets.tappableElement.only(WindowInsetsSides.Bottom))
            .union(WindowInsets.displayCutout.only(WindowInsetsSides.Bottom))
            .union(WindowInsets.ime.only(WindowInsetsSides.Bottom))
    } else {
        WindowInsets.safeDrawing
    }
    Box {
        Scaffold(contentWindowInsets = contentInsets) { insets ->
            val screen = Modifier.fillMaxSize().padding(insets)
            if (photo != null) {
                val direction = LocalLayoutDirection.current
                val density = LocalDensity.current
                val statusTop = WindowInsets.statusBarsIgnoringVisibility.getTop(density)
                val cutoutTop = WindowInsets.displayCutout.getTop(density)
                val contentTop = with(density) { insets.calculateTopPadding().roundToPx() }
                val safeOverlayTop = editorOverlayTop(statusTop, cutoutTop, contentTop)
                val statusScrimHeight = if (!hideStatusBar) {
                    (statusTop - contentTop).coerceAtLeast(0)
                } else 0
                val repeatHintOffset = toolbarHintCenterOffset(
                    insets.calculateLeftPadding(direction), insets.calculateRightPadding(direction),
                )
                SamplePhoto(
                    modifier = screen,
                    safeOverlayTopPx = safeOverlayTop,
                    statusScrimHeightPx = statusScrimHeight,
                    photo = photo,
                    media = checkNotNull(editorState.currentPhoto),
                    editable = editorState.saveStatus != DocumentSaveStatus.RECOVERED,
                    scene = editorState.scene,
                    onCreateDimension = { editorState.applyDimensionChange(editorState.scene.create(it)) },
                    onChangeDimension = { old, new -> editorState.applyDimensionChange(editorState.scene.edit(old, new)) },
                    onSelectDimension = { editorState.scene = editorState.scene.select(it) },
                    onEditValue = editorState::openValue,
                    onGestureEditing = editorState::editGesture,
                    showNotes = editorState.showNotes,
                    labelsLocked = editorState.labelsLocked,
                    dimensionsRequireSelection = editorState.dimensionsRequireSelection,
                    appearance = editorState.dimensionAppearance,
                    testAppearances = editorState.dimensionTestAppearances,
                    automaticSizeFactor = automaticDimensionSizeFactor(configuration.smallestScreenWidthDp),
                    fitRequest = editorState.fitRequest,
                    diagnostics = editorState.diagnostics.takeIf {
                        BuildConfig.ENABLE_STRESS_TOOLS && editorState.scene.photoId == PhotoId.SYNTHETIC_WORKBENCH
                    },
                    productFrameSampler = productFrameSampler,
                    onDrawCounts = diagnosticDrawCounts(editorState),
                    overlays = {
                        if (BuildConfig.ENABLE_STRESS_TOOLS && editorState.scene.photoId == PhotoId.SYNTHETIC_WORKBENCH) {
                            DiagnosticsOverlay(editorState)
                        }
                    },
                    storageStatus = {
                        DocumentStatus(editorState.saveStatus, editorState.storageDiagnostic, editorState::retrySave,
                            recoveredFromMedia = editorState.recoveredFromMedia)
                    },
                    toolbarState = editorState,
                    toolbar = { modifier, onFixedToolbarTop, onGripRegion, statusDock ->
                        EditorToolbar(
                            editorState, repeatHintOffset,
                            modifier,
                            onFixedToolbarTop = onFixedToolbarTop,
                            onGripRegion = onGripRegion,
                            statusDock = statusDock,
                        )
                    },
                )
                editorState.valueDraft?.let { draft ->
                    DimensionValueDialog(
                        draft = draft,
                        ink = editorState.inkController,
                        onChange = { update -> editorState.valueDraft = editorState.valueDraft?.let(update) },
                        onConfirm = editorState::confirmValue,
                        onCancel = {
                            editorState.diagnostics.action(DiagnosticAction.CANCEL_VALUE, DiagnosticResult.CANCELED)
                            editorState.valueDraft = null
                        },
                        showNotes = editorState.showNotes,
                        onToggleNotes = editorState::toggleNotes,
                        hideStatusBarPortrait = editorState.statusBarSettings.hidden(true),
                        hideStatusBarLandscape = editorState.statusBarSettings.hidden(false),
                        onStatusBarHidden = editorState::setStatusBarHidden,
                        appearance = editorState.dimensionAppearance,
                        onAppearanceChange = editorState::updateDimensionAppearance,
                        testAppearance = editorState.dimensionTestAppearances.values[draft.targetId]
                            .takeIf { editorState.dimensionTestAppearances.photoId == editorState.scene.photoId },
                        onTestAppearanceChange = { editorState.updateTestAppearance(draft.targetId, it) },
                        diagnostics = editorState.diagnostics.takeIf { BuildConfig.ENABLE_STRESS_TOOLS && editorState.diagnosticsRecording },
                    )
                }
            } else {
                var homeSettingsOpen by rememberSaveable { mutableStateOf(false) }
                var toolsExpanded by rememberSaveable { mutableStateOf(false) }
                if (homeSettingsOpen) EditorSettingsDialog(editorState) { homeSettingsOpen = false }
                var homeLayoutRecorded by remember(editorState.diagnosticsRecording) { mutableStateOf(false) }
                Column(
                    modifier = screen.onGloballyPositioned {
                        if (editorState.diagnosticsRecording && !homeLayoutRecorded) {
                            homeLayoutRecorded = true
                            editorState.diagnostics.photoListStage(PhotoListDiagnosticStage.HOME_LAYOUT)
                        }
                    }.verticalScroll(rememberScrollState()).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.Top),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.app_name), Modifier.weight(1f),
                            style = MaterialTheme.typography.headlineLarge)
                        IconButton(onClick = { homeSettingsOpen = true },
                            enabled = !editorState.importBusy && editorState.captureInFlight == null) {
                            Icon(painterResource(R.drawable.ic_toolbar_settings),
                                stringResource(R.string.editor_settings))
                        }
                    }
                    if (BuildConfig.ENABLE_STRESS_TOOLS) DiagnosticsOverlay(editorState)
                    PhotoImportControls(editorState, onCapture, onBuiltInCapture, onCameraSeries, onStopCameraWait)
                    TextButton(onClick = { toolsExpanded = !toolsExpanded }) {
                        Text(stringResource(if (toolsExpanded) R.string.home_tools_close else R.string.home_tools_open))
                    }
                    if (toolsExpanded) {
                        Button(onClick = { editorState.openPhoto() },
                            enabled = !editorState.openingPhoto && !editorState.importBusy) {
                            Text(stringResource(if (editorState.openingPhoto) R.string.document_opening else R.string.open_sample))
                        }
                        if (BuildConfig.ENABLE_STRESS_TOOLS) HomeDiagnosticMenu(editorState)
                    }
                    editorState.storageDiagnostic?.let { code ->
                        Text(stringResource(R.string.document_open_failed))
                        Text(stringResource(R.string.document_storage_diagnostic, code))
                    }
                    val number = BuildConfig.M1_BUILD_NUMBER
                    Text(
                        if (number > 0) stringResource(R.string.installed_version, BuildConfig.VERSION_NAME, number)
                        else stringResource(R.string.installed_local_version, BuildConfig.VERSION_NAME),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        ProductEditorDiagnosticFlag(
            visible = productEditorVisible && editorState.productDiagnosticsRecording,
            onClick = { productPanelOpen = true },
            modifier = Modifier.matchParentSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(8.dp),
        )
    }
    if (productEditorVisible && productPanelOpen) {
        ProductDiagnosticHistoryDialog(editorState) { productPanelOpen = false }
    }
}

@Composable
private fun DocumentStatus(
    status: DocumentSaveStatus, diagnostic: String?, retry: () -> Unit, recoveredFromMedia: Boolean,
) {
    val label = when (status) {
        DocumentSaveStatus.SAVING -> R.string.document_saving
        DocumentSaveStatus.SAVED -> R.string.document_saved
        DocumentSaveStatus.EDITING -> R.string.document_editing
        DocumentSaveStatus.FAILED -> R.string.document_save_failed
        DocumentSaveStatus.UNCERTAIN -> R.string.document_save_uncertain
        DocumentSaveStatus.CONFLICT -> R.string.document_save_conflict
        DocumentSaveStatus.RECOVERED -> if (recoveredFromMedia) {
            R.string.document_recovered_media
        } else R.string.document_recovered
    }
    Column(Modifier.background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.small)) {
        Text(stringResource(label), Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium)
        if (status == DocumentSaveStatus.FAILED || status == DocumentSaveStatus.UNCERTAIN ||
            status == DocumentSaveStatus.CONFLICT
        ) {
            diagnostic?.let { code ->
                Text(stringResource(R.string.document_storage_diagnostic, code),
                    Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = retry) { Text(stringResource(R.string.document_retry)) }
        }
    }
}

@Composable
private fun SamplePhoto(
    modifier: Modifier,
    safeOverlayTopPx: Int,
    statusScrimHeightPx: Int,
    photo: Bitmap,
    media: StoredPhoto,
    editable: Boolean,
    scene: DimensionScene,
    onCreateDimension: (PhotoDimension) -> Boolean,
    onChangeDimension: (PhotoDimension, PhotoDimension) -> Boolean,
    onSelectDimension: (UUID?) -> Unit,
    onEditValue: (PhotoDimension) -> Unit,
    onGestureEditing: (Boolean) -> Unit,
    showNotes: Boolean,
    labelsLocked: Boolean,
    dimensionsRequireSelection: Boolean,
    appearance: DimensionAppearance,
    testAppearances: DimensionTestAppearances,
    automaticSizeFactor: Float,
    fitRequest: Int,
    diagnostics: EditorDiagnostics?,
    productFrameSampler: ProductFrameJankSampler?,
    onDrawCounts: (Int, Int) -> Unit,
    overlays: @Composable () -> Unit,
    storageStatus: @Composable () -> Unit,
    toolbarState: PhotoEditorState,
    toolbar: @Composable (
        Modifier, (Float) -> Unit, (ToolbarGripRegion) -> Unit, @Composable () -> Unit,
    ) -> Unit,
) {
    var editorOrigin by remember { mutableStateOf<Offset?>(null) }
    var editorView by remember { mutableStateOf<PhotoEditorView?>(null) }
    var gripRegion by remember { mutableStateOf<ToolbarGripRegion?>(null) }
    var fixedToolbarTop by remember { mutableStateOf<Float?>(null) }
    val fixedToolbarTopPx = editorOrigin?.let { origin -> fixedToolbarTop?.let { (it - origin.y).roundToInt() } }
    // The full-size editor and toolbar share this content Box's local coordinates.
    Box(modifier = modifier.toolbarGrip(
        toolbarState, { gripRegion }, { editorOrigin },
        { x, y, input -> editorView?.hasToolbarGesturePriority(x, y, input) ?: true },
    )) {
        AndroidView(
            factory = { context ->
                PhotoEditorView(context, photo, media).apply {
                    editorView = this
                    this.diagnostics = diagnostics
                    this.safeOverlayTopPx = safeOverlayTopPx
                    this.dimensionTextMode = toolbarState.dimensionTextMode
                    this.scene = scene
                }
            },
            modifier = Modifier.fillMaxSize().onGloballyPositioned { coordinates ->
                editorOrigin = coordinates.positionInRoot()
            },
            onRelease = { view ->
                if (editorView === view) editorView = null
                view.productFrameSampler = null
                view.releaseEditor()
            },
            update = { view ->
                view.safeOverlayTopPx = safeOverlayTopPx
                view.fixedToolbarTopPx = fixedToolbarTopPx
                view.onCreateDimension = onCreateDimension
                view.onChangeDimension = onChangeDimension
                view.onSelectDimension = onSelectDimension
                view.onEditValue = onEditValue
                view.onGestureEditing = onGestureEditing
                view.editable = editable
                view.productFrameSampler = productFrameSampler
                configureEditorProbe(view, toolbarState)
                view.updateZoomLimit(toolbarState.editorZoomLimit)
                view.msdfTextRange = toolbarState.msdfTextRange
                view.dimensionTextMode = toolbarState.dimensionTextMode
                view.onDrawCounts = onDrawCounts
                view.showNotes = showNotes
                view.labelsLocked = labelsLocked
                view.dimensionsRequireSelection = dimensionsRequireSelection
                view.appearance = appearance
                view.testAppearances = testAppearances
                view.automaticSizeFactor = automaticSizeFactor
                view.scene = scene
                configureEditorTestOverlay(view, toolbarState)
                view.fitRequest = fitRequest
            },
        )
        // A translucent contrast layer only behind visible system icons. No hit target.
        val density = LocalDensity.current
        if (statusScrimHeightPx > 0) {
            Box(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                .height(with(density) { statusScrimHeightPx.toDp() })
                .background(Color.Black.copy(alpha = 0.55f)))
        }
        val statusDock: @Composable () -> Unit = {
            Column(
                Modifier.padding(start = 4.dp, end = 8.dp, bottom = 4.dp),
                horizontalAlignment = Alignment.End,
            ) {
                storageStatus()
                EditorTestOverlayStatus(toolbarState)
                SavedPhotoTestInfo(media)
            }
        }
        // Keep the entire status block out of both top magnifier corners.
        // Recovered documents have no editing toolbar, but still need their warning.
        if (editable) {
            toolbar(Modifier.align(Alignment.BottomStart), { fixedToolbarTop = it }, { gripRegion = it }, statusDock)
        } else {
            Box(Modifier.align(Alignment.BottomEnd)) { statusDock() }
        }
        Box(Modifier.align(Alignment.TopEnd)
            .padding(top = with(density) { safeOverlayTopPx.toDp() })) { overlays() }
    }
}
