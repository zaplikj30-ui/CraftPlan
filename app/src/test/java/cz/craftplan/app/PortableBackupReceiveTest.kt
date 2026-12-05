package cz.craftplan.app

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.*
import org.junit.Test

class PortableBackupReceiveTest {
    @Test
    fun acceptsExactLimitAndRejectsNextByteBeforeWritingIt() {
        val maximum = 65_536L
        val content = ByteArray(maximum.toInt())
        val received = ByteArrayOutputStream()
        receivePortableBackup(content.inputStream(), received, maximum, { Long.MAX_VALUE })
        assertEquals(maximum, received.size().toLong())
        received.reset()
        val failure = runCatching {
            receivePortableBackup((content + 1.toByte()).inputStream(), received, maximum, { Long.MAX_VALUE })
        }.exceptionOrNull()
        assertTrue(failure is BackupArchiveTooLarge)
        assertEquals(maximum, received.size().toLong())
    }

    @Test
    fun detectsShrinkingCapacityAndReportsOnlyActuallyWrittenMiB() {
        val mib = 1024 * 1024
        var checks = 0
        val progress = mutableListOf<Long>()
        val target = OutputStream.nullOutputStream()
        val failure = runCatching {
            receivePortableBackup(ByteArray(9 * mib).inputStream(), target, 10L * mib, {
                if (++checks == 1) Long.MAX_VALUE else 0L
            }, received = progress::add)
        }.exceptionOrNull()
        assertTrue(failure is PhotoSpaceUnavailable)
        assertEquals(2, checks)
        assertEquals((1L..8L).toList(), progress)
    }

    @Test
    fun nonAdvancingProviderFailsWithoutWriting() {
        val blocked = object : InputStream() {
            override fun read(): Int = error("Unexpected single-byte read")
            override fun read(b: ByteArray, off: Int, len: Int) = 0
        }
        val received = ByteArrayOutputStream()
        val failure = runCatching {
            receivePortableBackup(blocked, received, 64L, { error("Unexpected space check") })
        }.exceptionOrNull()
        assertTrue(failure is java.io.IOException)
        assertEquals(0, received.size())
    }

    @Test
    fun rejectsKnownOversizeBeforeReadingWritingOrCheckingFreeSpace() {
        val target = ByteArrayOutputStream()
        val failure = runCatching {
            receivePortableBackup(PortableBackupSizedSource(unreadable(), 65L), target, 64L,
                { error("Size violation takes priority") })
        }.exceptionOrNull()
        assertTrue(failure is BackupArchiveTooLarge)
        assertEquals(0, target.size())
    }

    @Test
    fun rejectsKnownInsufficientCapacityBeforeReadingOrWriting() {
        val target = ByteArrayOutputStream()
        val failure = runCatching {
            receivePortableBackup(PortableBackupSizedSource(unreadable(), 64L), target, 64L,
                { 16L * 1024 * 1024 + 63L })
        }.exceptionOrNull()
        assertTrue(failure is PhotoSpaceUnavailable)
        assertEquals(0, target.size())
    }

    @Test
    fun zip64LargeKnownInputFailsForInsufficientSpaceAndNotTheFormerQaLimit() {
        val bytes = 50_000_000_000L
        val target = ByteArrayOutputStream()
        val failure = runCatching {
            receivePortableBackup(PortableBackupSizedSource(unreadable(), bytes), target,
                PortableBackupArchivePolicy.ZIP64_CANDIDATE.maxBytes, { bytes })
        }.exceptionOrNull()
        assertTrue(failure is PhotoSpaceUnavailable)
        assertEquals(0, target.size())
    }

    @Test
    fun declaredLengthDoesNotReplaceRealByteAccounting() {
        val target = ByteArrayOutputStream()
        val source = PortableBackupSizedSource(byteArrayOf(1, 2, 3).inputStream(), 2L)
        val failure = runCatching {
            receivePortableBackup(source, target, 2L, { Long.MAX_VALUE })
        }.exceptionOrNull()
        assertTrue(failure is BackupArchiveTooLarge)
        assertEquals(0, target.size())
    }

    @Test
    fun cancelledSourceDoesNotStartReadingOrCheckingCapacity() {
        val control = PortableBackupRestoreControl()
        assertTrue(control.requestCancellation())
        val target = ByteArrayOutputStream()
        val failure = runCatching {
            receivePortableBackup(PortableBackupSizedSource(unreadable(), 64L), target, 64L,
                { error("Already cancelled") }, control::checkpoint)
        }.exceptionOrNull()
        assertTrue(failure is BackupRestoreCancelled)
        assertEquals(0, target.size())
    }

    private fun unreadable() = object : InputStream() {
        override fun read(): Int = error("Unexpected single-byte read")
        override fun read(b: ByteArray, off: Int, len: Int): Int = error("Unexpected provider read")
    }
}
