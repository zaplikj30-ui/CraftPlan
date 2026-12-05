package cz.craftplan.app

import android.content.res.AssetFileDescriptor
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class PortableBackupReceiveAndroidQaTest {
    @Test
    fun boundedFileSliceAndUnknownLengthPipeKeepTheirAndroidSemantics() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && Build.MODEL == "SM-X936B" && app.packageName == "cz.craftplan.app.m2standardqa")
        check(InstrumentationRegistry.getArguments().getString("craftplanStandardTabletQa") == "true")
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
}
