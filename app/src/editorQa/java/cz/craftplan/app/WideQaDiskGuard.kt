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
internal class WideQaDiskGuard(private val privateRoot: File, private val cancellation: CoroutineContext) {
    private val gib = 1024L * 1024 * 1024
    private val liveFloor = 100L * gib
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
        check(free >= 180L * gib) { "Real Room 20 GB QA needs at least 180 GiB free, found $free bytes" }
        println("CRAFTPLAN_REAL_ROOM_20GB_INITIAL freeBytes=$free")
    }

    fun checkpoint(upcoming: Long = 0L) {
        val free = sample()
        if (upcoming > free - liveFloor - margin) {
            throw IOException("Real Room 20 GB QA stopped to preserve 100 GiB: free=$free next=$upcoming")
        }
    }

    fun usable(): Long {
        val free = sample()
        if (free < liveFloor + margin) throw IOException("Real Room 20 GB QA reached its protected free-space floor")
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

    fun report() = println("CRAFTPLAN_REAL_ROOM_20GB_MINIMUM freeBytes=$minimum")
}
