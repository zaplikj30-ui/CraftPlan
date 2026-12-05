package cz.craftplan.app

import android.os.Build
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class WideBackupInterruptedSaveQaTest {
    @Test
    fun interruptedNewDocumentLeavesPreviouslyVerifiedArchiveIntact() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        check(BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS && context.packageName == "cz.craftplan.app.m2qa" &&
            Build.MODEL == "SM-X936B" && args.getString("craftplanWideSystemSaveQa") == "true" &&
            args.getString("craftplanInterruptedSaveQa") == "true")
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "wide-interrupted-test-").toFile()
        try {
            fun id() = UUID.randomUUID().toString()
            fun cut(name: String) = BackupCut(id(), id(), listOf(OrganizationNode(
                id(), null, OrganizationKind.CUSTOMER.code, name, null, null, 1L)), emptyList())
            val before = cut("Cvičný zákazník A")
            val replacement = cut("Cvičný zákazník B")
            val sourceA = Files.createFile(dir.toPath().resolve("stage-a.zip")).toFile()
            val sourceB = Files.createFile(dir.toPath().resolve("stage-b.zip")).toFile()
            PortableBackupArchive.writeZip64Candidate(sourceA, before) { error("No image expected") }
            PortableBackupArchive.writeZip64Candidate(sourceB, replacement) { error("No image expected") }
            val expectedA = sourceA.readBytes()
            val expectedB = sourceB.readBytes()
            assertFalse(expectedA.contentEquals(expectedB))
            val prefixBytes = 64
            check(expectedB.size > prefixBytes)

            withTimeout(60_000) {
                val receipt = saveWideBackupToSystemDocument(context, sourceA) { first ->
                    val resolver = context.contentResolver
                    withNewWideBackupSystemDocument(context) { second ->
                        assertNotEquals(first, second)
                        assertNotEquals(DocumentsContract.getDocumentId(first), DocumentsContract.getDocumentId(second))
                        val interruption = IOException("QA interrupted an actual new document after $prefixBytes bytes")
                        var opens = 0
                        var readsForReceipt = 0
                        val result = runCatching {
                            saveAndReadBackZip64Candidate(sourceB, openNewDestination = {
                                opens++
                                val local = checkNotNull(resolver.openOutputStream(second, "wt"))
                                object : OutputStream() {
                                    override fun write(b: Int) = error("Expected buffered copy")
                                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                                        check(length > prefixBytes)
                                        local.write(bytes, offset, prefixBytes)
                                        local.flush()
                                        throw interruption
                                    }
                                    override fun close() = local.close()
                                }
                            }, reopenDestination = {
                                readsForReceipt++
                                checkNotNull(resolver.openInputStream(second))
                            })
                        }
                        assertSame(interruption, result.exceptionOrNull())
                        assertNull(result.getOrNull())
                        assertEquals(1, opens)
                        assertEquals(0, readsForReceipt)
                        val partial = checkNotNull(resolver.openInputStream(second)).use { it.readNBytes(prefixBytes + 1) }
                        assertArrayEquals(expectedB.copyOf(prefixBytes), partial)
                        val persistedA = checkNotNull(resolver.openInputStream(first)).use {
                            it.readNBytes(expectedA.size + 1)
                        }
                        assertArrayEquals(expectedA, persistedA)
                        assertEquals(sha256(expectedA), sha256(persistedA))
                        val verified = dir.resolve("readback-a.zip")
                        verified.writeBytes(persistedA)
                        assertEquals(before, PortableBackupArchive.readZip64CandidateForRestore(verified, {}) { _, _ ->
                            error("No image expected")
                        })
                    }
                    val afterSecondCleanup = checkNotNull(resolver.openInputStream(first)).use {
                        it.readNBytes(expectedA.size + 1)
                    }
                    assertArrayEquals(expectedA, afterSecondCleanup)
                }
                assertEquals(BackupHandoffReceipt(expectedA.size.toLong(), sha256(expectedA)), receipt)
            }
        } finally {
            check(dir.deleteRecursively()) { "Could not remove private synthetic fixture" }
        }
    }
}
