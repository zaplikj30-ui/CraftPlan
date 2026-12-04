package cz.craftplan.app

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal fun rememberCamera2ProbeAction(): () -> Unit {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var open by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) open = true else Toast.makeText(context, R.string.camera2_probe_permission, Toast.LENGTH_SHORT).show()
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) open = false }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    if (open) Camera2ProbeDialog { open = false }
    return {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) open = true
        else permission.launch(Manifest.permission.CAMERA)
    }
}

@Composable
internal fun Camera2ProbeMenuItem(start: () -> Unit) {
    DropdownMenuItem(text = { Text(stringResource(R.string.camera2_probe_title)) }, onClick = start)
}

@Composable
private fun Camera2ProbeDialog(dismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var summary by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(context) {
        val report = probeCamera2Support(context)
        Log.i("CraftPlanCamera2", report.logLine())
        summary = when {
            report.privateResults.containsValue(Camera2ProbeAnswer.SUPPORTED) -> R.string.camera2_probe_supported
            report.privateResults.isNotEmpty() &&
                report.privateResults.values.all { it == Camera2ProbeAnswer.REJECTED } -> R.string.camera2_probe_rejected
            else -> R.string.camera2_probe_unverified
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.camera2_probe_title)) },
        text = { Text(stringResource(summary ?: R.string.camera2_probe_running)) },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(android.R.string.ok)) } },
    )
}
