package cz.craftplan.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.DrawerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrganizationAddPanel(
    actions: List<OrganizationAction>,
    onDismiss: () -> Unit,
    onPhotoSettings: () -> Unit,
    onAction: (OrganizationAction) -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.organization_add), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onPhotoSettings) {
                    Icon(painterResource(R.drawable.ic_photo_settings), stringResource(R.string.organization_photo_settings),
                        Modifier.size(32.dp))
                }
            }
            HorizontalDivider()
            actions.forEach { action ->
                TextButton(onClick = { onAction(action) }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(action.icon), contentDescription = null, modifier = Modifier.size(24.dp))
                        Text(stringResource(action.label), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrganizationMainDrawer(
    drawerState: DrawerState, backupLabel: Int?, showPractice: Boolean, showTools: Boolean,
    onClose: () -> Unit, onHome: () -> Unit, onDrafts: () -> Unit, onJobs: () -> Unit,
    onSettings: () -> Unit, onPhotoSettings: () -> Unit, onBackup: () -> Unit,
    onTrash: () -> Unit, onPractice: () -> Unit, onTools: () -> Unit,
) {
    ModalDrawerSheet(drawerState = drawerState) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.organization_menu), Modifier.weight(1f).padding(start = 12.dp),
                    style = MaterialTheme.typography.headlineSmall)
                IconButton(onClick = onClose) {
                    Icon(painterResource(R.drawable.ic_home_close), contentDescription = stringResource(R.string.cancel_value))
                }
            }
            HorizontalDivider()
            DrawerEntry(R.string.organization_home, onHome, selected = true)
            DrawerEntry(R.string.organization_drafts, onDrafts)
            DrawerEntry(R.string.organization_jobs, onJobs)
            DrawerEntry(R.string.organization_trash, onTrash)
            HorizontalDivider()
            DrawerEntry(R.string.editor_settings, onSettings)
            DrawerEntry(R.string.organization_photo_settings, onPhotoSettings, inset = true)
            backupLabel?.let { DrawerEntry(it, onBackup, inset = true) }
            if (showTools) DrawerEntry(R.string.home_tools_open, onTools, inset = true)
            if (showPractice) DrawerEntry(R.string.trash_practice_title, onPractice)
        }
    }
}

@Composable
private fun DrawerEntry(label: Int, onClick: () -> Unit, selected: Boolean = false, inset: Boolean = false) {
    NavigationDrawerItem(label = { Text(stringResource(label)) }, selected = selected, onClick = onClick,
        modifier = Modifier.padding(start = if (inset) 16.dp else 0.dp))
}

@Composable
internal fun OrganizationJobsHeading(enabled: Boolean, onOpen: () -> Unit) {
    TextButton(onClick = onOpen, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.organization_jobs), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            Icon(painterResource(R.drawable.ic_home_chevron), contentDescription = null, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun OrganizationJobCard(card: HomeJobCard, enabled: Boolean, onClick: () -> Unit) {
    OutlinedCard(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_organization_folder), contentDescription = null,
                tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
            Column(Modifier.weight(1f)) {
                Text("${nodeLabel(card.job)} · ${nodeLabel(card.customer)}", style = MaterialTheme.typography.titleSmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.organization_home_job_counts, card.folderCount, card.photoCount),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(painterResource(R.drawable.ic_home_chevron), contentDescription = null, modifier = Modifier.size(20.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrganizationPhotoSettings(state: PhotoEditorState, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDismiss) {
                    Icon(painterResource(R.drawable.ic_home_back), stringResource(R.string.organization_back))
                }
                Text(stringResource(R.string.organization_photo_settings), style = MaterialTheme.typography.titleLarge)
            }
            HorizontalDivider()
            val cameras = listOf(PhotoCamera.CRAFTPLAN to R.string.photo_camera_craftplan,
                PhotoCamera.PHONE to R.string.photo_camera_phone)
            PhotoSettingsField(R.string.photo_camera_type, cameras, state.photoCamera, state::choosePhotoCamera)
            PhotoSettingsField(R.string.photo_quality_camera_default, PhotoQuality.entries.map { it to it.label },
                state.photoQualityPreferences.camera) { state.setDefaultPhotoQuality(true, it) }
            PhotoSettingsField(R.string.photo_quality_import_default, PhotoQuality.entries.map { it to it.label },
                state.photoQualityPreferences.imported) { state.setDefaultPhotoQuality(false, it) }
        }
    }
}

@Composable
private fun <T> PhotoSettingsField(label: Int, options: List<Pair<T, Int>>, selected: T?, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val field = stringResource(label)
    val value = stringResource(options.firstOrNull { it.first == selected }?.second ?: R.string.photo_camera_first_choice)
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).semantics {
            contentDescription = field
            stateDescription = value
        }) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(field, style = MaterialTheme.typography.labelMedium)
                    Text(value, style = MaterialTheme.typography.bodyLarge)
                }
                Icon(painterResource(R.drawable.ic_home_chevron), contentDescription = null,
                    modifier = Modifier.size(20.dp).rotate(90f))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((option, name) in options) DropdownMenuItem(
                text = { Text(stringResource(name)) },
                trailingIcon = { RadioButton(selected = option == selected, onClick = null) },
                onClick = { open = false; onSelect(option) },
            )
        }
    }
}

@Composable
internal fun OrganizationCustomerChoice(customer: OrganizationNode, jobCount: Int, onClick: () -> Unit) {
    OutlinedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(nodeLabel(customer), style = MaterialTheme.typography.titleSmall, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.organization_customer_job_count, jobCount),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(painterResource(R.drawable.ic_home_chevron), contentDescription = null, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun OrganizationFormCustomerBadge(name: String) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
        Text(stringResource(R.string.organization_customer_at, name), Modifier.padding(12.dp),
            style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
