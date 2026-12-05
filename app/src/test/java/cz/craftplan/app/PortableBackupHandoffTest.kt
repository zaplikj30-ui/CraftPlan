package cz.craftplan.app

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PortableBackupHandoffTest {
    @get:Rule val folder = TemporaryFolder()

    private val source = ByteArray(150_000) { (it % 239).toByte() }

    @Test
    fun successRequiresExactReadBackAfterClose() = runBlocking {
        val privateStage = folder.newFile().also { it.writeBytes(source) }
        var closed = false
        val out = object : ByteArrayOutputStream() {
            override fun close() { closed = true; super.close() }
        }
        val receipt = saveAndReadBackPortableBackup(privateStage, { out }) {
            assertTrue(closed)
            out.toByteArray().inputStream()
        }
        assertEquals(source.size.toLong(), receipt.bytes)
        assertEquals(sha256(source), receipt.sha256)
        assertArrayEquals(source, privateStage.readBytes())
    }

    @Test
    fun wrongShortAndOverlongDestinationAreNotConfirmed() = runBlocking {
        val privateStage = folder.newFile().also { it.writeBytes(source) }
        for (different in listOf(
            source.copyOf(source.size - 1), source.copyOf(source.size + 1),
            source.copyOf().apply { this[100] = 0 },
        )) {
            val result = runCatching {
                saveAndReadBackPortableBackup(privateStage, { ByteArrayOutputStream() }) { different.inputStream() }
            }
            assertTrue(result.exceptionOrNull() is BackupHandoffUnverified)
        }
        assertArrayEquals(source, privateStage.readBytes())
    }

    @Test
    fun providerFailureCannotDiscardOriginalOrReportSuccess() = runBlocking {
        val privateStage = folder.newFile().also { it.writeBytes(source) }
        var readBack = false
        val error = IOException("synthetic provider interruption")
        val out = object : OutputStream() {
            override fun write(b: Int) { throw error }
        }
        val result = runCatching {
            saveAndReadBackPortableBackup(privateStage, { out }) {
                readBack = true
                source.inputStream()
            }
        }
        assertSame(error, result.exceptionOrNull())
        assertFalse(readBack)
        assertArrayEquals(source, privateStage.readBytes())
    }
    @Test
    fun fullDestinationAndCoroutineCancellationPreservePreviousBackup() = runBlocking {
        val privateStage = folder.newFile().also { it.writeBytes(source) }
        val previous = folder.newFile().also { it.writeBytes(source.reversedArray()) }
        val bytes = previous.readBytes()
        for (cancel in listOf(false, true)) {
            val partial = folder.newFile()
            var reopened = false
            val job = kotlinx.coroutines.Job()
            val error = IOException("synthetic ENOSPC after first block")
            val result = runCatching {
                kotlinx.coroutines.withContext(job) {
                    saveAndReadBackZip64Candidate(privateStage, {
                        val target = partial.outputStream()
                        object : OutputStream() {
                            override fun write(b: Int) = error("Expected a bounded block")
                            override fun close() = target.close()
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                if (target.channel.position() != 0L) throw error
                                target.write(b, off, len)
                                if (cancel) job.cancel()
                            }
                        }
                    }) { reopened = true; partial.inputStream() }
                }
            }
            job.complete()
            if (cancel) assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            else {
                val failure = result.exceptionOrNull()
                assertTrue(failure is IOException)
                assertEquals(error.message, failure?.message)
            }
            assertFalse(reopened)
            assertTrue(partial.length() in 1 until source.size.toLong())
            assertArrayEquals(source, privateStage.readBytes())
            assertArrayEquals(bytes, previous.readBytes())
        }
    }

    @Test
    fun progressCountsSuccessfulWritesAndVerifiesOnlyAfterClosingTheDestination() = runBlocking {
        val privateStage = folder.newFile().also { it.writeBytes(source) }
        val events = mutableListOf<BackupSaveProgress>()
        var closed = false
        val out = object : ByteArrayOutputStream() {
            override fun close() { closed = true; super.close() }
        }
        val receipt = saveAndReadBackWithProgress(privateStage, true, { out }, {
            assertTrue(closed)
            assertEquals(BackupSaveProgress.Verifying, events.last())
            out.toByteArray().inputStream()
        }) { progress ->
            if (progress is BackupSaveProgress.Writing) assertEquals(out.size().toLong(), progress.written)
            events += progress
        }
        val total = source.size.toLong()
        assertEquals(BackupSaveProgress.Writing(0, total), events.first())
        assertEquals(BackupSaveProgress.Writing(total, total), events[events.lastIndex - 1])
        assertEquals(BackupSaveProgress.Verifying, events.last())
        assertEquals(total, receipt.bytes)
    }

    @Test
    fun failedCloseNeverAnnouncesVerificationOrReturnsAReceipt() = runBlocking {
        val privateStage = folder.newFile().also { it.writeBytes(source) }
        val events = mutableListOf<BackupSaveProgress>()
        val broken = object : ByteArrayOutputStream() {
            override fun close() { throw IOException("close failed") }
        }
        val result = runCatching {
            saveAndReadBackWithProgress(privateStage, false, { broken }, {
                error("Must not reopen failed destination")
            }) { events += it }
        }
        assertEquals("close failed", result.exceptionOrNull()?.message)
        assertFalse(events.contains(BackupSaveProgress.Verifying))
    }

}
