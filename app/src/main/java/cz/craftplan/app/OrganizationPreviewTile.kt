package cz.craftplan.app

import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private val OrganizationViewMode.label: Int get() = when (this) {
    OrganizationViewMode.LARGE -> R.string.organization_view_large
    OrganizationViewMode.SMALL -> R.string.organization_view_small
    OrganizationViewMode.LIST -> R.string.organization_view_list
    OrganizationViewMode.NAMES -> R.string.organization_view_names
}

@Composable
internal fun OrganizationViewMenu(mode: OrganizationViewMode, enabled: Boolean, choose: (OrganizationViewMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = enabled) {
            Icon(painterResource(if (mode.minimumTileDp == null) R.drawable.ic_tools_list else R.drawable.ic_organization_grid),
                stringResource(R.string.organization_view_mode, stringResource(mode.label)))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            OrganizationViewMode.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(stringResource(option.label)) },
                    onClick = { open = false; choose(option) },
                    modifier = Modifier.semantics { selected = option == mode },
                )
            }
        }
    }
}

@Composable
internal fun OrganizationPreviewTile(
    label: String, mode: OrganizationViewMode, enabled: Boolean, open: () -> Unit,
    @DrawableRes icon: Int, photo: PhotoId? = null, thumbnails: OrganizationThumbnails? = null,
    checked: Boolean? = null, onSelect: (() -> Unit)? = null,
    gridHandlesLongPress: Boolean = false,
) {
    val content: @Composable () -> Unit = {
        val title = if (checked == true) "✓  $label" else label
        if (!mode.showsThumbnail) {
            Text(title)
        } else {
            val bitmap by produceState<Bitmap?>(null, photo, thumbnails) {
                value = photo?.let { thumbnails?.get(it) }
            }
            if (mode == OrganizationViewMode.LIST) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OrganizationPreviewImage(bitmap, icon, Modifier.size(56.dp, 44.dp))
                    Text(title, Modifier.weight(1f), maxLines = 2)
                }
            } else {
                Column(Modifier.fillMaxWidth().padding(2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    val height = if (mode == OrganizationViewMode.LARGE) 112.dp else 68.dp
                    OrganizationPreviewImage(bitmap, icon, Modifier.fillMaxWidth().height(height))
                    Text(title, maxLines = 2, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
    if (photo == null && onSelect == null && checked == null) {
        TextButton(onClick = open, enabled = enabled,
            modifier = if (mode.showsThumbnail) Modifier.fillMaxWidth() else Modifier) { content() }
    } else {
        val longClickLabel = stringResource(
            if (photo == null) R.string.organization_select_branch else R.string.organization_select_photo,
        )
        Surface(
            color = if (checked == true) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.small,
        ) {
            val accessible = Modifier.semantics {
                if (checked != null) selected = checked
                if (enabled && gridHandlesLongPress && onSelect != null) {
                    onLongClick(label = longClickLabel) { onSelect(); true }
                }
            }
            val physicalLongClick = onSelect.takeUnless { gridHandlesLongPress }
            Box(
                Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                    .then(accessible)
                    .combinedClickable(enabled = enabled, role = Role.Button, onClick = open,
                        onLongClick = physicalLongClick,
                        onLongClickLabel = longClickLabel.takeIf { physicalLongClick != null })
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.CenterStart,
            ) { content() }
        }
    }
}

@Composable
private fun OrganizationPreviewImage(bitmap: Bitmap?, @DrawableRes icon: Int, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        if (bitmap == null) {
            Icon(painterResource(icon), null)
        } else {
            val image = remember(bitmap) { bitmap.asImageBitmap() }
            Image(image, null, Modifier.matchParentSize(), contentScale = ContentScale.Fit)
        }
    }
}
