package cz.craftplan.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.launch

@Composable
internal fun OrganizationHome(
    state: PhotoEditorState, screen: Modifier,
    onCapture: () -> Unit, onBuiltInCapture: () -> Unit, onCameraSeries: (PhotoCamera) -> Unit,
    onStopCameraWait: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(state) { state.refreshOrganization() }
    val nodes = state.organizationNodes
    val current = nodes?.firstOrNull { it.id == state.organizationNodeId }
    val navigating = state.browsingCustomers
    val root = !navigating
    val canNavigate = !state.portableBackup.busy && !state.organizationBusy && !state.importBusy && !state.openingPhoto &&
        state.captureInFlight == null && state.cameraPreviewId == null && state.importCandidate == null &&
        state.cameraSeriesType == null
    LaunchedEffect(state, canNavigate, state.organizationCopyChecked) {
        if (canNavigate && !state.organizationCopyChecked) state.refreshOrganizationCopies()
    }
    val locationReady = state.organizationNodeId == null || current != null
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()
    var addPanel by rememberSaveable { mutableStateOf(false) }
    var galleryMenu by rememberSaveable { mutableStateOf(false) }
    val viewMode = state.organizationViewMode
    var gallery by rememberSaveable { mutableStateOf<GallerySource?>(null) }
    var tools by rememberSaveable { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var backupSettings by rememberSaveable { mutableStateOf(false) }
    var photoSettings by rememberSaveable { mutableStateOf<PhotoSettingsEntry?>(null) }
    var selectCustomer by rememberSaveable { mutableStateOf(false) }
    var customerSearch by rememberSaveable(selectCustomer) { mutableStateOf("") }
    var formKind by rememberSaveable { mutableStateOf<OrganizationKind?>(null) }
    var formParent by rememberSaveable { mutableStateOf<String?>(null) }
    var formId by rememberSaveable { mutableStateOf<String?>(null) }
    var createForTransfer by rememberSaveable { mutableStateOf(false) }
    var customerForNewJob by rememberSaveable { mutableStateOf(false) }
    var customerDraft by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var trashDialog by rememberSaveable { mutableStateOf(false) }
    var trashConfirm by remember(gallery, navigating, state.organizationNodeId) { mutableStateOf(false) }


    val photoScope = when {
        gallery == GallerySource.ALL -> OrganizationPhotoScope.All
        gallery == GallerySource.RECOVERED -> OrganizationPhotoScope.Recovered
        gallery == GallerySource.DRAFTS -> OrganizationPhotoScope.At(null)
        navigating && current == null -> OrganizationPhotoScope.None
        else -> OrganizationPhotoScope.At(current?.id)
    }
    val photos = state.importedPhotos
    val hasRecovered = remember(photos.trashEntries) { photos.trashEntries.any { it.restoredToRecovery } }
    val homeJobs = remember(nodes, photos) { projectHomeJobs(nodes.orEmpty(), photos) }
    val trashCanMutate = state.photoListStatus == PhotoListStatus.READY && state.organizationCopyReady &&
        state.organizationCopyWork?.let { it.receipt != null } != false

    // Changing layout, opening a menu or tapping a checkbox must not rescan the gallery.
    val projection = remember(photos, photoScope) { photos.projectOrganizationPhotos(photoScope) }
    val candidates = projection.visible
    val eligible = projection.eligible
    var selectedIds by remember(gallery, navigating, state.organizationNodeId) { mutableStateOf(emptySet<PhotoId>()) }
    val selected = remember(selectedIds, projection) { projection.retainSelection(selectedIds) }
    LaunchedEffect(projection) {
        // If a refresh makes an item ineligible, it must not silently get
        // selected again later when the underlying issue is resolved.
        selectedIds = projection.retainSelection(selectedIds)
    }
    LaunchedEffect(state) { state.watchTreeTrashChanges() }
    val children = if (!navigating || (gallery != null && gallery != GallerySource.JOBS)) emptyList()
        else if (!locationReady) emptyList() else nodes.orEmpty().filter { it.parentId == current?.id }
    val selectableBranches = if (state.treeTrashEnabled) children.filter {
        it.kind == OrganizationKind.JOB || it.kind == OrganizationKind.FOLDER
    } else emptyList()
    var branchIds by remember(gallery, navigating, state.organizationNodeId) { mutableStateOf(emptySet<String>()) }
    var branchProposal by remember(gallery, navigating, state.organizationNodeId) {
        mutableStateOf<List<OrganizationNode>?>(null)
    }
    val selectedBranches = selectableBranches.filter { it.id in branchIds }
    val inBranchSelection = selectedBranches.isNotEmpty()
    val inSelection = selected.isNotEmpty() || inBranchSelection
    LaunchedEffect(selectableBranches) {
        branchIds = branchIds.intersect(selectableBranches.mapTo(hashSetOf()) { it.id })
        if (branchProposal?.all { it in selectableBranches } == false) branchProposal = null
    }
    fun toggleBranch(id: String) {
        branchIds = if (id in branchIds) branchIds - id else branchIds + id
    }
    var moveDialog by remember(gallery, navigating, state.organizationNodeId) { mutableStateOf(false) }
    var moveFailed by remember(gallery, navigating, state.organizationNodeId) { mutableStateOf(false) }
    var copyDialog by remember(gallery, navigating, state.organizationNodeId) { mutableStateOf(false) }
    var copyFailed by remember(gallery, navigating, state.organizationNodeId) { mutableStateOf(false) }
    var copyStatusDialog by rememberSaveable { mutableStateOf(false) }
    val copyWork = state.organizationCopyWork
    var previewId by remember(gallery, navigating, state.organizationNodeId) { mutableStateOf<PhotoId?>(null) }
    previewId?.takeIf { it in eligible && canNavigate }?.let { id ->
        key(id) {
            OrganizationReadOnlyPreview(state, id, onDismiss = { previewId = null })
        }
    }
    LaunchedEffect(previewId, eligible, canNavigate) {
        if (previewId?.let { it !in eligible || !canNavigate } == true) previewId = null
    }

    LaunchedEffect(copyWork) {
        if (copyWork == null) copyStatusDialog = false
    }

    LaunchedEffect(inSelection) {
        if (!inSelection) {
            moveDialog = false
            moveFailed = false
            copyDialog = false
            copyFailed = false
            trashConfirm = false
        }
    }

    fun toggle(photo: PhotoId) {
        selectedIds = toggleVisiblePhotoSelection(selected, photo, eligible)
        moveFailed = false
    }

    fun create(kind: OrganizationKind, parentId: String?) {
        formParent = parentId
        formId = UUID.randomUUID().toString()
        formKind = kind
    }
    fun createTransferCustomer() {
        createForTransfer = true
        create(OrganizationKind.CUSTOMER, null)
    }

    if (moveDialog && inSelection && !createForTransfer) {
        OrganizationMoveDialog(nodes, selected.size, state.organizationBusy, moveFailed,
            loadFailed = state.organizationFailed, onRetryLoad = state::refreshOrganization,
            onCreateDestination = ::createTransferCustomer,
            onDismiss = { if (!state.organizationBusy) { moveDialog = false; moveFailed = false } },
            onMove = { destination ->
                state.moveOrganizationPhotos(selected, destination) { succeeded ->
                    if (succeeded) { moveDialog = false; selectedIds = emptySet() }
                    moveFailed = !succeeded
                }
            },
        )
    }

    if (copyDialog && inSelection && !createForTransfer) {
        OrganizationMoveDialog(nodes, selected.size, state.organizationBusy, copyFailed,
            loadFailed = state.organizationFailed, onRetryLoad = state::refreshOrganization,
            onCreateDestination = ::createTransferCustomer,
            onDismiss = { if (!state.organizationBusy) { copyDialog = false; copyFailed = false } },
            onMove = { destination ->
                state.copyOrganizationPhotos(selected, destination) {
                    if (state.organizationCopyWork != null) {
                        copyDialog = false
                        copyStatusDialog = true
                        selectedIds = emptySet()
                    } else {
                        copyFailed = true
                    }
                }
            },
            copy = true,
            canConfirm = state.organizationCopyReady && state.photoListStatus == PhotoListStatus.READY,
        )
    }

    if (copyStatusDialog && copyWork != null) {
        key(copyWork.intent.operationId) {
            OrganizationCopyStatusDialog(copyWork, nodes.orEmpty(), state.organizationBusy,
                state.organizationCopyReady, state.organizationCopyActionFailed,
                onClose = { copyStatusDialog = false },
                onRefresh = state::refreshOrganizationCopies,
                onRetry = { state.retryOrganizationCopy(copyWork.intent.operationId) },
                onCancel = { state.cancelOrganizationCopy(copyWork.intent.operationId) },
                onAcknowledge = { state.acknowledgeOrganizationCopy(copyWork.intent.operationId) },
            )
        }
    }

    if (trashConfirm && inSelection) {
        AlertDialog(
            onDismissRequest = { if (!state.organizationBusy) trashConfirm = false },
            title = { Text(stringResource(R.string.organization_trash_move)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.organization_trash_confirm, selected.size))
                    if (state.organizationTrashBlockedByEditor) {
                        Text(stringResource(R.string.organization_trash_close_editor))
                    } else if (state.organizationTrashFailed) Text(stringResource(R.string.organization_trash_failed))
                }
            },
            confirmButton = {
                Button(onClick = {
                    state.trashOrganizationPhotos(selected) { ok ->
                        if (ok) { trashConfirm = false; selectedIds = emptySet() }
                    }
                }, enabled = canNavigate && trashCanMutate) {
                    Text(stringResource(R.string.organization_trash_move))
                }
            },
            dismissButton = {
                TextButton(onClick = { trashConfirm = false }, enabled = !state.organizationBusy) {
                    Text(stringResource(R.string.cancel_value))
                }
            },
        )
    }

    branchProposal?.let { proposed ->
        AlertDialog(
            onDismissRequest = { if (!state.organizationBusy) branchProposal = null },
            title = { Text(stringResource(R.string.organization_trash_move)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.organization_trash_confirm_branches, proposed.size))
                    if (state.organizationTrashBlockedByEditor) {
                        Text(stringResource(R.string.organization_trash_close_editor))
                    } else if (state.organizationTrashFailed) Text(stringResource(R.string.organization_trash_failed))
                }
            },
            confirmButton = {
                Button(onClick = {
                    state.trashOrganizationBranches(proposed) { ok ->
                        if (ok) { branchProposal = null; branchIds = emptySet() }
                    }
                }, enabled = canNavigate && trashCanMutate && proposed.all { it in selectableBranches }) {
                    Text(stringResource(R.string.organization_trash_move))
                }
            },
            dismissButton = {
                TextButton(onClick = { branchProposal = null }, enabled = !state.organizationBusy) {
                    Text(stringResource(R.string.cancel_value))
                }
            },
        )
    }

    if (trashDialog) {
        LaunchedEffect(state) { state.refreshFixtureTrashPurgePending() }
        OrganizationTrashDialog(photos,
            if (state.treeTrashEnabled) state.organizationTrashThumbnails else state.organizationThumbnails,
            busy = !canNavigate || state.photoListStatus == PhotoListStatus.LOADING,
            mayRestore = trashCanMutate,
            failed = state.organizationTrashFailed,
            blockedByEditor = state.organizationTrashBlockedByEditor,
            restoredToRecovery = state.organizationTrashRestoredToRecovery,
            onRestore = state::restoreOrganizationPhotos,
            treeItems = state.treeTrashItems,
            onRestoreTree = state::restoreOrganizationBranch,
            onPurgePreview = if (state.fixtureTrashToolsEnabled) state::previewOrganizationTrashPurge else null,
            onPurgeConfirm = if (state.canConfirmFixtureTrashPurge) state::confirmFixtureTrashPurge else null,
            purgeOutcome = state.organizationTrashPurgeOutcome,
            purgeProgress = state.organizationTrashPurgeProgress,
            onPurgeResume = if (state.canConfirmFixtureTrashPurge && state.organizationTrashHasPendingPurge)
                state::finishFixtureTrashPurge else null,
            onClose = { trashDialog = false; state.clearOrganizationTrashMessage() },
        )
    }

    fun openGallerySource(source: GallerySource) {
        if (source == gallery) return
        if (source == GallerySource.JOBS) state.showCustomers()
        else if (gallery == GallerySource.JOBS) state.restoreOrganizationLocation(false, null)
        gallery = source
        galleryMenu = false
    }

    fun back() {
        when {
            gallery == GallerySource.JOBS && state.organizationNodeId != null -> state.backFromOrganization()
            gallery != null -> {
                if (gallery == GallerySource.JOBS) state.restoreOrganizationLocation(false, null)
                gallery = null
                galleryMenu = false
            }
            else -> state.backFromOrganization()
        }
    }

    BackHandler(enabled = (navigating || gallery != null || inSelection) && canNavigate) {
        if (inBranchSelection) branchIds = emptySet()
        else if (inSelection) selectedIds = emptySet() else back()
    }
    val backupAvailable = BuildConfig.ENABLE_STRESS_TOOLS || context.portableBackupTransferEnabled() ||
        context.internalM2RecoveryEnabled()
    if (settings) EditorSettingsDialog(
        state, onOpenBackup = if (backupAvailable) {
            { settings = false; backupSettings = true }
        } else null,
        backupLabel = state.portableBackup.settingsLabel,
        onOpenPhotoSettings = { settings = false; photoSettings = PhotoSettingsEntry.SETTINGS },
        onDismiss = { settings = false },
    )
    if (backupSettings && backupAvailable) {
        PortableBackupDialog(state.portableBackup) { backupSettings = false; settings = true }
    }
    photoSettings?.let { entry ->
        OrganizationPhotoSettings(state) {
            photoSettings = null
            settings = entry == PhotoSettingsEntry.SETTINGS
            if (entry == PhotoSettingsEntry.ADD) addPanel = true
            if (entry == PhotoSettingsEntry.DRAWER) drawerScope.launch { drawer.open() }
        }
    }
    if (selectCustomer) {
        fun dismissCustomerPicker() {
            selectCustomer = false
            createForTransfer = false
        }
        AlertDialog(
            onDismissRequest = ::dismissCustomerPicker,
            title = { Text(stringResource(R.string.organization_choose_customer)) },
            text = {
                val customers = remember(nodes, customerSearch) { filterOrganizationCustomers(nodes.orEmpty(), customerSearch) }
                val counts = remember(nodes) {
                    nodes.orEmpty().filter { it.kind == OrganizationKind.JOB }.groupingBy { it.parentId }.eachCount()
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(customerSearch, { if (it.length <= 200) customerSearch = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.organization_customer_search)) })
                    if (customers.isEmpty()) Text(stringResource(if (customerSearch.isBlank())
                        R.string.organization_no_customers else R.string.organization_customer_no_matches))
                    else LazyColumn(Modifier.heightIn(max = 220.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        itemsIndexed(customers, key = { _, node -> node.id }) { _, customer ->
                            OrganizationCustomerChoice(customer, counts[customer.id] ?: 0) {
                                selectCustomer = false
                                create(OrganizationKind.JOB, customer.id)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    selectCustomer = false
                    customerForNewJob = true
                    create(OrganizationKind.CUSTOMER, null)
                }) { Text(stringResource(R.string.organization_new_customer)) }
            },
            dismissButton = { TextButton(onClick = ::dismissCustomerPicker) { Text(stringResource(R.string.cancel_value)) } },
        )
    }
    formKind?.let { kind ->
        val id = checkNotNull(formId)
        fun dismissForm() {
            formKind = null
            createForTransfer = false
            customerForNewJob = false
            customerDraft = null
        }
        key(id) {
            OrganizationForm(
                kind, state.organizationBusy, state.organizationFailed,
                onDismiss = { if (!state.organizationBusy) dismissForm() },
                advancesToJob = customerForNewJob && kind == OrganizationKind.CUSTOMER,
                customerName = if (kind == OrganizationKind.JOB)
                    (customerDraft?.firstOrNull()?.trim()?.takeIf(String::isNotEmpty)
                        ?: nodes?.firstOrNull { it.id == formParent }?.let { nodeLabel(it) }
                        ?: stringResource(R.string.organization_label_unnamed_customer)) else null,
                onSave = { name, address, note ->
                    if (customerForNewJob && kind == OrganizationKind.CUSTOMER) {
                        customerDraft = arrayListOf(name, address, note)
                        create(OrganizationKind.JOB, id)
                    } else {
                        state.createOrganizationNode(id, kind, formParent, name, address, note, customerDraft,
                            openAfterSave = !createForTransfer, completed = ::dismissForm)
                    }
                },
            )
        }
    }
    state.organizationEditingNode?.let { node ->
        key("details", node.id) {
            OrganizationForm(node.kind, state.organizationBusy, state.organizationDetailsSaveFailed,
                onDismiss = state::closeOrganizationDetails,
                onSave = state::saveOrganizationDetails,
                initial = node,
                conflict = state.organizationDetailsConflict,
            )
        }
    }
    fun chooseDrawerAction(action: () -> Unit) {
        drawerScope.launch { drawer.close(); action() }
    }
    ModalNavigationDrawer(
        modifier = screen,
        drawerState = drawer,
        gesturesEnabled = drawer.isOpen,
        drawerContent = {
            OrganizationMainDrawer(
                drawerState = drawer,
                backupLabel = state.portableBackup.settingsLabel.takeIf { backupAvailable },
                showPractice = context.wideBackupEnabled(),
                showTools = BuildConfig.ENABLE_STRESS_TOOLS,
                onClose = { drawerScope.launch { drawer.close() } },
                onHome = { chooseDrawerAction { gallery = null; state.restoreOrganizationLocation(false, null) } },
                onDrafts = { chooseDrawerAction { openGallerySource(GallerySource.DRAFTS) } },
                onJobs = { chooseDrawerAction { gallery = null; state.showCustomers() } },
                onSettings = { chooseDrawerAction { settings = true } },
                onPhotoSettings = { chooseDrawerAction { photoSettings = PhotoSettingsEntry.DRAWER } },
                onBackup = { chooseDrawerAction { backupSettings = true } },
                onTrash = { chooseDrawerAction { state.clearOrganizationTrashMessage(); trashDialog = true } },
                onPractice = { chooseDrawerAction {
                    context.startActivity(android.content.Intent(context, TrashPracticeActivity::class.java))
                } },
                onTools = { chooseDrawerAction { tools = !tools } },
            )
        },
    ) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (inBranchSelection) {
            OrganizationSelectionBar(selectedBranches.size, selectableBranches.size, canNavigate,
                onClose = { branchIds = emptySet() },
                onSelectAll = { branchIds = selectableBranches.mapTo(hashSetOf()) { it.id } },
                onTrash = if (trashCanMutate) {
                    { state.clearOrganizationTrashMessage(); branchProposal = selectedBranches }
                } else null)
        } else if (inSelection) {
            OrganizationSelectionBar(selected.size, eligible.size, canNavigate,
                onClose = { selectedIds = emptySet() },
                onSelectAll = { selectedIds = eligible },
                onPreview = selected.singleOrNull()?.let { id -> { previewId = id } },
                onMove = { state.refreshOrganization(); moveFailed = false; moveDialog = true },
                onCopy = if (state.organizationCopyReady && copyWork == null && !state.organizationCopyCheckFailed) {
                    { state.refreshOrganization(); copyFailed = false; copyDialog = true }
                } else null,
                onTrash = if (trashCanMutate) {
                    { state.clearOrganizationTrashMessage(); trashConfirm = true }
                } else null,
            )
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (root && gallery == null) {
                IconButton(onClick = { drawerScope.launch { drawer.open() } }, enabled = canNavigate) {
                    Icon(painterResource(R.drawable.ic_home_menu), stringResource(R.string.organization_menu))
                }
            } else {
                TextButton(onClick = ::back, enabled = canNavigate) {
                    Text(stringResource(R.string.organization_back))
                }
            }
            Column(Modifier.weight(1f)) {
                if (current != null) {
                    Text(stringResource(when (current.kind) {
                        OrganizationKind.CUSTOMER -> R.string.organization_kind_customer
                        OrganizationKind.JOB -> R.string.organization_kind_job
                        OrganizationKind.FOLDER -> R.string.organization_kind_folder
                    }), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    when {
                        current != null -> nodeLabel(current)
                        gallery == GallerySource.RECOVERED -> stringResource(R.string.organization_trash_recovered)
                        gallery != null -> stringResource(R.string.organization_gallery)
                        navigating -> stringResource(R.string.organization_jobs)
                        else -> stringResource(R.string.app_name)
                    }, style = MaterialTheme.typography.titleLarge, maxLines = 2,
                )
            }
            if (gallery == null) OrganizationViewMenu(viewMode, canNavigate, state::chooseOrganizationViewMode)
            if (current?.kind == OrganizationKind.CUSTOMER || current?.kind == OrganizationKind.JOB) {
                val node = checkNotNull(current)
                IconButton(onClick = { state.openOrganizationDetails(node.id) }, enabled = canNavigate) {
                    Icon(painterResource(R.drawable.ic_organization_edit), stringResource(
                        if (node.kind == OrganizationKind.CUSTOMER) R.string.organization_edit_customer
                        else R.string.organization_edit_job,
                    ))
                }
            }
            if (root && gallery == null) {
                IconButton(onClick = { openGallerySource(GallerySource.ALL) }, enabled = canNavigate) {
                    Icon(painterResource(R.drawable.ic_home_gallery), stringResource(R.string.organization_gallery))
                }
            }
        }
        if (copyWork != null) {
            OutlinedButton(onClick = { copyStatusDialog = true }, enabled = canNavigate) {
                val label = when {
                    !state.organizationCopyReady -> R.string.organization_copy_check_failed
                    copyWork.receipt == null -> R.string.organization_copy_pending
                    else -> R.string.organization_copy_committed
                }
                Text(stringResource(label))
            }
        } else if (state.organizationCopyCheckFailed) {
            TextButton(onClick = state::refreshOrganizationCopies, enabled = canNavigate) {
                Text(stringResource(R.string.organization_copy_check_failed))
            }
        }
        if (!inSelection) gallery?.let { source ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    OutlinedButton(onClick = { galleryMenu = true }, enabled = canNavigate) {
                        Text(stringResource(R.string.organization_gallery_show, stringResource(source.label)))
                    }
                    DropdownMenu(expanded = galleryMenu && canNavigate, onDismissRequest = { galleryMenu = false }) {
                        for (option in GallerySource.entries) {
                            if (option == GallerySource.RECOVERED && !hasRecovered) continue
                            DropdownMenuItem(
                                text = { Text(stringResource(option.label)) },
                                onClick = { galleryMenu = false; openGallerySource(option) },
                            )
                        }
                    }
                }
                OrganizationViewMenu(viewMode, canNavigate, state::chooseOrganizationViewMode)
            }
        }
        if (BuildConfig.ENABLE_STRESS_TOOLS) DiagnosticsOverlay(state)
        if (tools && root && gallery == null && !inSelection && BuildConfig.ENABLE_STRESS_TOOLS) {
            Button(onClick = { state.openPhoto() }, enabled = canNavigate) {
                Text(stringResource(R.string.open_sample))
            }
            HomeDiagnosticMenu(state)
        }
        state.storageDiagnostic?.let { code ->
            Text(stringResource(R.string.document_open_failed))
            Text(stringResource(R.string.document_storage_diagnostic, code))
        }
        var listLayoutRecorded by remember(state.photoListStatus, state.diagnosticsRecording) { mutableStateOf(false) }
        val grid = rememberLazyGridState()
        val dragSelect = rememberOrganizationPhotoDragSelect(
            grid, photoScope, projection, canNavigate && !inBranchSelection,
        ) { from, to ->
            selectedIds = projection.addSelectionRange(selectedIds, from, to)
            moveFailed = false
        }
        LazyVerticalGrid(
            state = grid,
            columns = viewMode.minimumTileDp?.let { GridCells.Adaptive(it.dp) } ?: GridCells.Fixed(1),
            modifier = Modifier.fillMaxWidth().weight(1f).then(dragSelect).onGloballyPositioned {
                if (state.diagnosticsRecording && state.photoListStatus == PhotoListStatus.READY && !listLayoutRecorded) {
                    listLayoutRecorded = true
                    state.diagnostics.photoListStage(PhotoListDiagnosticStage.LIST_LAYOUT)
                }
            },
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (root && gallery == null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    OrganizationJobsHeading(canNavigate && !inSelection, onOpen = state::showCustomers)
                }
                if (!inSelection) itemsIndexed(homeJobs, key = { _, job -> "home-job:${job.job.id}" },
                    span = { _, _ -> GridItemSpan(maxLineSpan) }) { _, card ->
                    OrganizationJobCard(card, canNavigate) { state.showOrganizationNode(card.job.id) }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(stringResource(R.string.organization_drafts), style = MaterialTheme.typography.titleMedium)
                }
                if (hasRecovered) item(span = { GridItemSpan(maxLineSpan) }) {
                    TextButton(onClick = { openGallerySource(GallerySource.RECOVERED) }, enabled = canNavigate && !inSelection) {
                        Text(stringResource(R.string.organization_trash_recovered))
                    }
                }
            } else if (navigating && current == null && locationReady) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Button(onClick = { create(OrganizationKind.CUSTOMER, null) }, enabled = canNavigate && !inSelection && nodes != null) {
                        Text(stringResource(R.string.organization_new_customer))
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    TextButton(onClick = { selectCustomer = true }, enabled = canNavigate && !inSelection && nodes != null) {
                        Text(stringResource(R.string.organization_new_job))
                    }
                }
            } else if (current != null && !inSelection) {
                val kind = if (current.kind == OrganizationKind.CUSTOMER) OrganizationKind.JOB else OrganizationKind.FOLDER
                item(span = { GridItemSpan(maxLineSpan) }) {
                    TextButton(onClick = { create(kind, current.id) }, enabled = canNavigate) {
                        Text(stringResource(if (kind == OrganizationKind.JOB) R.string.organization_new_job
                            else R.string.organization_new_folder))
                    }
                }
            }
            if (state.organizationFailed) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    TextButton(onClick = state::refreshOrganization, enabled = canNavigate) {
                        Text(stringResource(R.string.organization_load_failed))
                    }
                }
            }
            itemsIndexed(children, key = { _, node -> "node:${node.id}" }) { _, child ->
                val branch = child in selectableBranches
                OrganizationPreviewTile(nodeLabel(child), viewMode,
                    canNavigate && selected.isEmpty() && (!inBranchSelection || branch),
                    { if (inBranchSelection && branch) toggleBranch(child.id) else state.showOrganizationNode(child.id) },
                    icon = R.drawable.ic_organization_folder,
                    checked = (child.id in branchIds).takeIf { branch && inBranchSelection },
                    onSelect = { toggleBranch(child.id) }.takeIf { branch && !inSelection })
            }
            val listReady = state.photoListStatus == PhotoListStatus.READY
            if (listReady && (root || current != null)) {
                if (current?.kind == OrganizationKind.CUSTOMER && candidates.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(stringResource(R.string.organization_unassigned), style = MaterialTheme.typography.titleMedium)
                }
                if (candidates.isEmpty() && (root || current?.kind != OrganizationKind.CUSTOMER)) {
                    item(span = { GridItemSpan(maxLineSpan) }) { Text(stringResource(R.string.photo_list_empty)) }
                }
                itemsIndexed(candidates, key = { _, photo -> "photo:${photo.name}" }) { index, photo ->
                    OrganizationPreviewTile(stringResource(R.string.import_open_confirmed, index + 1),
                        viewMode, canNavigate && !inBranchSelection && (!inSelection || photo in eligible),
                        { if (inSelection) toggle(photo) else state.openPhoto(photo) },
                        icon = R.drawable.ic_home_gallery, photo = photo, thumbnails = state.organizationThumbnails,
                        checked = (photo in selected).takeIf { inSelection && photo in eligible },
                        onSelect = { toggle(photo) }.takeIf { !inSelection && photo in eligible },
                        gridHandlesLongPress = true,
                    )
                }
            }
            if (root && gallery == null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    InstalledVersionText()
                }
            }
        }
        val hasAddDestination = current != null || (root && gallery == null)
        PhotoImportControls(
            state, onCapture, onBuiltInCapture, onCameraSeries, onStopCameraWait, current,
            contextReady = hasAddDestination && !settings && !backupSettings &&
                photoSettings == null && !inSelection,
            onNewNode = { action ->
                when {
                    action == OrganizationAction.FOLDER && current != null -> create(OrganizationKind.FOLDER, current.id)
                    action == OrganizationAction.JOB && current?.kind == OrganizationKind.CUSTOMER ->
                        create(OrganizationKind.JOB, current.id)
                    action == OrganizationAction.JOB -> selectCustomer = true
                }
            },
            onPhotoSettings = { photoSettings = PhotoSettingsEntry.ADD },
            addPanelOpen = addPanel, onAddPanelOpen = { addPanel = it },
            modifier = Modifier.fillMaxWidth(),
            allowAutomaticRecovery = root && gallery == null && !settings && !backupSettings &&
                photoSettings == null && !inSelection,
        )
    }
    }
}

private enum class PhotoSettingsEntry { ADD, SETTINGS, DRAWER }

private enum class GallerySource(val label: Int) {
    ALL(R.string.organization_all_photos),
    DRAFTS(R.string.organization_drafts),
    JOBS(R.string.organization_jobs_folders),
    RECOVERED(R.string.organization_trash_recovered),
}

@Composable
internal fun nodeLabel(node: OrganizationNode): String = node.name ?: stringResource(
    when (node.kind) {
        OrganizationKind.CUSTOMER -> R.string.organization_customer_at
        OrganizationKind.JOB -> R.string.organization_job_at
        OrganizationKind.FOLDER -> R.string.organization_folder_at
    },
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(node.createdAt)),
)

@Composable
private fun OrganizationForm(
    kind: OrganizationKind, busy: Boolean, failed: Boolean,
    onDismiss: () -> Unit, onSave: (String, String, String) -> Unit,
    initial: OrganizationNode? = null, conflict: Boolean = false, advancesToJob: Boolean = false,
    customerName: String? = null,
) {
    var name by rememberSaveable { mutableStateOf(initial?.name.orEmpty()) }
    var address by rememberSaveable { mutableStateOf(initial?.address.orEmpty()) }
    var note by rememberSaveable { mutableStateOf(initial?.note.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(when (kind) {
            OrganizationKind.CUSTOMER -> if (initial == null) R.string.organization_new_customer else R.string.organization_edit_customer
            OrganizationKind.JOB -> if (initial == null) R.string.organization_new_job else R.string.organization_edit_job
            OrganizationKind.FOLDER -> R.string.organization_new_folder
        })) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (kind != OrganizationKind.FOLDER) Text(stringResource(R.string.organization_fields_optional),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (customerName != null) OrganizationFormCustomerBadge(customerName)
                OutlinedTextField(name, { if (it.length <= 200) name = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(), enabled = !busy, label = { Text(stringResource(when (kind) {
                        OrganizationKind.CUSTOMER -> R.string.organization_customer_name
                        OrganizationKind.JOB -> R.string.organization_job_name
                        OrganizationKind.FOLDER -> R.string.organization_name
                    })) })
                if (kind != OrganizationKind.FOLDER) {
                    OutlinedTextField(address, { if (it.length <= 500) address = it }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), enabled = !busy, label = {
                            Text(stringResource(if (kind == OrganizationKind.JOB) R.string.organization_job_address
                                else R.string.organization_customer_address))
                        })
                    OutlinedTextField(note, { if (it.length <= 4_000) note = it }, maxLines = 3,
                        modifier = Modifier.fillMaxWidth(), enabled = !busy, label = { Text(stringResource(R.string.organization_note)) })
                }
                if (advancesToJob) Text(stringResource(R.string.organization_customer_then_job))
                if (failed) Text(stringResource(R.string.organization_save_failed))
                if (conflict) Text(stringResource(R.string.organization_edit_conflict))
            }
        },
        confirmButton = {
            Button(onClick = { onSave(name, address, note) }, enabled = !busy && !conflict) {
                Text(stringResource(when {
                    advancesToJob -> R.string.organization_continue_to_job
                    initial != null -> android.R.string.ok
                    kind == OrganizationKind.JOB -> R.string.organization_save_job
                    kind == OrganizationKind.FOLDER -> R.string.organization_save_folder
                    else -> R.string.organization_save_customer
                }))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.cancel_value)) }
        },
    )
}
