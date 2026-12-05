package cz.craftplan.app

import android.app.Application
import android.content.ContentResolver
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

internal enum class PhotoListStatus { LOADING, READY, FAILED }

internal class PhotoEditorState(
    application: Application,
    private val syntheticRepositoryOverride: DocumentRepository?,
    private val documentStorageOverride: DocumentStorage? = null,
    private val productDiagnostics: ProductEditorDiagnosticSession = ProductEditorDiagnosticSession(),
    private val copyCheckpointOverride: PortableBackupCopyAttempt? = null,
    private val trashPractice: Boolean = false,
) : AndroidViewModel(application) {
    // The ordinary Android ViewModel factory still uses this constructor.
    constructor(application: Application) : this(application, null)
    // A retained ViewModel keeps the same admission on configuration changes.
    // The permit is released only after its last child write has actually ended.
    val workspaceWindowAdmitted: Boolean by lazy(LazyThreadSafetyMode.NONE) {
        !application.backupSingleWritableWindowEnabled() ||
            StandardBackupWorkspaceWindow.admit(checkNotNull(viewModelScope.coroutineContext[Job]))
    }
    private val editorPreferences = EditorPreferences()
    val diagnosticPreferences get() = editorPreferences.preferences
    var currentPhoto by mutableStateOf<StoredPhoto?>(null)
        private set
    var importedPhotos by mutableStateOf(PhotoList(emptyList(), emptyList()))
        private set
    var photoListStatus by mutableStateOf(PhotoListStatus.LOADING)
        private set
    var importPreview by mutableStateOf<ImportPreview?>(null)
        private set
    var importCandidate by mutableStateOf<ImportCandidate?>(null)
        private set
    var captureInFlight by mutableStateOf<PhotoId?>(null)
        private set
    var cameraPreviewId by mutableStateOf<PhotoId?>(null)
        private set
    var captureSources by mutableStateOf<List<CaptureSource>>(emptyList())
        private set
    var selectedCaptureSource by mutableStateOf<CaptureSource?>(null)
        private set
    var selectedCaptureDigest by mutableStateOf<String?>(null)
        private set
    var failedPhotoRecovery by mutableStateOf<PhotoId?>(null)
        private set
    var recoveringConfirmedPhoto by mutableStateOf(false)
        private set
    var importBusy by mutableStateOf(false)
        private set
    var importDiagnostic by mutableStateOf<String?>(null)
        private set
    var newPhotoFailed by mutableStateOf(false)
        private set

    private val automaticRecoveryOffer = AutomaticRecoveryOffer()

    fun suppressAutomaticRecovery() = automaticRecoveryOffer.suppress()

    fun takeAutomaticRecoveryIndex(cases: List<PhotoRecoveryCase>): Int =
        automaticRecoveryOffer.takeIndex(importedPhotos, cases, failedPhotoRecovery)

    fun dismissNewPhotoFailure() {
        suppressAutomaticRecovery()
        newPhotoFailed = false
        importDiagnostic = null
    }

    private val storage get() = documentStorageOverride ?: AppDocumentStorage.get(getApplication())
    val portableBackup = PortableBackupUiState(
        application, viewModelScope, { checkNotNull(storage.backup) },
        wideCandidate = !trashPractice && application.portableBackupTransferEnabled(),
        hasCopyOption = !trashPractice && application.portableBackupTrialEnabled() &&
            !application.isolatedM2BackupRecoveryOnlyQaEnabled(),
        newOperationsEnabled = !application.isolatedM2BackupRecoveryOnlyQaEnabled() &&
            (!application.internalM2RecoveryEnabled() || application.internalM2BackupsEnabled()),
        reviewOnly = !trashPractice && application.internalM2RecoveryEnabled() && !application.internalM2BackupsEnabled(),
        builtInBackupReview = !trashPractice && application.internalM2RecoveryEnabled(),
        shareEnabled = !application.internalM2BackupsEnabled() || application.internalM2OrganizationEnabled(),
        copyCheckpointOverride = copyCheckpointOverride,
        startupGate = { storage.backupStartup },
        mayStart = {
            !importBusy && !organizationBusy && !openingPhoto && photo == null &&
                captureInFlight == null && cameraPreviewId == null && importCandidate == null &&
                cameraSeriesType == null
        },
        pausePhotoRefresh = {
            val pending = importRefresh
            pending?.cancel()
            pending?.join()
        },
        operationEnded = { restoreAttempt ->
            if (restoreAttempt) refreshOrganization()
            refreshImports()
        },
    )

    override fun onCleared() {
        portableBackup.discardCopyPreview()
        super.onCleared()
    }

    private val syntheticRepository get() = syntheticRepositoryOverride ?: storage.synthetic
    var lastOrganizationAction by mutableStateOf<OrganizationAction?>(null)
    var organizationNodes by mutableStateOf<List<OrganizationNode>?>(null)
        private set
    var organizationFailed by mutableStateOf(false)
        private set
    var organizationBusy by mutableStateOf(false)
        private set
    var organizationNodeId by mutableStateOf<String?>(null)
        private set
    var browsingCustomers by mutableStateOf(false)
        private set
    private var organizationRefresh: Job? = null
    var organizationEditingNode by mutableStateOf<OrganizationNode?>(null)
        private set
    var organizationDetailsSaveFailed by mutableStateOf(false)
        private set
    var organizationDetailsConflict by mutableStateOf(false)
        private set

    fun openOrganizationDetails(id: String) {
        if (organizationBusy || portableBackup.busy || importBusy || openingPhoto || photo != null) return
        val node = organizationNodes?.firstOrNull {
            it.id == id && (it.kind == OrganizationKind.CUSTOMER || it.kind == OrganizationKind.JOB)
        } ?: return
        organizationDetailsSaveFailed = false
        organizationDetailsConflict = false
        organizationEditingNode = node
    }

    fun closeOrganizationDetails() {
        if (organizationBusy) return
        organizationEditingNode = null
        if (organizationDetailsSaveFailed || organizationDetailsConflict) refreshOrganization()
        organizationDetailsSaveFailed = false
        organizationDetailsConflict = false
    }

    fun saveOrganizationDetails(name: String, address: String, note: String) {
        val expected = organizationEditingNode ?: return
        if (organizationBusy || portableBackup.busy || importBusy || organizationDetailsConflict) return
        organizationBusy = true
        val refresh = organizationRefresh
        viewModelScope.launch {
            try {
                refresh?.join()
                val saved = withContext(Dispatchers.IO) {
                    checkNotNull(storage.organization).editDetails(expected, name, address, note)
                }
                organizationNodes = organizationNodes.orEmpty().map { if (it.id == saved.id) saved else it }
                organizationEditingNode = null
                organizationDetailsSaveFailed = false
            } catch (error: CancellationException) {
                throw error
            } catch (_: OrganizationDetailsConflict) {
                organizationDetailsConflict = true
                organizationDetailsSaveFailed = false
            } catch (_: Exception) {
                organizationDetailsSaveFailed = true
            } finally {
                organizationBusy = false
            }
        }
    }


    fun restoreOrganizationLocation(browsing: Boolean, nodeId: String?) {
        browsingCustomers = browsing
        organizationNodeId = nodeId.takeIf { browsing }
    }

    fun showCustomers() {
        organizationNodeId = null
        browsingCustomers = true
    }

    fun showOrganizationNode(id: String) {
        if (organizationNodes?.none { it.id == id } != false) return
        browsingCustomers = true
        organizationNodeId = id
    }

    fun backFromOrganization() {
        val id = organizationNodeId
        if (id == null) browsingCustomers = false
        else organizationNodeId = organizationNodes?.firstOrNull { it.id == id }?.parentId
    }

    val fixtureTrashToolsEnabled = application.wideBackupEnabled()
    val treeTrashEnabled = application.portableBackupTrialEnabled()
    var treeTrashItems by mutableStateOf<List<OrganizationTreeTrashItem>>(emptyList())
        private set
    private data class TreeTrashBatch(val nodes: List<OrganizationNode>, val tokens: List<UUID>, val timestamp: Long)
    private var treeTrashBatch: TreeTrashBatch? = null

    fun watchTreeTrashChanges() {
        if (!treeTrashEnabled || treeTrashWatcher?.isActive == true) return
        treeTrashWatcher = viewModelScope.launch {
            val store = withContext(Dispatchers.IO) { storage.treeTrash } ?: return@launch
            store.changes.collect {
                snapshotFlow {
                    !organizationBusy && !portableBackup.busy && !importBusy && !openingPhoto && photo == null
                }.first { it }
                organizationRefresh?.cancel()
                organizationRefresh = null
                refreshOrganization()
                refreshImports()
            }
        }
    }

    private var treeTrashWatcher: Job? = null

    fun trashOrganizationBranches(selected: List<OrganizationNode>, completed: (Boolean) -> Unit) {
        if (!treeTrashEnabled || selected.isEmpty()) return
        val batch = treeTrashBatch?.takeIf { it.nodes == selected } ?: TreeTrashBatch(
            selected, List(selected.size) { UUID.randomUUID() }, System.currentTimeMillis(),
        )
        treeTrashBatch = batch
        runOrganizationTrashAction(completed) {
            val store = checkNotNull(storage.treeTrash)
            checkNotNull(storage.backupStartup).duringRestore { store.putSiblings(batch.nodes.zip(batch.tokens), batch.timestamp) }
            null
        }
    }

    fun restoreOrganizationBranch(marker: OrganizationTrashMarker) {
        if (!treeTrashEnabled) return
        runOrganizationTrashAction {
            val store = checkNotNull(storage.treeTrash)
            checkNotNull(storage.backupStartup).duringRestore { store.restore(marker) }
            null
        }
    }

    fun refreshOrganization() {
        if (organizationBusy || organizationRefresh?.isActive == true) return
        organizationRefresh = viewModelScope.launch {
            try {
                val (visible, trashed) = withContext(Dispatchers.IO) {
                    val snapshot = storage.treeTrash?.snapshot()
                    if (snapshot != null) snapshot.active to snapshot.trash
                    else storage.organization?.nodes().orEmpty() to emptyList()
                }
                val open = organizationNodeId
                if (open != null && visible.none { it.id == open }) {
                    organizationNodeId = (trashed.firstOrNull { it.marker.rootId == open }?.originalParents
                        ?: organizationNodes.orEmpty().filter { it.id == open }
                            .mapNotNull { old -> visible.find { it.id == old.parentId } })
                        .lastOrNull { parent -> visible.any { it.id == parent.id } }?.id
                    organizationEditingNode = null
                }
                organizationNodes = visible
                treeTrashItems = trashed
                organizationFailed = false
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                organizationFailed = true
            }
        }
    }

    fun createOrganizationNode(
        id: String, kind: OrganizationKind, parentId: String?, name: String, address: String, note: String,
        newCustomer: List<String>?, openAfterSave: Boolean, completed: () -> Unit,
    ) {
        if (portableBackup.busy || organizationBusy || importBusy || openingPhoto || photo != null) return
        organizationBusy = true
        val refresh = organizationRefresh
        viewModelScope.launch {
            try {
                refresh?.join()
                val saved = withContext(Dispatchers.IO) {
                    val store = checkNotNull(storage.organization)
                    if (newCustomer == null) listOf(store.create(id, kind, parentId, name, address, note))
                    else {
                        check(kind == OrganizationKind.JOB)
                        store.createJobWithCustomer(checkNotNull(parentId), newCustomer, id, name, address, note).toList()
                    }
                }
                val ids = saved.mapTo(hashSetOf()) { it.id }
                organizationNodes = organizationNodes.orEmpty().filterNot { it.id in ids } + saved
                if (openAfterSave) showOrganizationNode(id)
                organizationFailed = false
                completed()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                organizationFailed = true
            } finally {
                organizationBusy = false
            }
        }
    }

    fun moveOrganizationPhotos(ids: Set<PhotoId>, destination: String, completed: (Boolean) -> Unit) {
        if (portableBackup.busy || organizationBusy || importBusy || openingPhoto || photo != null ||
            photoListStatus != PhotoListStatus.READY || captureInFlight != null || cameraPreviewId != null ||
            importCandidate != null || cameraSeriesType != null || ids.isEmpty()
        ) return
        val list = importedPhotos
        if (!list.confirmed.toHashSet().containsAll(ids) || ids.any { it in list.confirmedWithRecoverySources }) {
            completed(false)
            return
        }
        val expected = ids.associateWith { list.placements[it.name] }
        organizationBusy = true
        viewModelScope.launch {
            var committed = false
            try {
                importRefresh?.join()
                withContext(Dispatchers.IO) {
                    checkNotNull(storage.organization).moveConfirmedPhotos(expected, destination)
                }
                importedPhotos = importedPhotos.copy(placements = importedPhotos.placements +
                    ids.associate { it.name to destination })
                committed = true
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // A failed post-commit barrier may leave the outcome uncertain; refresh rather than assume rollback.
                refreshImports()
            } finally {
                organizationBusy = false
            }
            completed(committed)
        }
    }

    var organizationCopyWork by mutableStateOf<OrganizationCopyWork?>(null)
        private set
    var organizationCopyReady by mutableStateOf(false)
        private set
    var organizationCopyChecked by mutableStateOf(false)
        private set
    var organizationCopyCheckFailed by mutableStateOf(false)
        private set
    var organizationCopyActionFailed by mutableStateOf(false)
        private set

    private fun canInteractWithOrganizationCopies() =
        !portableBackup.busy && !organizationBusy && !importBusy && !openingPhoto && photo == null &&
            captureInFlight == null && cameraPreviewId == null && importCandidate == null && cameraSeriesType == null

    fun refreshOrganizationCopies() {
        runOrganizationCopyAction(refreshPhotos = false, action = {})
    }

    fun copyOrganizationPhotos(ids: Set<PhotoId>, destination: String, completed: () -> Unit) {
        if (!organizationCopyReady || organizationCopyWork != null ||
            photoListStatus != PhotoListStatus.READY || ids.isEmpty()) return
        val list = importedPhotos
        if (!list.confirmed.toHashSet().containsAll(ids) || ids.any { it in list.confirmedWithRecoverySources }) {
            organizationCopyActionFailed = true
            completed()
            return
        }
        val expected = ids.associateWith { list.placements[it.name] }
        runOrganizationCopyAction(action = { start(expected, destination) }, completed = completed)
    }

    fun retryOrganizationCopy(id: UUID) = runOrganizationCopyAction(action = { retry(id) })

    fun cancelOrganizationCopy(id: UUID) = runOrganizationCopyAction(action = { cancel(id) })

    fun acknowledgeOrganizationCopy(id: UUID) =
        runOrganizationCopyAction(refreshPhotos = false, action = { acknowledge(id) })

    private fun runOrganizationCopyAction(
        refreshPhotos: Boolean = true,
        action: suspend OrganizationCopySession.() -> Unit,
        completed: () -> Unit = {},
    ) {
        if (!canInteractWithOrganizationCopies()) return
        organizationBusy = true
        organizationCopyActionFailed = false
        viewModelScope.launch {
            try {
                importRefresh?.join()
                val status = withContext(Dispatchers.IO) {
                    val session = storage.copies ?: return@withContext null
                    val actionFailed = try {
                        session.action()
                        false
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        true
                    }
                    val current = session.current()
                    current to actionFailed
                }
                organizationCopyWork = status?.first
                organizationCopyReady = status != null
                organizationCopyCheckFailed = false
                organizationCopyActionFailed = status?.second == true
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // A failed read must not imply that a copy did not commit.
                organizationCopyReady = false
                organizationCopyCheckFailed = true
                organizationCopyActionFailed = true
            } finally {
                organizationCopyChecked = true
                organizationBusy = false
            }
            if (refreshPhotos) refreshImports()
            completed()
        }
    }

    var organizationTrashFailed by mutableStateOf(false)
        private set
    var organizationTrashBlockedByEditor by mutableStateOf(false)
        private set
    var organizationTrashRestoredToRecovery by mutableStateOf<Int?>(null)
        private set

    enum class TrashPurgeOutcome { CHECK_AGAIN, FILES_PENDING, COMPLETE }
    var organizationTrashPurgeOutcome by mutableStateOf<TrashPurgeOutcome?>(null)
        private set
    private var trashPurgePendingRefresh: Job? = null
    var organizationTrashPurgeProgress by mutableStateOf<List<TrashGroupProgress>?>(null)
        private set
    var organizationTrashHasPendingPurge by mutableStateOf(false)
        private set
    val canConfirmFixtureTrashPurge: Boolean
        get() = treeTrashEnabled && storage.backup?.canConfirmFixtureTrashPurge == true

    private data class TrashBatch(val expected: Map<PhotoId, PhotoTrashLocation>, val token: UUID, val time: Long)
    private var lastTrashBatch: TrashBatch? = null

    fun clearOrganizationTrashMessage() {
        organizationTrashFailed = false
        organizationTrashBlockedByEditor = false
        organizationTrashRestoredToRecovery = null
        organizationTrashPurgeOutcome = null
    }

    fun trashOrganizationPhotos(ids: Set<PhotoId>, completed: (Boolean) -> Unit) {
        if (photoListStatus != PhotoListStatus.READY || ids.isEmpty()) return
        val list = importedPhotos
        val hidden = list.trashEntries.associateBy { it.photoId }
        if (!list.confirmed.toHashSet().containsAll(ids) || ids.any { it in list.confirmedWithRecoverySources }) {
            organizationTrashFailed = true
            completed(false)
            return
        }
        val expected = ids.associateWith {
            PhotoTrashLocation(list.placements[it.documentId], hidden[it.documentId]?.takeIf { row -> row.restoredToRecovery })
        }
        val batch = lastTrashBatch?.takeIf { it.expected == expected } ?: TrashBatch(
            expected, UUID.randomUUID(), System.currentTimeMillis(),
        )
        lastTrashBatch = batch
        runOrganizationTrashAction(completed) {
            val store = checkNotNull(storage.trash)
            val fresh = storage.imports.list()
            val active = fresh.confirmed.toHashSet()
            val blocked = fresh.confirmedWithRecoverySources.toHashSet()
            val markers = fresh.trashEntries.associateBy { it.photoId }
            if (expected.keys.any { id ->
                val row = markers[id.documentId]
                id in blocked || (id !in active && !(row?.token == batch.token.toString() && !row.restoredToRecovery))
            }) throw PhotoTrashConflict()
            store.trash(batch.expected, batch.token, batch.time)
            null
        }
    }

    fun previewOrganizationTrashPurge(
        selection: TrashPurgeSelection, completed: (TrashPurgeConfirmationPreview) -> Unit,
    ) {
        fun unavailable() = TrashPurgeConfirmationPreview.Refused(TrashPurgeRefusal.WORKSPACE_BUSY)
        if (!fixtureTrashToolsEnabled || !canInteractWithOrganizationCopies() || photoListStatus != PhotoListStatus.READY) {
            completed(unavailable())
            return
        }
        organizationBusy = true
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val permit = storage.trashEditorAccess.tryTrash() ?: return@withContext unavailable()
                    permit.use {
                        val backup = storage.backup ?: return@withContext unavailable()
                        // The store checks drafts, archives and publication
                        // journals without acquiring or changing scratch.
                        backup.prepareTrashPurgeConfirmation(selection,
                            TrashPurgeProtection(false, false, emptySet(), emptySet(), emptySet()))
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                unavailable()
            } finally {
                organizationBusy = false
            }
            completed(result)
        }
    }

    fun confirmFixtureTrashPurge(selection: TrashPurgeSelection, confirmation: TrashPurgeConfirmation) {
        val backup = storage.backup ?: return
        if (!canConfirmFixtureTrashPurge || organizationBusy) return
        if (!canInteractWithOrganizationCopies() || photoListStatus != PhotoListStatus.READY) {
            organizationTrashPurgeOutcome = TrashPurgeOutcome.CHECK_AGAIN
            return
        }
        val frozen = selection.canonicalGroupSelection()
        organizationBusy = true
        clearOrganizationTrashMessage()
        viewModelScope.launch {
            var committed = false
            try {
                withContext(Dispatchers.IO) {
                    val prepared = backup.prepareQaTrashGroupRetirement(frozen, UUID.randomUUID(), confirmation)
                    backup.commitQaTrashGroupRetirement(prepared, confirmation)
                    committed = true
                    backup.cleanupQaRetiredTrashGroup(prepared)
                }
                organizationTrashPurgeOutcome = TrashPurgeOutcome.COMPLETE
                treeTrashBatch = null
                lastTrashBatch = null
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                organizationTrashPurgeOutcome = if (committed) TrashPurgeOutcome.FILES_PENDING
                    else TrashPurgeOutcome.CHECK_AGAIN
            } finally {
                organizationBusy = false
            }
            refreshOrganization()
            refreshImports()
            refreshFixtureTrashPurgePending()
        }
    }

    fun refreshFixtureTrashPurgePending() {
        val backup = storage.backup ?: return
        if (!canConfirmFixtureTrashPurge) return
        trashPurgePendingRefresh?.cancel()
        organizationTrashPurgeProgress = null
        trashPurgePendingRefresh = viewModelScope.launch {
            try {
                organizationTrashHasPendingPurge = withContext(Dispatchers.IO) { backup.hasQaPendingTrashGroups() }
                if (organizationTrashHasPendingPurge) {
                    organizationTrashPurgeProgress = withContext(Dispatchers.IO) { backup.readQaPendingTrashProgress() }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Leave a known pending action visible if a later read fails.
            }
        }
    }

    fun finishFixtureTrashPurge() {
        val backup = storage.backup ?: return
        if (!canConfirmFixtureTrashPurge || !canInteractWithOrganizationCopies()) return
        organizationBusy = true
        viewModelScope.launch {
            try {
                val resumed = withContext(Dispatchers.IO) { backup.resumeQaConfirmedTrashGroups() }
                organizationTrashPurgeOutcome = if (resumed > 0) TrashPurgeOutcome.COMPLETE else null
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                organizationTrashPurgeOutcome = TrashPurgeOutcome.FILES_PENDING
            } finally {
                organizationBusy = false
            }
            refreshOrganization()
            refreshImports()
            refreshFixtureTrashPurgePending()
        }
    }

    fun restoreOrganizationPhotos(entries: List<PhotoTrashEntry>) {
        if (entries.isEmpty()) return
        runOrganizationTrashAction {
            checkNotNull(storage.trash).restore(entries)
        }
    }

    private fun runOrganizationTrashAction(
        completed: (Boolean) -> Unit = {},
        action: suspend () -> Int?,
    ) {
        if (!canInteractWithOrganizationCopies()) return
        organizationBusy = true
        clearOrganizationTrashMessage()
        viewModelScope.launch {
            var success = false
            var permit: TrashEditorAccess.Permit? = null
            try {
                // Photo Trash exists even without the optional job/folder Trash.
                // All writable editors on this store must be able to finish first.
                permit = storage.trashEditorAccess.tryTrash()
                if (permit == null) {
                    organizationTrashBlockedByEditor = true
                    completed(false)
                    return@launch
                }
                importRefresh?.join()
                organizationTrashRestoredToRecovery = withContext(Dispatchers.IO) { action() }
                lastTrashBatch = null
                success = true
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                organizationTrashFailed = true
            } finally {
                permit?.close()
                organizationBusy = false
            }
            if (treeTrashEnabled) refreshOrganization()
            refreshImports()
            if (success) treeTrashBatch = null
            completed(success)
        }
    }

    private var importRefresh: Job? = null
    private var cameraRecoveryScanned = false
    private var confirmationAttempts by mutableStateOf(emptySet<ImportCandidate>())
    private var failedImportDiscardCandidate by mutableStateOf<ImportCandidate?>(null)
    val retryingPhotoConfirmation get() = (importPreview?.candidate ?: importCandidate)?.let { candidate ->
        confirmationAttempts.any { it.photoId == candidate.photoId }
    } == true
    val canDiscardFailedImport get() = importCandidate?.let {
        it == failedImportDiscardCandidate && importPreview == null && cameraPreviewId == null &&
            !recoveringConfirmedPhoto && !retryingPhotoConfirmation
    } == true
    val ordinaryCameraReview get() = cameraPreviewId != null && cameraPreviewId == importPreview?.candidate?.photoId &&
        !recoveringConfirmedPhoto && selectedCaptureSource == null && captureSources.isEmpty()
    var cameraReviewHidden by mutableStateOf(false)
        private set

    var photo by mutableStateOf<Bitmap?>(null)
        private set
    var openingPhoto by mutableStateOf(false)
        private set
    var storageDiagnostic by mutableStateOf<String?>(null)
        private set
    private var storageStatus by mutableStateOf(DocumentSaveStatus.SAVING)
    var recoveredFromMedia by mutableStateOf(false)
        private set
    private var gestureEditing by mutableStateOf(false)
    val saveStatus: DocumentSaveStatus
        get() = if (storageStatus == DocumentSaveStatus.SAVED && (gestureEditing || valueDraft != null)) {
            DocumentSaveStatus.EDITING
        } else storageStatus
    val hasUnsavedChanges get() = autosave?.hasPendingChanges == true
    private var autosave: DocumentAutosave? = null
    private var saveJob: Job? = null
    private var retainedHistoryVersion: DocumentVersion? = null

    private var editorPermit: TrashEditorAccess.Permit? = null
    private var editorPermitCleanup: DisposableHandle? = null

    private suspend fun beginEditorAccess() {
        check(editorPermit == null)
        val permit = storage.trashEditorAccess.openEditor()
        editorPermit = permit
        // A ViewModel may be destroyed while its save is still leaving blocking
        // I/O. Release only after the parent and all children have completed.
        editorPermitCleanup = checkNotNull(viewModelScope.coroutineContext[Job]).invokeOnCompletion { permit.close() }
    }

    private fun releaseEditorAccess() {
        editorPermitCleanup?.dispose()
        editorPermitCleanup = null
        editorPermit?.close()
        editorPermit = null
    }

    private suspend fun withEditorAccess(action: suspend () -> Unit) {
        try {
            beginEditorAccess()
            action()
        } finally {
            if (photo == null) releaseEditorAccess()
        }
    }

    fun openPhoto(id: PhotoId = PhotoId.SYNTHETIC_WORKBENCH) {
        if (photo != null || openingPhoto || importBusy || portableBackup.busy) return
        openingPhoto = true
        storageDiagnostic = null
        failedPhotoRecovery = null
        viewModelScope.launch {
            try {
                withEditorAccess {
                    val (document, bitmap) = withContext(Dispatchers.IO) {
                        val document = if (id == PhotoId.SYNTHETIC_WORKBENCH) syntheticRepository.open()
                        else storage.imports.open(id)
                        document to decodePhoto(document.photoBytes, document.snapshot.photo)
                    }
                    enterEditor(document, bitmap)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                storageDiagnostic = storageFailureCode(error, StoragePhase.OPEN)
                if (id != PhotoId.SYNTHETIC_WORKBENCH) {
                    try {
                        if (withContext(Dispatchers.IO) { storage.imports.captureSources(id).isNotEmpty() }) {
                            failedPhotoRecovery = id
                        }
                    } catch (inspection: CancellationException) {
                        throw inspection
                    } catch (_: Exception) {
                        // Keep the original opening diagnostic if the sources cannot be listed.
                    }
                }
            } finally {
                openingPhoto = false
            }
        }
    }

    private fun enterEditor(document: OpenDocument, bitmap: Bitmap) {
        val snapshot = document.snapshot
        if (snapshot.photo.id != PhotoId.SYNTHETIC_WORKBENCH) stopDiagnostics()
        stressSession.resetTestOverlay()
        diagnosticSession.resetTextMode(photoOpen = true)
        clearTestAppearances()
        currentPhoto = snapshot.photo
        scene = DimensionScene(snapshot.dimensions, photoId = snapshot.photo.id)
        if (document.recovered || retainedHistoryVersion != document.version) history = DimensionHistory()
        retainedHistoryVersion = null
        showNotes = snapshot.showNotes
        recoveredFromMedia = document.recoveredFromMedia
        if (document.recovered) {
            storageStatus = DocumentSaveStatus.RECOVERED
        } else {
            autosave = DocumentAutosave(document.version)
            storageStatus = DocumentSaveStatus.SAVED
            if (document.version.revisionId == null) queueCompletedChange()
        }
        photo = bitmap
        refreshTestProbeSession()
    }

    fun refreshImports() {
        if (photo != null || importBusy || portableBackup.busy) return
        importRefresh?.cancel()
        photoListStatus = PhotoListStatus.LOADING
        importRefresh = viewModelScope.launch {
            diagnostics.photoListStage(PhotoListDiagnosticStage.REFRESH_START)
            try {
                if (!cameraRecoveryScanned) {
                    val active = captureInFlight
                    val start = System.nanoTime()
                    diagnostics.photoListStage(PhotoListDiagnosticStage.RECOVERY_START)
                    withContext(Dispatchers.IO) {
                        storage.imports.resumeCaptureRejections(active) { revokeCameraOutput(getApplication(), it) }
                    }
                    cameraRecoveryScanned = true
                    diagnostics.photoListStage(PhotoListDiagnosticStage.RECOVERY_END, elapsedNs = System.nanoTime() - start)
                }
                readPhotoList()
            } catch (error: CancellationException) {
                diagnostics.photoListStage(PhotoListDiagnosticStage.REFRESH_CANCELED)
                throw error
            } catch (error: Exception) {
                photoListStatus = PhotoListStatus.FAILED
                diagnostics.photoListStage(PhotoListDiagnosticStage.REFRESH_FAILED)
                importDiagnostic = storageFailureCode(error, StoragePhase.OPEN)
            }
        }
    }

    private suspend fun readPhotoList() {
        val start = System.nanoTime()
        diagnostics.photoListStage(PhotoListDiagnosticStage.LIST_START)
        val listed = withContext(Dispatchers.IO) { storage.imports.list() }
        importedPhotos = listed
        photoListStatus = PhotoListStatus.READY
        diagnostics.photoListStage(PhotoListDiagnosticStage.LIST_END,
            elapsedNs = System.nanoTime() - start, count = listed.confirmed.size,
            pending = listed.pending.size + listed.captures.size)
    }

    suspend fun recoveryPreview(case: PhotoRecoveryCase): PhotoRecoveryPreview<Bitmap>? {
        if (case.id == captureInFlight) return null
        val start = System.nanoTime()
        diagnostics.photoListStage(PhotoListDiagnosticStage.RECOVERY_PREVIEW_START)
        try {
            val result = withContext(Dispatchers.IO) {
                storage.imports.inspectRecovery(case, { revokeCameraOutput(getApplication(), it) }) { copy ->
                    decodeRecoveryPreview(copy, allowPartial = case is PhotoRecoveryCase.Saved,
                        allowStaticImport = case !is PhotoRecoveryCase.Camera)
                }
            }
            return if (confirmationAttempts.any { it.photoId == case.id }) result?.copy(discardCandidate = null) else result
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return null
        } finally {
            diagnostics.photoListStage(PhotoListDiagnosticStage.RECOVERY_PREVIEW_END, elapsedNs = System.nanoTime() - start)
        }
    }

    fun discardInterruptedCapture(case: PhotoRecoveryCase.Camera, candidate: ImportCandidate) {
        if (candidate.photoId != case.id || case.id == captureInFlight ||
            confirmationAttempts.any { it.photoId == case.id }
        ) return
        runImport(StoragePhase.CAMERA_CAPTURE) {
            withContext(Dispatchers.IO) {
                revokeCameraOutput(getApplication(), candidate.photoId)
                storage.imports.discardInterruptedCapture(candidate)
            }
        }
    }

    fun receivePhoto(uri: Uri, nodeId: String? = null) {
        if (importCandidate != null || cameraPreviewId != null || importBusy || openingPhoto || photo != null) return
        val timing = diagnostics.beginPhotoImportTiming()
        val quality = photoQualityPreferences.imported
        runImport(StoragePhase.IMPORT_STAGE, timing = timing) {
            try {
                val candidate = withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                    timing.measure(PhotoImportDiagnosticStage.CAPACITY) { checkImportCapacity(resolver, uri, timing) }
                    val input = timing.measure(PhotoImportDiagnosticStage.SOURCE_OPEN) {
                        resolver.openInputStream(uri) ?: throw IOException("Photo is unavailable")
                    }
                    timing.measure(PhotoImportDiagnosticStage.RECEIVE_TOTAL) {
                        input.use { storage.imports.receiveInto(it, timing, quality, nodeId) }
                    }
                }
                timing.measure(PhotoImportDiagnosticStage.PREVIEW_TOTAL) {
                    loadPreview(candidate, newExternalImport = true, timing = timing)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                clearImportPreview()
                newPhotoFailed = true
                throw error
            }
        }
    }

    // The provider may not know the length, or the system capacity query can fail.
    // In that case the bounded stream and actual write remain the authority.
    private fun checkImportCapacity(
        resolver: ContentResolver, uri: Uri, timing: PhotoImportTiming?,
    ) {
        val knownSize = try {
            timing.measure(PhotoImportDiagnosticStage.CAPACITY_SOURCE_SIZE) {
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    val column = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (column >= 0 && cursor.moveToFirst() && !cursor.isNull(column)) cursor.getLong(column) else null
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (knownSize == null || knownSize <= 0L || knownSize > MAX_PHOTO_BYTES.toLong()) return
        val fastAvailable = try {
            timing.measure(PhotoImportDiagnosticStage.CAPACITY_STATFS) {
                StatFs(getApplication<Application>().filesDir.absolutePath).availableBytes
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (canSkipDetailedImportCapacity(knownSize, fastAvailable)) return
        // Fall back to the detailed query on low/unknown available space.
        val available = try {
            val app = getApplication<Application>()
            val manager = app.getSystemService(StorageManager::class.java) ?: return
            val uuid = timing.measure(PhotoImportDiagnosticStage.CAPACITY_VOLUME) {
                manager.getUuidForPath(app.filesDir)
            }
            timing.measure(PhotoImportDiagnosticStage.CAPACITY_ALLOCATABLE) {
                manager.getAllocatableBytes(uuid)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return
        }
        if (knownSize > available) throw PhotoSpaceUnavailable()
    }

    fun updateCaptureInFlight(id: PhotoId?) {
        captureInFlight = id
    }

    fun reportCameraError(error: Exception) {
        importDiagnostic = storageFailureCode(error, StoragePhase.CAMERA_CAPTURE)
    }

    fun nextCaptureQuality() = photoQualityPreferences.forCapture(
        importPreview?.quality.takeIf { ordinaryCameraReview }, oneShotCameraQuality,
    )

    private var cameraSeries by mutableStateOf<CameraSeriesSession?>(null)
    private var readySeries by mutableStateOf<CameraSeriesSession?>(null)
    val cameraSeriesSession get() = cameraSeries
    val cameraSeriesType get() = cameraSeries?.camera
    val pendingSeriesCamera get() = readySeries?.camera
    val seriesCameraReview get() = cameraPreviewId?.let { cameraSeries?.matches(it) } == true && ordinaryCameraReview

    fun startCameraSeries(camera: PhotoCamera, nodeId: String? = null): Boolean {
        if (cameraSeries != null || importBusy || openingPhoto || photo != null ||
            captureInFlight != null || cameraPreviewId != null || importCandidate != null
        ) return false
        suppressAutomaticRecovery()
        cameraSeries = CameraSeriesSession(camera, nodeId)
        return true
    }

    fun stopCameraSeries() {
        readySeries = null
        cameraSeries = null
    }

    fun takeSeriesContinuation(camera: PhotoCamera): Boolean {
        val session = readySeries ?: return false
        if (session !== cameraSeries || importBusy || openingPhoto || photo != null ||
            captureInFlight != null || cameraPreviewId != null || importCandidate != null ||
            !session.take(camera)
        ) return false
        readySeries = null
        return true
    }

    fun requestCapture(quality: PhotoQuality, nodeId: String? = null, launch: (PhotoId) -> Unit) {
        if (captureInFlight != null) return
        val previous = cameraPreviewId
        val preview = importPreview
        val ordinary = ordinaryCameraReview && !retryingPhotoConfirmation
        if (readySeries != null) return // Only an explicitly consumed continuation may reserve another attempt.
        val series = cameraSeries?.takeIf { previous == null || it.matches(previous) }
        var id: PhotoId? = null
        runImport(StoragePhase.CAMERA_CAPTURE, after = {
            val prepared = id
            if (prepared == null) {
                if (series != null && series === cameraSeries) stopCameraSeries()
            } else if (series != null && (series !== cameraSeries || importDiagnostic != null)) {
                if (series === cameraSeries) stopCameraSeries()
                cameraLaunchFailed(prepared, "CAMERA_CAPTURE / SERIES_INTERRUPTED", writerNeverStarted = true)
            } else {
                if (previous == null) oneShotCameraQuality = null
                series?.bind(prepared)
                launch(prepared)
            }
        }) {
            val destination = when {
                series != null -> series.nodeId
                previous != null -> withContext(Dispatchers.IO) { storage.imports.destination(previous) }
                else -> nodeId
            }
            if (previous != null) {
                if (!ordinary || preview?.candidate?.photoId != previous) {
                    throw ImportValidationFailure(ImportRejection.CAMERA_SOURCE_PROTECTED)
                }
                withContext(Dispatchers.IO) {
                    revokeCameraOutput(getApplication(), previous)
                    storage.imports.rejectCapture(preview.candidate)
                }
                clearImportPreview()
            }
            id = withContext(Dispatchers.IO) { storage.imports.beginCaptureIn(quality, destination) }
        }
    }

    fun cameraLaunchFailed(id: PhotoId, code: String, writerNeverStarted: Boolean = false) {
        if (cameraSeries?.matches(id) == true) stopCameraSeries()
        runImport(StoragePhase.CAMERA_CAPTURE) {
            withContext(Dispatchers.IO) {
                revokeCameraOutput(getApplication(), id)
                storage.imports.finishCanceledCapture(id, writerNeverStarted)
            }
            importDiagnostic = code
        }
    }

    fun interruptedBuiltInCapture(writeFailed: Boolean) {
        stopCameraSeries()
        // A canceled Activity result does not prove CameraX finished writing.
        // Keep the reserved output for the existing recovery flow.
        if (writeFailed) {
            newPhotoFailed = true
            importDiagnostic = "CAMERA_CAPTURE / BUILT_IN_WRITE_FAILED"
        }
        refreshImports()
    }

    var builtInCameraReview by mutableStateOf(false)
        private set

    fun cameraResult(
        id: PhotoId, success: Boolean, mode: CameraResultMode, builtIn: Boolean,
        writerNeverStarted: Boolean = false,
    ) {
        require(!writerNeverStarted || (builtIn && !success))
        val series = cameraSeries?.takeIf { it.matches(id) }
        if (series != null && (!success || (series.camera == PhotoCamera.CRAFTPLAN) != builtIn)) {
            stopCameraSeries()
        }
        try {
            revokeCameraOutput(getApplication(), id)
        } catch (error: Exception) {
            if (series != null) stopCameraSeries()
            reportCameraError(error)
            refreshImports()
            return
        }
        if (!success) {
            runImport(StoragePhase.CAMERA_CAPTURE) {
                withContext(Dispatchers.IO) { storage.imports.finishCanceledCapture(id, writerNeverStarted) }
            }
        } else if (cameraPreviewId == null && importCandidate == null) {
            loadCameraResult(id, if (series != null) CameraResultMode.CRAFTPLAN_PREVIEW else mode,
                fresh = true, builtIn = builtIn)
        }
    }

    fun previewCapture(id: PhotoId) = loadCameraResult(id, CameraResultMode.CRAFTPLAN_PREVIEW)

    private fun loadCameraResult(id: PhotoId, mode: CameraResultMode, fresh: Boolean = false, builtIn: Boolean = false) {
        if (captureInFlight == id) return
        val timing = diagnostics.beginPhotoImportTiming()
        val shutterTrial = cameraShutterTrialFor(builtIn && fresh)
        runImport(StoragePhase.CAMERA_CAPTURE, timing = timing) {
            cameraReviewHidden = mode == CameraResultMode.DIRECT_AFTER_SUCCESS
            try {
                clearImportPreview()
                cameraPreviewId = id
                builtInCameraReview = builtIn
                try {
                    val candidate = shutterTrial.measureStage(CameraShutterStage.STAGING) {
                        withContext(Dispatchers.IO) {
                            revokeCameraOutput(getApplication(), id)
                            storage.imports.stageCapture(id)
                        }
                    }
                    shutterTrial.measureStage(CameraShutterStage.PREVIEW_MODEL) {
                        loadPreview(candidate, completedCamera = fresh, timing = timing)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (fresh) {
                        if (cameraSeries?.matches(id) == true) stopCameraSeries()
                        // This was a new addition, not a save of an accepted photo.
                        // Preserve uncertain sources on disk without requiring technical inspection.
                        clearImportPreview()
                        newPhotoFailed = true
                    } else if (!newPhotoFailed) {
                        captureSources = withContext(Dispatchers.IO) { storage.imports.captureSources(id) }
                    }
                    throw error
                }
                val preview = checkNotNull(importPreview)
                if (mode.confirmsAutomatically(resultSucceeded = true, sourceDamaged = preview.sourceDamaged)) {
                    withEditorAccess {
                        saveConfirmedPreview(preview, PhotoConfirmation.AUTOMATIC, source = null, timing = timing)
                    }
                }
            } finally {
                // In direct mode never flash a second photo preview while saving.
                // A failed or damaged result retains the normal explicit review.
                cameraReviewHidden = false
            }
        }
    }

    fun showConfirmedRecovery(id: PhotoId) {
        if (id == captureInFlight) return
        runImport(StoragePhase.OPEN) {
            clearImportPreview()
            cameraPreviewId = id
            recoveringConfirmedPhoto = true
            captureSources = withContext(Dispatchers.IO) { storage.imports.captureSources(id) }
        }
    }

    fun openConfirmedRecovery() {
        val id = cameraPreviewId ?: return
        if (!recoveringConfirmedPhoto || id == captureInFlight) return
        runImport(StoragePhase.OPEN) {
            withEditorAccess {
                val (document, bitmap) = withContext(Dispatchers.IO) {
                    revokeCameraOutput(getApplication(), id)
                    val verified = storage.imports.recoverConfirmed(id)
                    verified to decodePhoto(verified.photoBytes, verified.snapshot.photo)
                }
                clearImportPreview()
                failedPhotoRecovery = null
                storageDiagnostic = null
                enterEditor(document, bitmap)
            }
        }
    }

    fun previewCaptureSource(source: CaptureSource) {
        if (source.photoId != cameraPreviewId || source.photoId == captureInFlight || source !in captureSources) return
        runImport(StoragePhase.IMPORT_PREVIEW) {
            selectedCaptureSource = source
            selectedCaptureDigest = null
            importPreview = null
            importCandidate = null
            val copy = withContext(Dispatchers.IO) {
                if (source is CaptureSource.Camera) revokeCameraOutput(getApplication(), source.photoId)
                storage.imports.readCaptureCopy(source)
            }
            selectedCaptureDigest = copy.candidate.digest
            importPreview = withContext(Dispatchers.IO) { storage.imports.previewCaptureCopy(copy) }
        }
    }

    fun discardSelectedCaptureSource(source: CaptureSource, digest: String) {
        if (source != selectedCaptureSource || digest != selectedCaptureDigest ||
            source.photoId != cameraPreviewId || source.photoId == captureInFlight) return
        runImport(StoragePhase.CAMERA_CAPTURE) {
            captureSources = withContext(Dispatchers.IO) {
                if (source is CaptureSource.Camera) revokeCameraOutput(getApplication(), source.photoId)
                storage.imports.discardCaptureSource(source, digest)
                storage.imports.captureSources(source.photoId)
            }
            selectedCaptureSource = null
            selectedCaptureDigest = null
            importPreview = null
            if (captureSources.isEmpty()) {
                failedPhotoRecovery = null
                clearImportPreview()
            }
        }
    }

    fun previewImport(candidate: ImportCandidate) {
        runImport(StoragePhase.IMPORT_PREVIEW) { loadPreview(candidate) }
    }

    private suspend fun loadPreview(
        candidate: ImportCandidate, newExternalImport: Boolean = false, completedCamera: Boolean = false,
        timing: PhotoImportTiming? = null,
    ) {
        importCandidate = candidate
        importPreview = null
        failedImportDiscardCandidate = null
        val mayReject = !recoveringConfirmedPhoto &&
            confirmationAttempts.none { it.photoId == candidate.photoId } &&
            (cameraPreviewId == null || completedCamera)
        var rejected = false
        val (preview, confirmationExists) = try {
            withContext(Dispatchers.IO) {
                val imports = storage.imports
                val preview = try {
                    imports.preview(candidate, newExternalImport = newExternalImport, timing = timing)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (mayReject) {
                        rejected = imports.rejectInvalidPreview(candidate, error,
                            freshExternal = newExternalImport, completedCamera = completedCamera)
                    }
                    throw error
                }
                preview to timing.measure(PhotoImportDiagnosticStage.CONFIRMATION_EVIDENCE) {
                    imports.hasConfirmationEvidence(candidate.photoId)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (rejected) {
                clearImportPreview()
                newPhotoFailed = true
            } else if (!newExternalImport && cameraPreviewId == null && !recoveringConfirmedPhoto &&
                confirmationAttempts.none { it.photoId == candidate.photoId }
            ) {
                // A failed bitmap is not evidence that a draft is safe to remove.
                // Independently verify the exact stage and absence of protected work.
                val canDiscard = try {
                    withContext(Dispatchers.IO) { storage.imports.canDiscardUnconfirmedImport(candidate) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (canDiscard) failedImportDiscardCandidate = candidate
            }
            throw error
        }
        if (confirmationExists) confirmationAttempts = confirmationAttempts + candidate
        importPreview = preview
    }

    fun deferImport() {
        if (importBusy) return
        stopCameraSeries()
        // Consume the automatic offer before clearing the review. The pending
        // candidate is still available manually and on the next fresh session.
        suppressAutomaticRecovery()
        clearImportPreview()
        importDiagnostic = null
    }

    private fun clearImportPreview() {
        importPreview = null
        importCandidate = null
        failedImportDiscardCandidate = null
        cameraPreviewId = null
        builtInCameraReview = false
        captureSources = emptyList()
        selectedCaptureSource = null
        selectedCaptureDigest = null
        recoveringConfirmedPhoto = false
    }

    fun changeReviewQuality(displayed: ImportCandidate, quality: PhotoQuality) {
        val preview = importPreview?.takeIf { it.candidate == displayed } ?: return
        if (preview.quality == quality || retryingPhotoConfirmation || selectedCaptureSource != null ||
            recoveringConfirmedPhoto || preview.sourceDamaged
        ) return
        runImport(StoragePhase.IMPORT_STAGE) {
            try {
                withContext(Dispatchers.IO) { storage.imports.updateQuality(displayed, quality) }
                importPreview = preview.copy(quality = quality)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Rename can succeed before the directory acknowledgement fails. Stop offering
                // save and retake with the old selection until the effective choice is verified.
                importPreview = null
                val effective = try {
                    withContext(Dispatchers.IO) { storage.imports.captureQuality(displayed.photoId) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (effective != null) importPreview = preview.copy(quality = effective)
                throw error
            }
        }
    }

    fun confirmImport(
        displayed: ImportCandidate, confirmation: PhotoConfirmation, continueSeries: Boolean = true,
    ) {
        if (importBusy || openingPhoto || photo != null) return
        val preview = importPreview?.takeIf { it.candidate == displayed && !it.sourceDamaged } ?: return
        require(confirmation != PhotoConfirmation.AUTOMATIC)
        val source = selectedCaptureSource
        val timing = diagnostics.beginPhotoImportTiming()
        val series = cameraSeries?.takeIf { seriesCameraReview && it.matches(displayed.photoId) }
        val continueAfterSave = series?.saveIntent(displayed.photoId, continueSeries, retryingPhotoConfirmation)
            ?: continueSeries
        var savedForSeries = false
        runImport(StoragePhase.REVISION_CONFIRM, after = {
            if (savedForSeries && series != null && series === cameraSeries) {
                if (continueAfterSave && importDiagnostic == null && series.confirm(displayed.photoId)) readySeries = series
                else stopCameraSeries()
            }
        }, timing = timing) {
            withEditorAccess { saveConfirmedPreview(preview, confirmation, source, timing, series != null) }
            savedForSeries = series != null
        }
    }

    private suspend fun saveConfirmedPreview(
        preview: ImportPreview, confirmation: PhotoConfirmation, source: CaptureSource?, timing: PhotoImportTiming?,
        stayOnHome: Boolean = false,
    ) {
        confirmationAttempts = confirmationAttempts + preview.candidate
        val shutterTrial = cameraShutterTrialFor(builtInCameraReview)
        val (document, bitmap) = try {
            withContext(Dispatchers.IO) {
                val saved = shutterTrial.measureStage(CameraShutterStage.VERIFIED_CONFIRMATION) {
                    val result = timing.measure(PhotoImportDiagnosticStage.CONFIRM_TOTAL) {
                        storage.imports.confirmPreview(preview, confirmation, source, timing)
                    }
                    val stored = result.snapshot.photo
                    check(stored.id == preview.candidate.photoId && stored.quality == preview.quality.storedName &&
                        (stored.sourceSha256 ?: stored.sha256) == preview.candidate.digest)
                    check(!result.recovered && result.version.revisionId != null)
                    result
                }
                val stored = saved.snapshot.photo
                // A previously decoded bitmap is reusable only if it represents these same verified bytes.
                val image = if (stayOnHome) null
                    else if (stored == preview.photo) preview.bitmap else decodePhoto(saved.photoBytes, stored)
                saved to image
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val evidence = try {
                withContext(Dispatchers.IO) { storage.imports.hasConfirmationEvidence(preview.candidate.photoId) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                true
            }
            if (!evidence) confirmationAttempts = confirmationAttempts - preview.candidate
            throw error
        }
        confirmationAttempts = confirmationAttempts - preview.candidate
        diagnostics.photoPublication(timing, document.snapshot.photo)
        clearImportPreview()
        if (!stayOnHome) enterEditor(document, checkNotNull(bitmap))
    }

    fun discardImport(candidate: ImportCandidate) {
        if (candidate != importCandidate || recoveringConfirmedPhoto || retryingPhotoConfirmation) return
        val capture = cameraPreviewId
        if (capture != null && !ordinaryCameraReview) return
        if (capture == null && importPreview == null && !canDiscardFailedImport) return
        if (capture != null && cameraSeries?.matches(capture) == true && !importBusy) stopCameraSeries()
        runImport(if (capture == null) StoragePhase.IMPORT_STAGE else StoragePhase.CAMERA_CAPTURE) {
            withContext(Dispatchers.IO) {
                if (capture != null) {
                    revokeCameraOutput(getApplication(), capture)
                    storage.imports.rejectCapture(candidate)
                } else storage.imports.discard(candidate)
            }
            clearImportPreview()
        }
    }

    private fun runImport(
        phase: StoragePhase, after: () -> Unit = {}, timing: PhotoImportTiming? = null,
        action: suspend () -> Unit,
    ) {
        if (importBusy || openingPhoto || photo != null || portableBackup.busy) return
        val refresh = importRefresh
        refresh?.cancel()
        importBusy = true
        importDiagnostic = null
        newPhotoFailed = false
        viewModelScope.launch {
            var completed = false
            try {
                // A canceled startup scan may still be leaving a blocking filesystem call.
                // Wait before creating a new camera output it could otherwise discover.
                timing.measure(PhotoImportDiagnosticStage.REFRESH_WAIT) { refresh?.join() }
                action()
                completed = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                importDiagnostic = storageFailureCode(error, phase)
            } finally {
                var listCompleted = false
                try {
                    timing.measure(PhotoImportDiagnosticStage.LIST_REFRESH) { readPhotoList() }
                    listCompleted = true
                } catch (error: CancellationException) {
                    diagnostics.photoListStage(PhotoListDiagnosticStage.REFRESH_CANCELED)
                    throw error
                } catch (error: Exception) {
                    photoListStatus = PhotoListStatus.FAILED
                    diagnostics.photoListStage(PhotoListDiagnosticStage.REFRESH_FAILED)
                    if (importDiagnostic == null) importDiagnostic = storageFailureCode(error, StoragePhase.OPEN)
                } finally {
                    importBusy = false
                    diagnostics.finishPhotoImportTiming(timing, completed && listCompleted)
                }
            }
            after()
        }
    }

    fun closePhoto() {
        clearToolbarHint()
        check(saveJob?.isActive != true)
        stressSession.cancelStressGeneration()
        stressSession.resetTestOverlay()
        stopDiagnostics()
        diagnosticGripBounds = null
        diagnosticSharedGripBounds = null
        retainedHistoryVersion = autosave?.confirmedVersion?.takeUnless { hasUnsavedChanges }
        if (retainedHistoryVersion == null) history = DimensionHistory()
        autosave = null
        gestureEditing = false
        photo = null
        currentPhoto = null
        releaseEditorAccess()
        diagnosticSession.resetTextMode(photoOpen = false)
        clearTestAppearances()
        storageDiagnostic = null
        scene = DimensionScene()
        refreshTestProbeSession()
    }

    fun editGesture(active: Boolean) {
        if (active && !gestureEditing) autosave?.beginEdit()
        gestureEditing = active
    }

    private fun queueCompletedChange() {
        val session = autosave ?: return
        session.finishedEdit(DocumentSnapshot(scene.dimensions, showNotes, checkNotNull(currentPhoto)))
        if (storageStatus == DocumentSaveStatus.SAVED || storageStatus == DocumentSaveStatus.SAVING ||
            session.hasCorrectedSnapshot
        ) {
            retrySave()
        }
    }

    fun retrySave() {
        val session = autosave ?: return
        if (!session.hasPendingChanges || saveJob?.isActive == true) return
        storageStatus = DocumentSaveStatus.SAVING
        storageDiagnostic = null
        saveJob = viewModelScope.launch {
            try {
                recordProductDiagnostic(ProductEditorDiagnosticBuffer.Event.SAVE_STARTED)
                while (true) {
                    val request = session.nextRequest() ?: break
                    try {
                        val ack = withContext(Dispatchers.IO) {
                            if (request.snapshot.photo.id == PhotoId.SYNTHETIC_WORKBENCH) syntheticRepository.save(request)
                            else storage.imports.save(request)
                        }
                        if (!session.acknowledge(ack)) {
                            throw UncertainDocumentSave(StorageFailure(StoragePhase.ACK,
                                IllegalStateException("Unexpected revision acknowledgement")))
                        }
                    } catch (error: Exception) {
                        if (session.recordFailure(request, error)) continue
                        throw error
                    }
                }
                storageStatus = DocumentSaveStatus.SAVED
                recordProductDiagnostic(ProductEditorDiagnosticBuffer.Event.SAVE_CONFIRMED)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                storageDiagnostic = storageFailureCode(error, StoragePhase.ACK)
                storageStatus = session.failureStatus ?: DocumentSaveStatus.FAILED
                recordProductDiagnostic(ProductEditorDiagnosticBuffer.Event.SAVE_FAILED)
            }
        }
    }

    private var currentScene by mutableStateOf(DimensionScene())
    var scene: DimensionScene
        get() = currentScene
        set(next) {
            val previous = currentScene
            currentScene = next
            if (previous.tool != next.tool) diagnostics.action(
                DiagnosticAction.TOOL, DiagnosticResult.APPLIED, detail = next.tool.ordinal,
            )
            if (previous.dimensions.size != next.dimensions.size) diagnostics.action(
                DiagnosticAction.SCENE, DiagnosticResult.APPLIED, detail = next.dimensions.size,
            )
        }
    var history by mutableStateOf(DimensionHistory())
        private set
    var productDiagnosticsEnabled by mutableStateOf(false)
        private set
    var productDiagnosticsRecording by mutableStateOf(false)
        private set
    var productDiagnosticsFaulted by mutableStateOf(false)
        private set

    fun updateProductDiagnosticsEnabled(enabled: Boolean) {
        productDiagnostics.setEnabled(enabled)
        productDiagnosticsEnabled = productDiagnostics.enabled
        refreshProductDiagnosticStatus()
    }

    fun setProductDiagnosticsForeground(active: Boolean) {
        productDiagnostics.setForeground(active)
        refreshProductDiagnosticStatus()
    }

    fun setProductDiagnosticsEditorVisible(visible: Boolean) {
        productDiagnostics.setEditorVisible(visible)
        refreshProductDiagnosticStatus()
    }

    internal fun captureProductDiagnostics() = productDiagnostics.capture()

    internal fun recordProductLateFrame(
        event: ProductEditorDiagnosticBuffer.Event,
        atNanos: Long,
        timing: ProductEditorDiagnosticBuffer.FrameTiming,
    ) {
        if (!productDiagnosticsRecording) return
        productDiagnostics.record(event, atNanos, timing)
        if (productDiagnostics.faulted) refreshProductDiagnosticStatus()
    }

    private fun recordProductDiagnostic(event: ProductEditorDiagnosticBuffer.Event) {
        if (!productDiagnosticsRecording) return
        productDiagnostics.record(event)
        if (productDiagnostics.faulted) refreshProductDiagnosticStatus()
    }

    private fun refreshProductDiagnosticStatus() {
        productDiagnosticsRecording = productDiagnostics.recording
        productDiagnosticsFaulted = productDiagnostics.faulted
    }

    val diagnosticSession = EditorDiagnosticSession()
    val diagnostics get() = diagnosticSession.diagnostics
    val dimensionTextMode get() = diagnosticSession.dimensionTextMode
    val msdfTextRange get() = diagnosticSession.msdfTextRange
    val editorZoomLimit get() = diagnosticSession.editorZoomLimit
    val diagnosticsEnabled get() = diagnosticSession.diagnosticsEnabled
    val diagnosticsRecording get() = diagnosticSession.diagnosticsRecording
    var diagnosticGripBounds: DiagnosticGripBounds?
        get() = diagnosticSession.diagnosticGripBounds
        set(value) { diagnosticSession.diagnosticGripBounds = value }
    var diagnosticSharedGripBounds: DiagnosticGripBounds?
        get() = diagnosticSession.diagnosticSharedGripBounds
        set(value) { diagnosticSession.diagnosticSharedGripBounds = value }

    fun probeContext() = EditorProbeContext(
        currentPhoto?.id?.takeIf { photo != null }, scene.dimensions.size + testOverlay.size,
    )

    fun refreshTestProbeSession() = diagnosticSession.refreshTestProbeSession(probeContext())

    fun setTestProbeForeground(active: Boolean) = diagnosticSession.setTestProbeForeground(active, probeContext())

    fun stopDiagnostics() = diagnosticSession.stopDiagnostics()

    val stressSession = EditorStressSession(viewModelScope, diagnostics)
    val testOverlay get() = stressSession.testOverlay

    val inkController = InkDraftController(viewModelScope)
    var valueDraft by mutableStateOf<DimensionValueDraft?>(null)
    var showNotes by mutableStateOf(true)
    val toolbarExpanded get() = editorPreferences.toolbarExpanded
    val toolbarExtraExpanded get() = editorPreferences.toolbarExtraExpanded
    var fitRequest by mutableStateOf(0)
        private set
    val dimensionsRequireSelection get() = editorPreferences.dimensionsRequireSelection
    val toolbarLayout get() = editorPreferences.toolbarLayout
    val cameraPreviewEnabled get() = editorPreferences.cameraPreviewEnabled
    val toolbarHintsEnabled get() = editorPreferences.toolbarHintsEnabled
    var toolbarHint by mutableStateOf<Int?>(null)
        private set
    private var toolbarHintJob: Job? = null
    val labelsLocked get() = editorPreferences.labelsLocked
    val statusBarSettings get() = editorPreferences.statusBarSettings
    val dimensionAppearance get() = editorPreferences.dimensionAppearance
    var dimensionTestAppearances by mutableStateOf(DimensionTestAppearances())
        private set

    fun updateTestAppearance(id: UUID, value: DimensionAppearance?) {
        val dimension = scene.find(id) ?: return
        if (currentPhoto?.id != dimension.photoId || autosave == null) return
        dimensionTestAppearances = if (value == null) {
            dimensionTestAppearances.withoutOverride(dimension)
        } else {
            dimensionTestAppearances.withOverride(dimension, value)
        }
    }

    fun clearTestAppearances() {
        dimensionTestAppearances = DimensionTestAppearances()
    }
    suspend fun loadOrganizationPhotoPreview(id: PhotoId): Bitmap? = withContext(Dispatchers.IO) {
        storage.imports.loadOrganizationPhotoPreview(id)
    }

    val organizationViewMode get() = editorPreferences.organizationViewMode
    fun chooseOrganizationViewMode(mode: OrganizationViewMode) = editorPreferences.chooseOrganizationViewMode(mode)
    val organizationThumbnails = OrganizationThumbnails { id -> storage.imports.loadOrganizationThumbnail(id) }
    val organizationTrashThumbnails = OrganizationThumbnails { id ->
        if (treeTrashEnabled) storage.imports.loadOrganizationTrashThumbnail(id) else null
    }

    val photoQualityPreferences get() = editorPreferences.photoQualityPreferences
    var oneShotCameraQuality by mutableStateOf<PhotoQuality?>(null)
    val photoCamera get() = editorPreferences.photoCamera

    fun choosePhotoCamera(camera: PhotoCamera) = editorPreferences.choosePhotoCamera(camera)

    fun setDefaultPhotoQuality(forCamera: Boolean, quality: PhotoQuality) = editorPreferences.setDefaultPhotoQuality(forCamera, quality)

    fun restorePreferences(source: SharedPreferences) {
        editorPreferences.restore(source) { diagnosticSession.restorePreferences(source, probeContext()) }
    }

    fun moveToolbarIcon(icon: ToolbarIcon, drop: ToolbarDrop) = editorPreferences.moveToolbarIcon(icon, drop)

    fun resetToolbarLayout() = editorPreferences.resetToolbarLayout()

    fun updateCameraPreviewEnabled(enabled: Boolean) = editorPreferences.updateCameraPreviewEnabled(enabled)

    fun updateToolbarHintsEnabled(enabled: Boolean) {
        editorPreferences.updateToolbarHintsEnabled(enabled)
        if (!enabled) clearToolbarHint()
    }

    fun clearToolbarHint() {
        toolbarHintJob?.cancel()
        toolbarHintJob = null
        toolbarHint = null
    }

    fun showToolbarHint(label: Int) {
        if (!toolbarHintsEnabled) return
        toolbarHintJob?.cancel()
        toolbarHint = label
        toolbarHintJob = viewModelScope.launch {
            delay(3_000)
            toolbarHint = null
            toolbarHintJob = null
        }
    }

    fun updateDimensionsRequireSelection(enabled: Boolean) = editorPreferences.updateDimensionsRequireSelection(enabled)

    fun updateDimensionAppearance(value: DimensionAppearance) = editorPreferences.updateDimensionAppearance(value)

    fun setStatusBarHidden(portrait: Boolean, hidden: Boolean) = editorPreferences.setStatusBarHidden(portrait, hidden)

    private fun recordToolbarState() {
        diagnostics.action(
            DiagnosticAction.TOOLBAR, DiagnosticResult.APPLIED,
            detail = (if (toolbarExpanded) 1 else 0) + (if (toolbarExtraExpanded) 2 else 0),
        )
    }

    fun applyToolbarHorizontalDrag(delta: Float, threshold: Float) {
        val (expanded, extraExpanded) = toolbarHorizontalExpansionAfterDrag(
            toolbarExpanded, toolbarExtraExpanded, delta, threshold,
        )
        editorPreferences.setToolbarExpansion(expanded, extraExpanded, ::recordToolbarState)
    }

    fun setToolbarExtraExpansion(expanded: Boolean) =
        editorPreferences.setToolbarExtraExpansion(expanded, ::recordToolbarState)

    fun requestFit() {
        fitRequest++
        diagnostics.action(DiagnosticAction.FIT, DiagnosticResult.APPLIED)
    }

    fun toggleNotes() {
        showNotes = !showNotes
        queueCompletedChange()
        diagnostics.action(DiagnosticAction.NOTES, DiagnosticResult.APPLIED, detail = if (showNotes) 1 else 0)
    }

    fun deleteSelected() {
        val deleted = scene.selectedId ?: return
        applyDimensionChange(scene.deleteSelected())
        diagnostics.action(DiagnosticAction.DELETE, DiagnosticResult.APPLIED, deleted)
    }

    fun toggleLabelLock() {
        editorPreferences.toggleLabelLock {
            diagnostics.action(DiagnosticAction.LABEL_LOCK, DiagnosticResult.APPLIED, detail = if (labelsLocked) 1 else 0)
        }
    }

    fun applyDimensionChange(next: DimensionScene): Boolean {
        if (autosave == null) return false
        val previousHistory = history
        history = history.record(scene, next)
        scene = next
        val changed = history !== previousHistory
        if (changed) {
            queueCompletedChange()
            recordProductDiagnostic(ProductEditorDiagnosticBuffer.Event.DIMENSION_CHANGED)
        }
        return changed
    }

    fun undo() {
        val (previous, nextHistory) = history.undo(scene) ?: return
        scene = previous
        history = nextHistory
        queueCompletedChange()
        diagnostics.action(DiagnosticAction.UNDO, DiagnosticResult.APPLIED)
        recordProductDiagnostic(ProductEditorDiagnosticBuffer.Event.UNDO_APPLIED)
    }

    fun redo() {
        val (next, nextHistory) = history.redo(scene) ?: return
        scene = next
        history = nextHistory
        queueCompletedChange()
        diagnostics.action(DiagnosticAction.REDO, DiagnosticResult.APPLIED)
        recordProductDiagnostic(ProductEditorDiagnosticBuffer.Event.REDO_APPLIED)
    }

    fun openValue(dimension: PhotoDimension) {
        val current = scene.find(dimension.id)
        val opened = autosave != null && current == dimension &&
            valueDraft == null && !inkController.hasPendingInput
        if (opened) {
            autosave?.beginEdit()
            valueDraft = DimensionValueDraft(checkNotNull(current))
        }
        diagnostics.action(DiagnosticAction.OPEN_VALUE, if (opened) DiagnosticResult.APPLIED else DiagnosticResult.REJECTED, dimension.id)
    }

    fun confirmValue(): Boolean {
        if (inkController.hasPendingInput) return false
        val draft = valueDraft ?: return false
        val current = scene.find(draft.targetId) ?: return false
        val confirmed = draft.confirm(current) ?: run {
            diagnostics.action(DiagnosticAction.COMMIT_VALUE, DiagnosticResult.REJECTED, current.id)
            return false
        }
        diagnostics.action(
            DiagnosticAction.COMMIT_VALUE,
            if (confirmed == current) DiagnosticResult.UNCHANGED else DiagnosticResult.APPLIED,
            current.id,
        )
        applyDimensionChange(scene.edit(current, confirmed))
        valueDraft = null
        return true
    }
}
