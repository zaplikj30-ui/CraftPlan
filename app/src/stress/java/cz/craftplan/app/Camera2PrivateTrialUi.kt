package cz.craftplan.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface as AndroidSurface
import android.view.TextureView
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal fun rememberPrivateTrialAction(): () -> Unit {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var open by remember { mutableStateOf(false) }
    var mode: Camera2ComparisonMode? by remember { mutableStateOf(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) open = true else Toast.makeText(context, R.string.camera2_probe_permission, Toast.LENGTH_SHORT).show()
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { open = false; mode = null }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    if (open) {
        val selected = mode
        if (selected == null) Camera2ComparisonPicker(onMode = { mode = it }, dismiss = { open = false })
        else PrivateTrialDialog(selected) { mode = null }
    }
    return {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) open = true
        else permission.launch(Manifest.permission.CAMERA)
    }
}

@Composable
internal fun PrivateTrialMenuItem(start: () -> Unit) {
    DropdownMenuItem(text = { Text(stringResource(R.string.camera2_private_title)) }, onClick = start)
}

@StringRes
private fun Camera2ComparisonMode.title(): Int = when (this) {
    Camera2ComparisonMode.NORMAL -> R.string.camera2_compare_normal
    Camera2ComparisonMode.PRIVATE_4000 -> R.string.camera2_compare_private_4000
    Camera2ComparisonMode.PRIVATE_4080 -> R.string.camera2_compare_private_4080
    Camera2ComparisonMode.YUV -> R.string.camera2_compare_yuv
}

@Composable
private fun Camera2ComparisonPicker(onMode: (Camera2ComparisonMode) -> Unit, dismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.camera2_private_title)) },
        text = {
            Column {
                for (mode in Camera2ComparisonMode.entries) {
                    TextButton(onClick = { onMode(mode) }) { Text(stringResource(mode.title())) }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.camera2_private_close)) } },
    )
}

internal fun TextureView.applyCamera2Preview(geometry: Camera2PreviewGeometry?) {
    if (geometry == null || width <= 0 || height <= 0) return
    val fit = camera2LivePreviewTransform(
        geometry.buffer, ProbeSize(width, height), geometry.sensorDegrees, geometry.displayDegrees,
    )
    val centerX = width / 2f
    val centerY = height / 2f
    setTransform(Matrix().apply {
        setScale(fit.scaleX, fit.scaleY, centerX, centerY)
        postRotate(fit.degrees, centerX, centerY)
    })
}

@Composable
private fun PrivateTrialDialog(mode: Camera2ComparisonMode, dismiss: () -> Unit) {
    var trial: Camera2PrivateTrial? by remember { mutableStateOf(null) }
    var ui by remember { mutableStateOf(PrivateTrialUi(PrivateTrialState.OPENING)) }
    var hardware by remember { mutableStateOf(false) }
    val context = LocalContext.current
    DisposableEffect(Unit) { onDispose { trial?.close(); trial = null } }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(mode.title()), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.camera2_private_explain))
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        update = { it.applyCamera2Preview(ui.previewGeometry) },
                        factory = { context ->
                            TextureView(context).also { view ->
                                view.setOpaque(false)
                                view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                                        trial?.close()
                                        ui = PrivateTrialUi(PrivateTrialState.OPENING)
                                        val displayDegrees = when (view.display?.rotation) {
                                            AndroidSurface.ROTATION_90 -> 90
                                            AndroidSurface.ROTATION_180 -> 180
                                            AndroidSurface.ROTATION_270 -> 270
                                            else -> 0
                                        }
                                        trial = Camera2PrivateTrial(context.applicationContext, texture, displayDegrees, mode) { ui = it }
                                            .also { it.start() }
                                    }

                                    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {
                                        // TextureView can reset the buffer to its own dimensions on layout.
                                        trial?.restorePreviewBufferSize()
                                        view.applyCamera2Preview(ui.previewGeometry)
                                    }
                                    override fun onSurfaceTextureUpdated(s: SurfaceTexture) = Unit
                                    override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
                                        trial?.close()
                                        trial = null
                                        return true
                                    }
                                }
                            }
                        },
                    )
                    if (ui.previewGeometry == null) Surface(Modifier.fillMaxSize()) {}
                    (if (hardware) ui.gpuBitmap ?: ui.bitmap else ui.bitmap)?.let { bitmap ->
                        Surface(Modifier.fillMaxSize()) {
                            Image(bitmap.asImageBitmap(), stringResource(R.string.camera2_private_preview),
                                Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                        }
                    }
                }
                val status = when (ui.state) {
                    PrivateTrialState.OPENING -> R.string.camera2_private_opening
                    PrivateTrialState.WARMING -> R.string.camera2_private_warming
                    PrivateTrialState.READY -> R.string.camera2_private_ready
                    PrivateTrialState.CAPTURING -> R.string.camera2_private_capturing
                    PrivateTrialState.STALE -> R.string.camera2_private_stale
                    PrivateTrialState.COMPLETE -> R.string.camera2_private_complete
                    PrivateTrialState.CONTROL_COMPLETE -> R.string.camera2_compare_control_complete
                    PrivateTrialState.UNVERIFIED -> R.string.camera2_private_unverified
                    PrivateTrialState.UNAVAILABLE -> R.string.camera2_private_unavailable
                }
                Text(if (ui.state == PrivateTrialState.COMPLETE)
                    stringResource(status, ui.sensorDeltaMs ?: 0L) else stringResource(status))
                if (ui.gpuBitmap != null) {
                    TextButton(onClick = { hardware = !hardware }) {
                        Text(stringResource(if (hardware) R.string.camera2_compare_show_software
                            else R.string.camera2_compare_show_hardware))
                    }
                }
                ui.diagnostic?.let { diagnostic ->
                    TextButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                            ClipData.newPlainText("CraftPlan Camera2", diagnostic))
                    }) { Text(stringResource(R.string.camera2_compare_copy)) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (ui.bitmap != null) {
                        Button(onClick = { hardware = false; ui = PrivateTrialUi(PrivateTrialState.READY) }) {
                            Text(stringResource(R.string.camera2_private_retry))
                        }
                    } else {
                        Button(
                            enabled = ui.state == PrivateTrialState.READY || ui.state == PrivateTrialState.STALE,
                            onClick = {
                                trial?.let {
                                    ui = PrivateTrialUi(PrivateTrialState.CAPTURING)
                                    it.capture()
                                }
                            },
                        ) { Text(stringResource(R.string.camera2_private_capture)) }
                    }
                    TextButton(onClick = dismiss) { Text(stringResource(R.string.camera2_compare_back)) }
                }
            }
        }
    }
}
