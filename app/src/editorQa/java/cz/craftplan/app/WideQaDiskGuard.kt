package cz.craftplan.app

import android.os.Environment
import android.os.StatFs
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

/** Extra admission for the large real-Room test only, never for a normal backup. */
internal class WideQaDiskGuard(
    private val privateRoot: File, private val cancellation: CoroutineContext,
    private val liveFloor: Long = 100L * 1024 * 1024 * 1024,
    private val startFloor: Long = 180L * 1024 * 1024 * 1024,
    private val label: String = "CRAFTPLAN_REAL_ROOM_20GB",
) {
    // Allow untracked filesystem metadata, archive trailers and small Room writes.
    private val margin = 64L * 1024 * 1024
    @Suppress("DEPRECATION")
    private val primary = Environment.getExternalStorageDirectory()
    private var minimum = Long.MAX_VALUE

    private fun sample(): Long {
        cancellation.ensureActive()
        val free = minOf(StatFs(privateRoot.absolutePath).availableBytes, StatFs(primary.absolutePath).availableBytes)
        minimum = minOf(minimum, free)
        return free
    }

    fun begin() {
        val free = sample()
        check(free >= startFloor) { "$label requires $startFloor free bytes, found $free" }
        println("${label}_INITIAL freeBytes=$free")
    }

    fun checkpoint(upcoming: Long = 0L) {
        val free = sample()
        if (upcoming > free - liveFloor - margin) {
            throw IOException("$label stopped to preserve $liveFloor bytes: free=$free next=$upcoming")
        }
    }

    fun usable(): Long {
        val free = sample()
        if (free < liveFloor + margin) throw IOException("$label reached its protected free-space floor")
        return free - liveFloor - margin
    }

    fun input(delegate: InputStream, forCopy: Boolean = true): InputStream = object : FilterInputStream(delegate) {
        override fun read(): Int {
            checkpoint(if (forCopy) 1 else 0)
            return delegate.read()
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            checkpoint(if (forCopy) length.toLong() else 0)
            return delegate.read(bytes, offset, length)
        }
    }

    fun output(delegate: OutputStream): OutputStream = object : FilterOutputStream(delegate) {
        override fun write(value: Int) {
            checkpoint(1)
            delegate.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            checkpoint(length.toLong())
            delegate.write(bytes, offset, length)
        }
    }

    fun report() = println("${label}_MINIMUM freeBytes=$minimum")
}

/** Only for a disposable QA archive. Close follows the restore spool's fsync;
 * verify observed EOF, exact size and digest before releasing the source. */
internal fun verifiedConsumableQaInput(
    source: InputStream, expected: BackupHandoffReceipt, consumed: () -> Unit,
): InputStream = object : FilterInputStream(source) {
    private val digest = java.security.MessageDigest.getInstance("SHA-256")
    private var bytesRead = 0L
    private var complete = false
    private var closed = false

    override fun read(): Int {
        val n = source.read()
        if (n < 0) complete = true else {
            digest.update(n.toByte())
            bytesRead++
        }
        return n
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        val n = source.read(bytes, offset, length)
        if (n < 0) complete = true else if (n > 0) {
            digest.update(bytes, offset, n)
            bytesRead += n
        }
        return n
    }

    override fun close() {
        if (closed) return
        closed = true
        source.close()
        if (complete) {
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            check(bytesRead == expected.bytes && actual == expected.sha256) { "Synthetic restore spool digest differs" }
            consumed()
        }
    }
}
