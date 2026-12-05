package cz.craftplan.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.content.Intent
import android.provider.DocumentsContract
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Physical test of the production picker, confirmation, and cancellation controls. */
internal fun checkSlowRestoreFromAndroidPicker(store: PortableBackupStore) {
    val inst = InstrumentationRegistry.getInstrumentation()
    val app = inst.targetContext.applicationContext as Application
    check(app.standardBackupTrialEnabled() && Build.MODEL == "SM-X936B" &&
        InstrumentationRegistry.getArguments().getString("craftplanSlowBackupPickerQa") == "true")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val activity = inst.startActivitySync(Intent(app, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
    val auto = inst.uiAutomation
    val priorFlags = auto.serviceInfo.flags
    val ui = StandardBackupRestartUi(auto, app)
    val uri = DocumentsContract.buildDocumentUri(
        "cz.craftplan.app.m2standardqa.test.slow-backup", "only-test-archive")
    fun readSourceStats(): Triple<Int, Int, Int> =
        checkNotNull(app.contentResolver.query(uri, arrayOf(
            "craftplan_opened", "craftplan_paused", "craftplan_released"), null, null, null)).use {
            check(it.moveToFirst())
            Triple(it.getInt(0), it.getInt(1), it.getInt(2))
        }
    fun await(stage: String, timeoutMs: Long = 5_000, matches: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (matches()) return
            SystemClock.sleep(45)
        }
        error("Slow SAF: " + stage)
    }

    try {
        lateinit var state: PortableBackupUiState
        inst.runOnMainSync {
            val startup = PortableBackupStartup { store.reconcileZip64CandidatePublication() }
            state = PortableBackupUiState(app, scope, { store }, { true }, {}, {},
                wideCandidate = true, startupGate = { startup })
            activity.setContent { MaterialTheme { PortableBackupDialog(state, onDismiss = {}) } }
        }
        // Opening the picker must not race the receipt check.
        ui.await(R.string.backup_restore, enabled = true)
        println("CRAFTPLAN_SLOW_SAF_RESTORE_READY")
        ui.click(R.string.backup_restore)
        auto.serviceInfo = auto.serviceInfo.apply {
            flags = priorFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        val picker = QaLocalDocumentPicker(app)
        picker.enterExactProvider("CraftPlan QA pomaly zdroj")
        picker.click(picker.waitNode("isolated synthetic ZIP not selectable") {
            picker.exact(it, "CraftPlan-QA-slow-fixture.zip")
        })
        ui.await(R.string.backup_restore_confirmation_title)
        // The confirmation is not enough: prove that Android granted the exact
        // synthetic URI to the activity. No URI from user storage is read.
        val before = readSourceStats()
        check(before.second == 0) { "Isolated fixture already busy" }
        println("CRAFTPLAN_SLOW_SAF_ANDROID_RETURNED_DOCUMENT")
        ui.await(R.string.backup_restore_now, enabled = true)
        ui.click(R.string.backup_restore_now)
        await("provider did not block") {
            val info = readSourceStats()
            info.first > before.first && info.second > 0
        }
        ui.click(R.string.backup_cancel_restore)
        await("restore did not cancel before source resumed") {
            var cancelled = false
            inst.runOnMainSync { cancelled = !state.busy && state.notice == R.string.backup_restore_cancelled }
            cancelled && readSourceStats().second > 0
        }
        await("provider did not resume after cancellation", timeoutMs = 12_000) {
            val info = readSourceStats()
            info.second == 0 && info.third == before.third + (info.first - before.first)
        }
        inst.runOnMainSync {
            check(!state.busy && state.notice == R.string.backup_restore_cancelled && !state.recoveryBlocked)
        }
        println("CRAFTPLAN_SLOW_SAF_CANCELLED_BEFORE_RELEASE")
    } finally {
        auto.serviceInfo = auto.serviceInfo.apply { flags = priorFlags }
        scope.cancel()
        inst.runOnMainSync { activity.finish() }
    }
}
