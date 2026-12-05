package cz.craftplan.app

import android.content.Context
import android.content.SharedPreferences
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import android.text.format.Formatter
import java.util.UUID
import java.util.Date
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val VERIFIED_BACKUP_KEY = "last_verified_save"

private class BackupCopyRecoveryFailed(cause: Exception) : IllegalStateException(cause)

/** UI state stays with the editor ViewModel while a system picker is open.
 * Until Android UI/restore QA passes, it is reachable only from test settings. */
internal class PortableBackupUiState(
    context: Context,
    private val scope: CoroutineScope,
    private val backupStore: () -> PortableBackupStore,
    private val mayStart: () -> Boolean,
    private val pausePhotoRefresh: suspend () -> Unit,
    private val operationEnded: (restoreAttempt: Boolean) -> Unit,
    private val wideCandidate: Boolean = false,
    private val startupGate: () -> PortableBackupStartup? = { null },
    private val trashOptionsOverride: SharedPreferences? = null,
    val hasCopyOption: Boolean = false,
    private val copyCheckpointOverride: PortableBackupCopyAttempt? = null,
    val newOperationsEnabled: Boolean = true,
    private val reviewOnly: Boolean = false,
    private val builtInBackupReview: Boolean = false,
    private val shareEnabled: Boolean = true,
) {
    private val documents = PortableBackupAndroidDocuments(context.applicationContext)
    private var archive: PreparedSettingsBackup? = null
    private val summaryPreferences = context.applicationContext.getSharedPreferences(
        "portable_backup_verified_save", Context.MODE_PRIVATE,
    )
    var lastVerifiedBackup by mutableStateOf(
        VerifiedBackupSummary.decode(summaryPreferences.all[VERIFIED_BACKUP_KEY] as? String),
    )
        private set
    var saveProgress by mutableStateOf<MutableStateFlow<BackupSaveProgress?>?>(null)
        private set
    val hasTrashOption: Boolean get() = wideCandidate && newOperationsEnabled
    init {
        require(!reviewOnly || (!newOperationsEnabled && !hasCopyOption && !wideCandidate))
    }
    val hasCopyReview: Boolean get() = hasCopyOption || (wideCandidate && !newOperationsEnabled) || reviewOnly || builtInBackupReview
    val settingsLabel: Int get() = if (newOperationsEnabled) R.string.backup_settings else R.string.backup_recovery_results
    private val backupPreferences = if (wideCandidate)
        trashOptionsOverride ?: context.applicationContext.getSharedPreferences("portable_backup_options", Context.MODE_PRIVATE)
    else null
    var includeTrash by mutableStateOf(backupPreferences?.getBoolean("include_trash", true) ?: true)
        private set
    var savingTrashChoice by mutableStateOf(false)
        private set

    fun changeTrashChoice(include: Boolean) {
        if (!newOperationsEnabled) return
        val preferences = backupPreferences ?: return
        if (include == includeTrash || busy || pickerOpen || prepared || savingTrashChoice || recoveryBlocked) return
        savingTrashChoice = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    preferences.edit().putBoolean("include_trash", include).commit()
                }
                if (saved) {
                    includeTrash = include
                    if (notice == R.string.backup_trash_option_save_failed) notice = null
                } else notice = R.string.backup_trash_option_save_failed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notice = R.string.backup_trash_option_save_failed
            } finally {
                savingTrashChoice = false
            }
        }
    }
    var restoreControl by mutableStateOf<PortableBackupRestoreControl?>(null)
        private set

    fun cancelRestore() { restoreControl?.requestCancellation() }
    var prepared by mutableStateOf(false)
        private set
    var canSharePrepared by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var pickerOpen by mutableStateOf(false)
        private set
    var notice by mutableStateOf<Int?>(null)
        private set
    var chooser by mutableStateOf<Intent?>(null)
        private set

    fun prepare() {
        if (!newOperationsEnabled) return
        if (archive != null || savingTrashChoice) return
        val withTrash = includeTrash
        start(R.string.backup_working_prepare) {
            var generated: PreparedSettingsBackup? = null
            try {
                val shareable = withContext(Dispatchers.IO) {
                    val staged = backupStore().exportForSettings(
                        wideCandidate, withTrash, wideCandidate && documents.canUseOrganizationTrashCandidate,
                    )
                    generated = staged
                    staged.file.length() <= MAX_BACKUP_FILE_BYTES
                }
                archive = generated
                canSharePrepared = shareEnabled && shareable
                prepared = true
                notice = if (!shareEnabled || shareable) R.string.backup_prepared else R.string.backup_share_too_large
            } finally {
                val abandoned = generated?.takeIf { it != archive }
                if (abandoned != null) withContext(NonCancellable + Dispatchers.IO) { abandoned.file.delete() }
            }
        }
    }

    fun openPicker(): Boolean {
        if (!newOperationsEnabled) return false
        if (busy || pickerOpen || savingTrashChoice || recoveryBlocked || !mayStart()) return false
        pickerOpen = true
        return true
    }

    fun pickerEnded() { pickerOpen = false }

    fun saveSelected(uri: Uri?) {
        pickerEnded()
        if (!newOperationsEnabled || uri == null) return
        val source = archive ?: run {
            notice = R.string.backup_operation_failed
            return
        }
        start(R.string.backup_working_save) {
            val progress = MutableStateFlow<BackupSaveProgress?>(null)
            saveProgress = progress
            try {
                val receipt = documents.saveWithProgress(source.file, uri, wideCandidate) {
                    progress.value = it
                }
                val summary = VerifiedBackupSummary(
                    System.currentTimeMillis(), receipt.bytes, source.photos, source.includesTrash,
                )
                val recorded = withContext(Dispatchers.IO) {
                    summaryPreferences.edit().putString(VERIFIED_BACKUP_KEY, summary.encode()).commit()
                }
                if (recorded) lastVerifiedBackup = summary
                notice = if (recorded) R.string.backup_saved_verified else R.string.backup_summary_write_failed
            } finally {
                saveProgress = null
            }
        }
    }

    fun prepareShare(title: String) {
        if (!newOperationsEnabled) return
        val source = archive ?: return
        if (!canSharePrepared) return
        start(R.string.backup_working_save) {
            chooser = documents.prepareShareChooser(source.file, title)
            notice = R.string.backup_share_waiting
        }
    }

    fun consumeChooser(): Intent? = chooser.also { chooser = null }

    var recoveryBlocked by mutableStateOf(false)
        private set
    var recoveryRetrying by mutableStateOf(false)
        private set

    fun retryBlockedRecovery() {
        if (!recoveryBlocked || recoveryRetrying) return
        recoveryRetrying = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { checkNotNull(startupGate()).ensureReady() }
                recoveryBlocked = false
                busy = false
                operationEnded(true)
                checkPreviousCopy()
                checkPreviousDirectRestore()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep all project mutations gated until the situation is understood.
            } finally {
                recoveryRetrying = false
            }
        }
    }

    val hasDirectRestoreReceipt: Boolean get() =
        reviewOnly || (wideCandidate && documents.canRecordDirectRestoreOutcome)
    var directRestoreResult by mutableStateOf<BackupDirectRestoreReceipt?>(null)
        private set
    var directRestoreChecking by mutableStateOf(false)
        private set
    private var directRestoreChecked by mutableStateOf(false)
    val needsDirectRestoreReview: Boolean
        get() = hasDirectRestoreReceipt && !directRestoreChecked
    val canOpenDirectRestore: Boolean
        get() = newOperationsEnabled && !needsDirectRestoreReview && !directRestoreChecking && directRestoreResult == null

    fun openDirectRestorePicker(): Boolean = canOpenDirectRestore && openPicker()

    fun checkPreviousDirectRestore() = updateDirectRestoreResult(acknowledge = null)

    fun acknowledgePreviousDirectRestore() {
        val expected = directRestoreResult ?: return
        updateDirectRestoreResult(acknowledge = expected)
    }

    private fun updateDirectRestoreResult(acknowledge: BackupDirectRestoreReceipt?) {
        if (!hasDirectRestoreReceipt || directRestoreChecking || busy || pickerOpen || recoveryBlocked) return
        directRestoreChecking = true
        directRestoreChecked = false
        scope.launch {
            try {
                directRestoreResult = withContext(Dispatchers.IO) {
                    checkNotNull(startupGate()).duringRestore {
                        val store = backupStore()
                        if (acknowledge != null) {
                            store.acknowledgeDirectRestore(acknowledge)
                            null
                        } else store.directRestoreResult()
                    }
                }
                directRestoreChecked = true
                if (acknowledge != null || notice == R.string.backup_direct_restore_check_failed ||
                    (directRestoreResult?.committed == 1 && notice == R.string.backup_restore_uncertain)) {
                    notice = null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: BackupDirectRestoreNeedsReview) {
                // A stale or damaged receipt is not a storage recovery success.
                directRestoreResult = null
                notice = R.string.backup_direct_restore_check_failed
            } catch (_: Exception) {
                directRestoreResult = null
                // Keep the original write safety stop if journal or storage
                // could not be reconciled, rather than importing a second time.
                recoveryBlocked = true
                busy = true
            } finally { directRestoreChecking = false }
        }
    }

    private val copyCheckpoint by lazy {
        check(hasCopyReview && (reviewOnly || builtInBackupReview || context.portableBackupTrialEnabled()))
        copyCheckpointOverride ?: PortableBackupCopyAttempt(context.applicationContext.filesDir, ::syncPrivateDirectory)
    }
    private var copyCandidate: PortableBackupPreparedCopy? = null
    var copyPreview by mutableStateOf<PortableBackupCopyPreview?>(null)
        private set
    var copyResult by mutableStateOf<BackupCopyAttemptStatus?>(null)
        private set
    var copyChecked by mutableStateOf(false)
        private set
    var copyChecking by mutableStateOf(false)
        private set

    fun checkPreviousCopy() {
        if (!hasCopyReview || copyChecking || busy) return
        copyChecking = true
        copyChecked = false
        scope.launch {
            try {
                copyResult = withContext(Dispatchers.IO) {
                    checkNotNull(startupGate()).duringRestore {
                        val store = backupStore()
                        try {
                            store.reconcileZip64CandidatePublication()
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            throw BackupCopyRecoveryFailed(error)
                        }
                        copyCheckpoint.status(store::findZip64CopyReceipt)
                    }
                }
                copyChecked = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: BackupCopyRecoveryFailed) {
                recoveryBlocked = true
                busy = true
            } catch (_: Exception) {
                copyResult = null
                notice = R.string.backup_import_copy_needs_review
            } finally { copyChecking = false }
        }
    }

    fun acknowledgePreviousCopy() {
        val expected = copyResult ?: return
        if (!hasCopyReview || copyChecking || busy) return
        copyChecking = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(startupGate()).duringRestore {
                        val current = copyCheckpoint.status(backupStore()::findZip64CopyReceipt)
                        if (current != expected) throw BackupCopyAttemptNeedsReview()
                        copyCheckpoint.acknowledge(expected.attempt)
                    }
                }
                copyResult = null
                notice = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                copyResult = null
                copyChecked = false
                notice = R.string.backup_import_copy_needs_review
            } finally { copyChecking = false }
        }
    }

    fun prepareCopySelected(uri: Uri?) {
        pickerEnded()
        if (uri == null || !newOperationsEnabled || !hasCopyOption || copyCandidate != null) return
        val control = PortableBackupRestoreControl()
        start(R.string.backup_import_copy_preparing, control = control) {
            var opened: PortableBackupPreparedCopy? = null
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(startupGate()).duringRestore {
                        if (copyCheckpoint.read() != null) throw BackupCopyAttemptNeedsReview()
                        opened = documents.prepareZip64CopyFromDocument(backupStore(), uri, control)
                    }
                }
                control.checkpoint()
                val adopted = checkNotNull(opened)
                copyCandidate = adopted
                copyPreview = adopted.preview
                copyChecked = true
                notice = null
            } catch (error: BackupCopyAttemptNeedsReview) {
                // A different open window may have confirmed while the picker
                // was up. Do not keep offering a new import from stale state.
                copyChecked = false
                throw error
            } finally {
                val abandoned = opened?.takeIf { it !== copyCandidate }
                if (abandoned != null) withContext(NonCancellable + Dispatchers.IO) { abandoned.close() }
            }
        }
    }

    fun discardCopyPreview() {
        val abandoned = copyCandidate ?: return
        copyCandidate = null
        copyPreview = null
        // This owns only the disposable private preflight, not a confirmed attempt.
        CoroutineScope(Dispatchers.IO).launch { abandoned.close() }
    }

    fun confirmCopy() {
        val candidate = copyCandidate ?: return
        if (!newOperationsEnabled || !hasCopyOption || !copyChecked || copyResult != null || busy || copyChecking ||
            pickerOpen || recoveryBlocked || !mayStart()) return
        start(R.string.backup_restore_finalizing, refresh = true) {
            copyCandidate = null
            copyPreview = null
            try {
                val attempt = BackupCopyAttempt(UUID.randomUUID(), candidate.archiveSha256)
                copyChecked = false
                val (result, publicationError) = withContext(Dispatchers.IO) {
                    checkNotNull(startupGate()).duringRestore {
                        val store = backupStore()
                        copyCheckpoint.persist(attempt)
                        val publicationError = try {
                            store.publishZip64CopyCandidate(attempt.id, candidate)
                            null
                        } catch (cancelled: CancellationException) {
                            withContext(NonCancellable) {
                                try {
                                    store.reconcileZip64CandidatePublication()
                                } catch (error: Exception) {
                                    throw BackupCopyRecoveryFailed(error)
                                }
                            }
                            // The next UI reads the checkpoint, it does not replay the copy.
                            throw cancelled
                        } catch (error: Exception) {
                            error
                        }
                        val stored = try {
                            copyCheckpoint.status(store::findZip64CopyReceipt)
                                ?: throw BackupCopyAttemptNeedsReview()
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            throw BackupCopyRecoveryFailed(error)
                        }
                        stored to publicationError
                    }
                }
                copyResult = result
                copyChecked = true
                notice = null
                if (result.receipt == null && publicationError != null &&
                    publicationError !is BackupPublicationUncertain) throw publicationError
            } catch (error: BackupCopyRecoveryFailed) {
                recoveryBlocked = true
                throw error
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { candidate.close() }
            }
        }
    }

    val canConfirmDirectRestore: Boolean
        get() = canOpenDirectRestore && !busy && !pickerOpen && !recoveryBlocked

    fun restoreSelected(uri: Uri): Boolean {
        if (!canConfirmDirectRestore) return false
        val control = PortableBackupRestoreControl()
        return start(R.string.backup_working_restore, refresh = true, control = control,
            checkDirectOutcome = hasDirectRestoreReceipt) {
            if (wideCandidate) {
                val startup = withContext(Dispatchers.IO) { checkNotNull(startupGate()) }
                startup.duringRestore { restoreSelectedDocument(uri, control) }
            } else restoreSelectedDocument(uri, control)
        }
    }

    private suspend fun restoreSelectedDocument(uri: Uri, control: PortableBackupRestoreControl) {
        var openedStore: PortableBackupStore? = null
        var restored = false
        try {
            control.checkpoint()
            val store = withContext(Dispatchers.IO) { backupStore() }
            openedStore = store
            control.checkpoint()
            val cut = if (documents.canUseOrganizationTrashCandidate && wideCandidate)
                documents.restoreOrganizationTrashCandidateFromDocument(store, uri, control,
                    recordOutcome = hasDirectRestoreReceipt)
            else if (wideCandidate) documents.restoreZip64CandidateFromDocument(store, uri, control)
                else documents.restoreFromDocument(store, uri, control)
            restored = true
            releasePrivateStage()
            notice = if (hasDirectRestoreReceipt) null else if (cut.includesTrash)
                R.string.backup_restored else R.string.backup_restored_without_trash
        } finally {
            // The user can otherwise leave this dialog after a live-process
            // write failure and create unrelated work before restart repair.
            if (wideCandidate && !restored) openedStore?.let { store ->
                recoveryBlocked = !withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        store.reconcileZip64CandidatePublication()
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
            }
        }
    }

    fun reportPickerError() {
        pickerEnded()
        notice = R.string.backup_picker_failed
    }

    fun dismiss(): Boolean {
        if (busy || pickerOpen || savingTrashChoice || copyChecking || copyPreview != null) return false
        releasePrivateStage()
        notice = null
        chooser = null
        return true
    }

    private fun releasePrivateStage() {
        val old = archive
        archive = null
        prepared = false
        canSharePrepared = false
        if (old != null) scope.launch(Dispatchers.IO) { old.file.delete() }
    }

    private fun start(
        working: Int, refresh: Boolean = false, control: PortableBackupRestoreControl? = null,
        checkDirectOutcome: Boolean = false, action: suspend () -> Unit,
    ): Boolean {
        if (busy || pickerOpen || directRestoreChecking || recoveryBlocked || !mayStart()) {
            notice = R.string.backup_workspace_busy
            return false
        }
        busy = true
        restoreControl = control
        notice = working
        scope.launch {
            try {
                pausePhotoRefresh()
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                notice = when (error) {
                    is BackupRestoreCancelled -> R.string.backup_restore_cancelled
                    is BackupProviderReadPending -> R.string.backup_provider_read_pending
                    is BackupTargetNotEmpty -> R.string.backup_target_not_empty
                    is BackupCopyTrashCleanupPending -> R.string.backup_import_copy_trash_cleanup_pending
                    is UnsupportedBackupCopy -> when (error.reason) {
                        UnsupportedBackupCopyReason.COPY_PROVENANCE -> R.string.backup_import_copy_has_history
                        UnsupportedBackupCopyReason.ORGANIZATION_TRASH -> R.string.backup_import_copy_has_job_trash
                    }
                    is BackupSourceNeedsReview -> R.string.backup_pending_photos
                    is BackupTrashSelectionConflict -> R.string.backup_trash_conflict
                    is BackupPublicationUncertain -> R.string.backup_restore_uncertain
                    is BackupDirectRestoreNeedsReview -> R.string.backup_direct_restore_check_failed
                    is BackupCopyAttemptNeedsReview, is BackupCopyRecoveryFailed -> R.string.backup_import_copy_needs_review
                    is BackupArchiveTooLarge -> R.string.backup_archive_too_large
                    is InvalidPortableBackup, is ImportValidationFailure -> R.string.backup_archive_invalid
                    is BackupHandoffUnverified -> R.string.backup_copy_unverified
                    is BackupShareCacheLimit -> R.string.backup_share_cache_full
                    is PhotoSpaceUnavailable -> R.string.backup_no_space
                    else -> when {
                        storageFailureCode(error, StoragePhase.IMPORT_STAGE).endsWith(" / NO_SPACE") ->
                            R.string.backup_no_space
                        working == R.string.backup_working_save -> R.string.backup_copy_unverified
                        else -> R.string.backup_operation_failed
                    }
                }
            } finally {
                restoreControl = null
                // Keep the existing command-side busy guards active even before
                // Compose has hidden stale controls after a rejected recovery.
                busy = recoveryBlocked
                if (!recoveryBlocked) {
                    operationEnded(refresh)
                    if (checkDirectOutcome) checkPreviousDirectRestore()
                }
            }
        }
        return true
    }
}

@Composable
internal fun PortableBackupDialog(state: PortableBackupUiState, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var candidate by rememberSaveable { mutableStateOf<Uri?>(null) }
    val save = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(PortableBackupAndroidDocuments.ZIP_MIME_TYPE),
        onResult = state::saveSelected,
    )
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        state.pickerEnded()
        candidate = uri
    }
    val copyOpen = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(),
        onResult = state::prepareCopySelected)
    LaunchedEffect(state) {
        state.checkPreviousCopy()
        state.checkPreviousDirectRestore()
    }
    LaunchedEffect(state.chooser) {
        val intent = state.consumeChooser() ?: return@LaunchedEffect
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            state.reportPickerError()
        }
    }
    fun dismiss() {
        if (state.dismiss()) onDismiss()
    }
    val phase = state.restoreControl?.phase?.collectAsState()?.value
    val progress = state.restoreControl?.progress?.collectAsState()?.value
    val saveProgress = state.saveProgress?.collectAsState()?.value
    val currentNotice = when (phase) {
        PortableBackupRestoreControl.Phase.FINALIZING -> R.string.backup_restore_finalizing
        PortableBackupRestoreControl.Phase.STOPPING -> R.string.backup_restore_stopping
        PortableBackupRestoreControl.Phase.PREPARING -> if (progress?.validating == true)
            R.string.backup_restore_verifying else R.string.backup_restore_receiving
        else -> state.notice
    }
    val interactive = !state.busy && !state.pickerOpen && !state.savingTrashChoice &&
        !state.copyChecking && !state.directRestoreChecking && candidate == null && state.copyPreview == null
    val chooserTitle = stringResource(R.string.backup_share)
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(stringResource(state.settingsLabel)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.newOperationsEnabled) {
                    Text(stringResource(R.string.backup_test_scope))
                    Text(stringResource(R.string.backup_unencrypted_notice))
                } else Text(stringResource(R.string.backup_recovery_results_only))
                if (state.hasDirectRestoreReceipt) {
                    val receipt = state.directRestoreResult
                    if (receipt != null) {
                        val message = when {
                            receipt.committed == 0 -> R.string.backup_direct_restore_not_done
                            receipt.includesTrash -> R.string.backup_restored
                            else -> R.string.backup_restored_without_trash
                        }
                        Text(stringResource(message))
                        TextButton(onClick = state::acknowledgePreviousDirectRestore, enabled = interactive) {
                            Text(stringResource(R.string.backup_direct_restore_acknowledge))
                        }
                    } else if (state.needsDirectRestoreReview && !state.directRestoreChecking && !state.recoveryBlocked) {
                        if (currentNotice == R.string.backup_direct_restore_check_failed) {
                            Text(stringResource(R.string.backup_direct_restore_check_failed))
                        }
                        TextButton(onClick = state::checkPreviousDirectRestore, enabled = interactive) {
                            Text(stringResource(R.string.backup_direct_restore_check))
                        }
                    }
                }
                if (state.hasTrashOption) {
                    val option = stringResource(R.string.backup_include_trash_option)
                    // One labelled switch: touching its text works as well as touching the thumb.
                    Row(
                        modifier = Modifier.fillMaxWidth().toggleable(
                            value = state.includeTrash,
                            enabled = interactive && !state.prepared,
                            role = Role.Switch,
                            onValueChange = state::changeTrashChoice,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(option, modifier = Modifier.weight(1f))
                        Switch(
                            checked = state.includeTrash,
                            onCheckedChange = null,
                            enabled = interactive && !state.prepared,
                        )
                    }
                    Text(stringResource(if (state.includeTrash) R.string.backup_trash_included
                        else R.string.backup_trash_omitted))
                }
                if (state.newOperationsEnabled) {
                    Button(onClick = state::prepare, enabled = interactive && !state.prepared, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.backup_prepare))
                    }
                    if (state.prepared) {
                        TextButton(onClick = {
                            if (state.openPicker()) {
                                try {
                                    save.launch("CraftPlan-zaloha-${LocalDate.now()}.zip")
                                } catch (_: Exception) { state.reportPickerError() }
                            }
                        }, enabled = interactive) { Text(stringResource(R.string.backup_save)) }
                        if (state.canSharePrepared) TextButton(onClick = { state.prepareShare(chooserTitle) }, enabled = interactive) {
                            Text(stringResource(R.string.backup_share))
                        }
                    }
                    TextButton(onClick = {
                        if (state.openDirectRestorePicker()) {
                            try {
                                open.launch(arrayOf(PortableBackupAndroidDocuments.ZIP_MIME_TYPE, "application/x-zip-compressed"))
                            } catch (_: Exception) { state.reportPickerError() }
                        }
                    }, enabled = interactive && state.canOpenDirectRestore) {
                        Text(stringResource(R.string.backup_restore))
                    }
                }
                if (state.hasCopyReview) {
                    val previous = state.copyResult
                    if (previous != null) {
                        val receipt = previous.receipt
                        Text(if (receipt == null) stringResource(R.string.backup_import_copy_not_done)
                            else stringResource(R.string.backup_import_copy_done,
                                receipt.photoCount, receipt.organizationNodeCount))
                        TextButton(onClick = state::acknowledgePreviousCopy, enabled = interactive) {
                            Text(stringResource(R.string.backup_import_copy_acknowledge))
                        }
                    } else if (state.copyChecked && state.hasCopyOption) {
                        TextButton(onClick = {
                            if (state.openPicker()) {
                                try {
                                    copyOpen.launch(arrayOf(PortableBackupAndroidDocuments.ZIP_MIME_TYPE,
                                        "application/x-zip-compressed"))
                                } catch (_: Exception) { state.reportPickerError() }
                            }
                        }, enabled = interactive) { Text(stringResource(R.string.backup_import_copy)) }
                    } else if (!state.copyChecking && !state.copyChecked) {
                        TextButton(onClick = state::checkPreviousCopy, enabled = interactive) {
                            Text(stringResource(R.string.backup_import_copy_check))
                        }
                    }
                }
                when (saveProgress) {
                    is BackupSaveProgress.Writing -> Text(stringResource(R.string.backup_save_bytes,
                        Formatter.formatFileSize(context, saveProgress.written),
                        Formatter.formatFileSize(context, saveProgress.total)))
                    BackupSaveProgress.Verifying -> Text(stringResource(R.string.backup_save_verifying))
                    null -> Unit
                }
                currentNotice?.takeUnless { saveProgress != null }?.takeUnless { state.hasDirectRestoreReceipt &&
                    it == R.string.backup_direct_restore_check_failed && state.needsDirectRestoreReview
                }?.let { Text(stringResource(it)) }
                if (phase == PortableBackupRestoreControl.Phase.PREPARING && progress?.validating == false &&
                    progress.receivedMiB > 0) {
                    Text(stringResource(R.string.backup_restore_received, progress.receivedMiB))
                }
                if (phase == PortableBackupRestoreControl.Phase.PREPARING) {
                    TextButton(onClick = state::cancelRestore) { Text(stringResource(R.string.backup_cancel_restore)) }
                }
                if (state.newOperationsEnabled) {
                    state.lastVerifiedBackup?.let { summary ->
                        val time = android.text.format.DateFormat.getDateFormat(context)
                            .format(Date(summary.verifiedAtMillis)) + " " +
                            android.text.format.DateFormat.getTimeFormat(context).format(Date(summary.verifiedAtMillis))
                        Text(stringResource(R.string.backup_last_verified_summary, time,
                            Formatter.formatFileSize(context, summary.bytes), summary.photos))
                        Text(stringResource(if (summary.includesTrash) R.string.backup_summary_with_trash
                            else R.string.backup_summary_without_trash))
                        Text(stringResource(R.string.backup_summary_scope))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = ::dismiss, enabled = interactive) {
                Text(stringResource(R.string.backup_close))
            }
        },
    )
    state.copyPreview?.let { preview ->
        AlertDialog(
            onDismissRequest = state::discardCopyPreview,
            title = { Text(stringResource(R.string.backup_import_copy)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.backup_import_copy_summary, preview.customers,
                        preview.jobs, preview.folders, preview.photos, preview.revisions))
                    Text(stringResource(R.string.backup_import_copy_space,
                        Formatter.formatFileSize(context, preview.mediaBytes + preview.revisionBytes)))
                    Text(if (preview.includesTrash) stringResource(R.string.backup_import_copy_trash,
                        preview.photosInTrash, preview.jobsInTrash, preview.foldersInTrash)
                        else stringResource(R.string.backup_trash_omitted))
                    Text(stringResource(R.string.backup_import_copy_explanation))
                }
            },
            confirmButton = {
                Button(onClick = state::confirmCopy) { Text(stringResource(R.string.backup_import_copy_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = state::discardCopyPreview) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
    candidate?.let { uri ->
        AlertDialog(
            onDismissRequest = { candidate = null },
            title = { Text(stringResource(R.string.backup_restore_confirmation_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.backup_restore_confirmation))
                    if (state.hasTrashOption) Text(stringResource(R.string.backup_trash_restore_caveat))
                }
            },
            confirmButton = {
                Button(
                    enabled = state.canConfirmDirectRestore,
                    onClick = { if (state.restoreSelected(uri)) candidate = null },
                ) {
                    Text(stringResource(R.string.backup_restore_now))
                }
            },
            dismissButton = {
                TextButton(onClick = { candidate = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
