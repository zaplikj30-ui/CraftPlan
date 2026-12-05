package cz.craftplan.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** Non-exported and declared only in the isolated M2 QA manifest.
 * No external imports, files, camera, editor preferences, or backup share. */
class TrashPracticeActivity : ComponentActivity() {
    private companion object {
        val samples = Mutex()
    }

    private var workspace by mutableStateOf<DocumentStorage?>(null)
    private var editor by mutableStateOf<PhotoEditorState?>(null)
    private var failed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!wideBackupEnabled()) {
            finish()
            return
        }
        prepareWorkspace()
        setContent {
            MaterialTheme {
                Surface {
                    val storage = workspace
                    val state = editor
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.trash_practice_title), style = MaterialTheme.typography.headlineSmall)
                        Text(stringResource(R.string.trash_practice_description))
                        Text(stringResource(R.string.trash_practice_automatic_off))
                        if (storage == null || state == null) {
                            if (failed) Button(onClick = ::prepareWorkspace) {
                                Text(stringResource(R.string.organization_trash_failed))
                            } else Text(stringResource(R.string.trash_practice_loading))
                        } else {
                            val scope = rememberCoroutineScope()
                            var adding by remember { mutableStateOf(false) }
                            var addFailed by remember { mutableStateOf(false) }
                            var trashOpen by remember { mutableStateOf(false) }
                            LaunchedEffect(state) {
                                state.refreshOrganization()
                                state.refreshImports()
                                state.watchTreeTrashChanges()
                            }
                            val ready = !adding && !state.organizationBusy &&
                                state.photoListStatus == PhotoListStatus.READY
                            Button(enabled = ready, onClick = {
                                if (adding) return@Button
                                adding = true
                                addFailed = false
                                scope.launch {
                                    try {
                                        withContext(NonCancellable + Dispatchers.IO) {
                                            samples.withLock { addSamples(storage) }
                                        }
                                    } catch (error: CancellationException) {
                                        throw error
                                    } catch (_: Exception) {
                                        addFailed = true
                                    } finally {
                                        adding = false
                                        state.refreshOrganization()
                                        state.refreshImports()
                                    }
                                }
                            }) { Text(stringResource(R.string.trash_practice_add)) }
                            if (addFailed || state.organizationTrashFailed) {
                                Text(stringResource(R.string.organization_trash_failed))
                            }
                            TextButton(enabled = ready, onClick = {
                                state.clearOrganizationTrashMessage()
                                trashOpen = true
                            }) { Text(stringResource(R.string.trash_practice_open_trash)) }
                            state.organizationNodes.orEmpty().filter { it.kind == OrganizationKind.JOB }.forEach { node ->
                                TextButton(enabled = ready, onClick = {
                                    state.trashOrganizationBranches(listOf(node)) {}
                                }) { Text(stringResource(R.string.trash_practice_move_job, nodeLabel(node))) }
                            }
                            val photos = state.importedPhotos
                            photos.confirmed.filter { photos.placements[it.documentId] == null }.forEachIndexed { index, id ->
                                TextButton(enabled = ready, onClick = { state.trashOrganizationPhotos(setOf(id)) {} }) {
                                    Text(stringResource(R.string.trash_practice_move_photo, index + 1))
                                }
                            }
                            if (trashOpen) {
                                LaunchedEffect(state) { state.refreshFixtureTrashPurgePending() }
                                OrganizationTrashDialog(photos, state.organizationTrashThumbnails,
                                    busy = !ready, mayRestore = ready, failed = state.organizationTrashFailed,
                                    blockedByEditor = state.organizationTrashBlockedByEditor,
                                    restoredToRecovery = state.organizationTrashRestoredToRecovery,
                                    onRestore = state::restoreOrganizationPhotos,
                                    onClose = { trashOpen = false },
                                    treeItems = state.treeTrashItems,
                                    onRestoreTree = state::restoreOrganizationBranch,
                                    onPurgePreview = state::previewOrganizationTrashPurge,
                                    onPurgeConfirm = state::confirmFixtureTrashPurge,
                                    purgeOutcome = state.organizationTrashPurgeOutcome,
                                    purgeProgress = state.organizationTrashPurgeProgress,
                                    onPurgeResume = state::finishFixtureTrashPurge
                                        .takeIf { state.organizationTrashHasPendingPurge },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun prepareWorkspace() {
        failed = false
        lifecycleScope.launch {
            try {
                val opened = withContext(Dispatchers.IO) {
                    TrashPracticeStorage.open(application).also {
                        checkNotNull(it.backupStartup).ensureReady()
                        samples.withLock { resumeSamples(it) }
                    }
                }
                editor = ViewModelProvider(this@TrashPracticeActivity, object : ViewModelProvider.Factory {
                    override fun <T : ViewModel> create(modelClass: Class<T>): T {
                        check(modelClass == PhotoEditorState::class.java)
                        @Suppress("UNCHECKED_CAST")
                        return PhotoEditorState(application, opened.synthetic, opened, trashPractice = true) as T
                    }
                })[PhotoEditorState::class.java]
                workspace = opened
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                failed = true
            }
        }
    }

    private suspend fun addSamples(storage: DocumentStorage) {
        val token = UUID.randomUUID().toString()
        val (_, job) = checkNotNull(storage.organization).createJobWithCustomer(
            UUID.randomUUID().toString(), listOf(getString(R.string.trash_practice_customer), "", ""),
            token, getString(R.string.trash_practice_job, token.take(8)), "", "",
        )
        for (destination in listOf(job.id, null)) {
            val candidate = resources.openRawResource(R.raw.synthetic_workbench).use {
                storage.imports.receiveInto(it, null, PhotoQuality.FULL, destination)
            }
            confirmSample(storage, candidate)
        }
    }

    private suspend fun resumeSamples(storage: DocumentStorage) {
        val list = storage.imports.list()
        // All ingress here is the bundled image. Resume only an exact staged
        // sample; never treat unrelated or corrupt files as something to clean.
        for (candidate in list.pending) confirmSample(storage, candidate)
        for (id in list.confirmedWithRecoverySources) storage.imports.open(id)
    }

    private suspend fun confirmSample(storage: DocumentStorage, candidate: ImportCandidate) {
        val sample = StoredPhoto.synthetic
        check(candidate.digest == sample.sha256)
        val media = UUID.nameUUIDFromBytes("trash-practice-v1:${candidate.photoId.name}".toByteArray(Charsets.UTF_8))
        storage.imports.confirm(candidate, sample.copy(id = candidate.photoId, mediaId = media))
    }
}
