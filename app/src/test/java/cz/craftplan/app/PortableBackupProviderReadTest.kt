package cz.craftplan.app

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class PortableBackupProviderReadTest {
    @Test
    fun cancelledBlockedOpenReturnsWhileProviderIsStillBlockedAndRejectsLateStream() = exercise(stallOpen = true)

    @Test
    fun cancelledBlockedReadWritesNoLateBytesAndDoesNotSpawnAnotherReader() = exercise(stallOpen = false)

    private fun exercise(stallOpen: Boolean) {
        val gate = PortableBackupProviderRead()
        val control = PortableBackupRestoreControl()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val opens = AtomicInteger()
        val reads = AtomicInteger()
        val target = ByteArrayOutputStream()
        val executor = Executors.newSingleThreadExecutor()

        fun stall() {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        try {
            val result = executor.submit<Throwable?> {
                runCatching {
                    gate.open(control::checkpoint) {
                        opens.incrementAndGet()
                        if (stallOpen) stall()
                        PortableBackupSizedSource(object : InputStream() {
                            override fun read(): Int = error("Expected a bounded buffer")
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                reads.incrementAndGet()
                                stall()
                                b[off] = 77
                                return 1
                            }
                            override fun close() { closed.countDown() }
                        }, null)
                    }.use { receivePortableBackup(it, target, 64L, { Long.MAX_VALUE }, control::checkpoint) }
                    control.beginPublication()
                }.exceptionOrNull()
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(control.requestCancellation())
            assertTrue(result.get(2, TimeUnit.SECONDS) is BackupRestoreCancelled)
            assertEquals(1L, release.count)
            assertEquals(1L, closed.count)
            assertEquals(0, target.size())
            repeat(12) {
                val failure = runCatching {
                    gate.open({}) { error("Must not open a second provider before the first closes") }
                }.exceptionOrNull()
                assertTrue(failure is BackupProviderReadPending)
            }

            release.countDown()
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            assertEquals(1, opens.get())
            assertEquals(if (stallOpen) 0 else 1, reads.get())
            assertEquals(0, target.size())
            assertEquals(PortableBackupRestoreControl.Phase.STOPPING, control.phase.value)
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (true) {
                try {
                    gate.open({}) { PortableBackupSizedSource(byteArrayOf(21).inputStream(), 1L) }.use {
                        assertEquals(21, it.read())
                        assertEquals(-1, it.read())
                    }
                    break
                } catch (_: BackupProviderReadPending) {
                    check(System.nanoTime() < limit)
                    Thread.sleep(5)
                }
            }
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun normalSlowSourcePreservesEveryByteAcrossBufferBoundariesAndClosesBeforeEof() {
        val payload = ByteArray(800_013) { (it * 127).toByte() }
        var closed = false
        val expected = payload.inputStream()
        val gate = PortableBackupProviderRead()
        val result = ByteArrayOutputStream()
        gate.open({}) {
            PortableBackupSizedSource(object : InputStream() {
                override fun read(): Int = error("Expected buffered transfer")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    Thread.sleep(5)
                    return expected.read(b, off, minOf(len, 93_013))
                }
                override fun close() { closed = true }
            }, payload.size.toLong())
        }.use { receivePortableBackup(it, result, payload.size.toLong(), { Long.MAX_VALUE }) }
        assertTrue(closed)
        assertArrayEquals(payload, result.toByteArray())
    }

    @Test
    fun failedOpenAndFailedCloseAreNotReportedAsEof() {
        val gate = PortableBackupProviderRead()
        val problem = IOException("synthetic provider")
        assertSame(problem, runCatching { gate.open({}) { throw problem } }.exceptionOrNull())
        gate.open({}) {
            PortableBackupSizedSource(object : InputStream() {
                override fun read() = -1
                override fun close() { throw problem }
            }, null)
        }.use { source -> assertSame(problem, runCatching { source.read() }.exceptionOrNull()) }
    }
}
