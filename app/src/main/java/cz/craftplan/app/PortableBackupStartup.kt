package cz.craftplan.app

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Legacy stress workspace and rehearsal/physical-retirement tools only. */
internal fun Context.wideBackupEnabled(): Boolean =
    BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS && packageName == "cz.craftplan.app.m2qa"

/** Deliberate internal organization trial: restorable Trash and checked import as a copy.
 * The separately gated physical-retirement and stress tools are not enabled here. */
internal fun Context.portableBackupTrialEnabled(): Boolean =
    wideBackupEnabled() || standardBackupTrialEnabled() || isolatedM2BackupCandidateQaEnabled() ||
        internalM2OrganizationEnabled()

internal fun Context.backupDirectRestoreEvidenceEnabled(): Boolean =
    standardBackupTrialEnabled() || isolatedM2BackupCandidateQaEnabled() || internalM2BackupsEnabled()

/** Standard QA only; a second window must not open the same writable
 * workspace while a different ViewModel owns an editor or backup. */
internal fun Context.standardBackupTrialEnabled(): Boolean =
    BuildConfig.DEBUG && BuildConfig.ENABLE_STANDARD_BACKUP_QA && !BuildConfig.ENABLE_STRESS_TOOLS &&
        packageName == "cz.craftplan.app.m2standardqa"

internal fun Context.isolatedM1M2UpgradeRehearsalEnabled(): Boolean =
    BuildConfig.DEBUG && BuildConfig.ENABLE_M1_M2_UPGRADE_QA && !BuildConfig.ENABLE_STRESS_TOOLS &&
        packageName == "cz.craftplan.app.m1m2upgradeqa"

internal fun Context.isolatedM2StartupQaEnabled(): Boolean =
    BuildConfig.DEBUG && BuildConfig.ENABLE_M2_STARTUP_QA && !BuildConfig.ENABLE_STRESS_TOOLS &&
        (packageName == "cz.craftplan.app.m2startupqa" ||
            isolatedM1M2UpgradeRehearsalEnabled())

internal fun Context.isolatedM2BackupCandidateQaEnabled(): Boolean =
    isolatedM2StartupQaEnabled() && BuildConfig.ENABLE_M2_BACKUP_CANDIDATE_QA

internal fun Context.isolatedM2BackupRecoveryOnlyQaEnabled(): Boolean =
    isolatedM2BackupCandidateQaEnabled() && BuildConfig.ENABLE_M2_BACKUP_RECOVERY_ONLY_QA

/** Unsigned ordinary-identity candidate prepared for an isolated upgrade rehearsal.
 * Result review must not activate any test-only backup writers or Trash tools. */
internal fun Context.internalM2RecoveryEnabled(): Boolean =
    BuildConfig.ENABLE_M2_INTERNAL_RECOVERY && !BuildConfig.DEBUG && !BuildConfig.ENABLE_STRESS_TOOLS &&
        packageName == "cz.craftplan.app"

internal fun Context.internalM2BackupsEnabled(): Boolean =
    internalM2RecoveryEnabled() && BuildConfig.ENABLE_M2_INTERNAL_BACKUPS

internal fun Context.internalM2OrganizationEnabled(): Boolean =
    internalM2BackupsEnabled() && BuildConfig.ENABLE_M2_INTERNAL_ORGANIZATION

/** Backup-only activation does not grant copy import, tree Trash, or stress tools. */
internal fun Context.portableBackupTransferEnabled(): Boolean =
    portableBackupTrialEnabled() || internalM2BackupsEnabled()

// Reconciliation protects any writer that can see the same files, independently of
// which backup features are visible in this build's menus.
internal fun Context.backupStartupProtectionEnabled(): Boolean =
    portableBackupTrialEnabled() || isolatedM2StartupQaEnabled() || internalM2RecoveryEnabled()

internal fun Context.backupSingleWritableWindowEnabled(): Boolean =
    standardBackupTrialEnabled() || isolatedM2StartupQaEnabled() || internalM2RecoveryEnabled()

/** Activity startup and restore share a process-wide permit. Every new
 * Activity checks again after any earlier restore or reconciliation has left
 * the permit, even if the earlier Activity/ViewModel was destroyed. */
internal class PortableBackupStartup(private val reconcile: suspend () -> Unit) {
    private val mutex = Mutex()

    suspend fun ensureReady() = mutex.withLock { reconcile() }

    suspend fun <T> duringRestore(block: suspend () -> T): T = mutex.withLock { block() }
}
