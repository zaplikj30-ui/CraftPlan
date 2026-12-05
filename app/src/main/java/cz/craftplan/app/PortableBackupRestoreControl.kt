package cz.craftplan.app

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class BackupArchiveTooLarge : IOException("Archive exceeds the configured byte limit")

/** Optional descriptor size. Unknown or changing streams still use rolling checks. */
internal class PortableBackupSizedSource(source: InputStream, val knownBytes: Long?) : FilterInputStream(source)

/** After the initial known-size check, observe available space once per receiving window. The safety margin
 * is not a reservation: the local write can still fail if space changes. */
internal fun receivePortableBackup(
    source: InputStream,
    target: OutputStream,
    maxBytes: Long,
    availableBytes: () -> Long,
    checkpoint: () -> Unit = {},
    knownBytes: Long? = (source as? PortableBackupSizedSource)?.knownBytes,
    received: (Long) -> Unit = {},
) {
    val window = 8L * 1024 * 1024
    val reserve = 16L * 1024 * 1024
    checkpoint()
    if (knownBytes != null) {
        if (knownBytes > maxBytes) throw BackupArchiveTooLarge()
        val available = availableBytes()
        if (available < reserve || knownBytes > available - reserve) throw PhotoSpaceUnavailable()
    }
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    var through = 0L
    while (true) {
        checkpoint()
        val n = source.read(buffer)
        checkpoint()
        if (n < 0) break
        if (n == 0) throw IOException("Backup source did not advance")
        if (n.toLong() > maxBytes - total) throw BackupArchiveTooLarge()
        val next = total + n
        if (next > through) {
            val available = availableBytes()
            if (available - reserve < n) throw PhotoSpaceUnavailable()
            through = total + minOf(window, available - reserve)
        }
        target.write(buffer, 0, n)
        val reported = next / (1024 * 1024)
        if (reported > total / (1024 * 1024)) received(reported)
        total = next
    }
    checkpoint()
}

internal class BackupRestoreCancelled : IOException("Restore cancelled before publication")

/** One token per restore. The UI's cancel request and the storage writer's
 * publication boundary use the same atomic transition. A user request does
 * not cancel the underlying coroutine while it is committing. */
internal class PortableBackupRestoreControl {
    enum class Phase { PREPARING, STOPPING, FINALIZING }

    private val current = MutableStateFlow(Phase.PREPARING)
    val phase = current.asStateFlow()
    data class Progress(val receivedMiB: Long = 0, val validating: Boolean = false)
    private val currentProgress = MutableStateFlow(Progress())
    val progress = currentProgress.asStateFlow()

    fun reportReceived(mebibytes: Long) { currentProgress.value = Progress(mebibytes) }

    fun beginValidation() { currentProgress.value = currentProgress.value.copy(validating = true) }

    fun requestCancellation(): Boolean = current.compareAndSet(Phase.PREPARING, Phase.STOPPING)

    fun checkpoint() {
        if (current.value == Phase.STOPPING) throw BackupRestoreCancelled()
    }

    fun beginPublication() {
        if (!current.compareAndSet(Phase.PREPARING, Phase.FINALIZING)) {
            checkpoint()
            error("Restore publication started twice")
        }
    }
}
