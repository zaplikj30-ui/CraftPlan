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
}
