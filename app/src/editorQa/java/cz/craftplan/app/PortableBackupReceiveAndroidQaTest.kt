package cz.craftplan.app

import android.content.res.AssetFileDescriptor
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PortableBackupReceiveAndroidQaTest {
    @Test
    fun boundedFileSliceAndUnknownLengthPipeKeepTheirAndroidSemantics() {
        val app = requireTablet()
        val file = File.createTempFile("craftplan-receive-", ".bin", app.cacheDir)
        try {
            file.writeBytes(byteArrayOf(21, 22, 23, 24, 25))
            fun openFile(start: Long, length: Long) = AssetFileDescriptor(
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), start, length,
            ).openPortableBackupSource()
            openFile(0L, AssetFileDescriptor.UNKNOWN_LENGTH).use { assertEquals(5L, it.knownBytes) }
            openFile(1L, 3L).use { source ->
                assertEquals(3L, source.knownBytes)
                val target = ByteArrayOutputStream()
                assertTrue(runCatching {
                    receivePortableBackup(source, target, 4L, { 16L * 1024 * 1024 + 2L })
                }.exceptionOrNull() is PhotoSpaceUnavailable)
                assertEquals(0, target.size())
                receivePortableBackup(source, target, 3L, { Long.MAX_VALUE })
                assertArrayEquals(byteArrayOf(22, 23, 24), target.toByteArray())
            }
            val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
            AssetFileDescriptor(readEnd, 0L, AssetFileDescriptor.UNKNOWN_LENGTH).openPortableBackupSource().use { source ->
                // Open but not writing: known size must not be fabricated for this provider mechanism.
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { writer ->
                    assertNull(source.knownBytes)
                    writer.write(byteArrayOf(41, 42))
                }
                val target = ByteArrayOutputStream()
                receivePortableBackup(source, target, 3L, { Long.MAX_VALUE })
                assertArrayEquals(byteArrayOf(41, 42), target.toByteArray())
            }
        } finally {
            check(file.delete())
        }
    }

    @Test
    fun cancelledRealPipeReleasesReaderWhileWriterIsOpenAndRejectsLateBytes() {
        requireTablet()
        val gate = PortableBackupProviderRead()
        val control = PortableBackupRestoreControl()
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val target = ByteArrayOutputStream()
        val executor = Executors.newSingleThreadExecutor()
        val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { writer ->
                val result = executor.submit<Throwable?> {
                    runCatching {
                        gate.open(control::checkpoint) {
                            val pipe = AssetFileDescriptor(readEnd, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
                                .openPortableBackupSource()
                            PortableBackupSizedSource(object : FilterInputStream(pipe) {
                                override fun read(b: ByteArray, off: Int, len: Int): Int {
                                    entered.countDown()
                                    return super.read(b, off, len)
                                }
                                override fun close() {
                                    try { super.close() } finally { closed.countDown() }
                                }
                            }, pipe.knownBytes)
                        }.use { receivePortableBackup(it, target, 64L, { Long.MAX_VALUE }, control::checkpoint) }
                        control.beginPublication()
                    }.exceptionOrNull()
                }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertTrue(control.requestCancellation())
                assertTrue(result.get(2, TimeUnit.SECONDS) is BackupRestoreCancelled)
                assertEquals(1L, closed.count)
                assertEquals(0, target.size())
                assertTrue(runCatching { gate.open({}) { error("Second pipe is not allowed") } }
                    .exceptionOrNull() is BackupProviderReadPending)
                writer.write(byteArrayOf(91, 92))
            }
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            assertEquals(0, target.size())
            assertEquals(PortableBackupRestoreControl.Phase.STOPPING, control.phase.value)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun requireTablet(): android.content.Context {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && Build.MODEL == "SM-X936B" && app.packageName == "cz.craftplan.app.m2standardqa")
        check(InstrumentationRegistry.getArguments().getString("craftplanStandardTabletQa") == "true")
        return app
    }
}
