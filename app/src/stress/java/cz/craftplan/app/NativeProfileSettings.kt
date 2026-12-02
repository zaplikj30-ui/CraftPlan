package cz.craftplan.app

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ProfilingManager
import android.os.ProfilingResult
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files

@Composable
internal fun NativeProfileSettings() {
    if (!BuildConfig.ENABLE_STRESS_TOOLS || Build.VERSION.SDK_INT < 35) return
    NativeProfileSettings35()
}

@RequiresApi(35)
@Composable
private fun NativeProfileSettings35() {
    val context = LocalContext.current.applicationContext
    val profile = remember(context) { NativeProfileController.get(context) }
    val export = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri -> if (uri != null) profile.export(uri) }
    Text(stringResource(R.string.native_profile_title), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.native_profile_help), style = MaterialTheme.typography.bodyMedium)
    Text(profile.status, style = MaterialTheme.typography.bodyMedium)
    TextButton(enabled = profile.canStart, onClick = profile::start) {
        Text(stringResource(R.string.native_profile_start))
    }
    TextButton(enabled = profile.canStop, onClick = profile::stop) {
        Text(stringResource(R.string.native_profile_stop))
    }
    TextButton(enabled = profile.canExport, onClick = {
        try {
            export.launch("craftplan-native-profile-${System.currentTimeMillis()}.perfetto-trace")
        } catch (_: Exception) {
            profile.exportPickerFailed()
        }
    }) { Text(stringResource(R.string.native_profile_export)) }
    TextButton(enabled = profile.canExport, onClick = profile::remove) {
        Text(stringResource(R.string.native_profile_delete))
    }
}

/** Process-scoped only in stress builds: survives settings navigation, retains no Activity/View. */
@RequiresApi(35)
private class NativeProfileController(private val app: Context) {
    private enum class Phase { IDLE, REQUESTED, STOPPING, SAVING, READY, EXPORTING, DELETING }
    private val result = NativeProfileFiles.result(app.filesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private var active: CancellationSignal? = null
    private var phase by mutableStateOf(if (result.isFile) Phase.READY else Phase.IDLE)
    var status by mutableStateOf(app.getString(if (result.isFile) R.string.native_profile_ready else R.string.native_profile_idle))
        private set
    val canStart get() = phase == Phase.IDLE
    val canStop get() = phase == Phase.REQUESTED
    val canExport get() = phase == Phase.READY

    fun start() {
        if (!canStart) return
        val manager = try { app.getSystemService(ProfilingManager::class.java) } catch (_: Exception) { null }
        if (manager == null) {
            status = app.getString(R.string.native_profile_unavailable)
            return
        }
        val signal = CancellationSignal()
        active = signal
        phase = Phase.REQUESTED
        status = app.getString(R.string.native_profile_requested)
        // These are the platform Bundle keys used by AndroidX's heap request builder.
        val params = Bundle().apply {
            putInt("KEY_DURATION_MS", 120_000)
            // Reduce heapprofd backpressure; verify the effective interval in the exported trace.
            putLong("KEY_SAMPLING_INTERVAL_BYTES", 32_768L)
            putBoolean("KEY_TRACK_JAVA_ALLOCATIONS", false)
        }
        try {
            manager.requestProfiling(
                ProfilingManager.PROFILING_TYPE_HEAP_PROFILE, params, "craftplan-native",
                signal, app.mainExecutor,
            ) { outcome -> completed(signal, outcome) }
            // Platform callbacks can be delayed; avoid a permanently disabled test tool.
            handler.postDelayed({
                if (active === signal) {
                    active = null
                    try { signal.cancel() } catch (_: Exception) { /* request already expired */ }
                    phase = Phase.IDLE
                    status = app.getString(R.string.native_profile_timeout)
                }
            }, 360_000L)
        } catch (_: Exception) {
            active = null
            phase = Phase.IDLE
            status = app.getString(R.string.native_profile_unavailable)
        }
    }

    fun stop() {
        if (!canStop) return
        phase = Phase.STOPPING
        status = app.getString(R.string.native_profile_stopping)
        try { active?.cancel() } catch (_: Exception) {
            status = app.getString(R.string.native_profile_stop_failed)
        }
    }

    private fun completed(signal: CancellationSignal, outcome: ProfilingResult) {
        if (active !== signal) return // no stale callback may replace a newer result
        active = null
        val path = outcome.resultFilePath
        if (outcome.errorCode != ProfilingResult.ERROR_NONE || path.isNullOrBlank()) {
            phase = Phase.IDLE
            status = app.getString(R.string.native_profile_error, outcome.errorCode)
            return
        }
        phase = Phase.SAVING
        status = app.getString(R.string.native_profile_saving)
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try { NativeProfileFiles.publish(app.filesDir, path); true } catch (_: Exception) { false }
            }
            phase = if (result.isFile) Phase.READY else Phase.IDLE
            status = app.getString(if (ok) R.string.native_profile_ready else R.string.native_profile_save_failed)
        }
    }

    fun exportPickerFailed() {
        status = app.getString(R.string.native_profile_export_failed)
    }

    fun export(uri: Uri) {
        if (!canExport) return
        phase = Phase.EXPORTING
        status = app.getString(R.string.native_profile_exporting)
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val expected = result.length()
                    check(expected > 0)
                    val output = checkNotNull(app.contentResolver.openOutputStream(uri, "w"))
                    val copied = output.use { out -> result.inputStream().use { it.copyTo(out) } }
                    copied == expected
                } catch (_: Exception) { false }
            }
            phase = if (result.isFile) Phase.READY else Phase.IDLE
            status = app.getString(if (ok) R.string.native_profile_export_done else R.string.native_profile_export_failed)
        }
    }

    fun remove() {
        if (!canExport) return
        phase = Phase.DELETING
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try { Files.deleteIfExists(result.toPath()); true } catch (_: Exception) { false }
            }
            phase = if (result.isFile) Phase.READY else Phase.IDLE
            status = app.getString(if (ok) R.string.native_profile_idle else R.string.native_profile_delete_failed)
        }
    }

    companion object {
        private var instance: NativeProfileController? = null
        // Called only on the main thread by the test settings.
        fun get(app: Context): NativeProfileController =
            instance ?: NativeProfileController(app.applicationContext).also { instance = it }
    }
}
