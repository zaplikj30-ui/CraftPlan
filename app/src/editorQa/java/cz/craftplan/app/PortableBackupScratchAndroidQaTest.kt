package cz.craftplan.app

import android.os.Build
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Two instrumentations separated by an external force-stop of only m2qa. */
class PortableBackupScratchAndroidQaTest {
    private fun fixture(): File {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        check(BuildConfig.DEBUG && Build.MODEL == "SM-X936B" && ctx.packageName == "cz.craftplan.app.m2qa")
        check(args.getString("craftplanScratchKillQa") == "true")
        val nonce = checkNotNull(args.getString("craftplanScratchKillNonce"))
        check(nonce.matches(Regex("[a-f0-9]{32}")))
        return File(ctx.cacheDir, "backup-kill-qa-$nonce")
    }

    @Test
    fun leaveWorkingFilesUntilForceStopped() {
        val root = fixture()
        check(root.mkdir())
        PortableBackupScratch.acquire(root).use { lease ->
            Files.createTempFile(lease.directory.toPath(), ".craftplan-backup-", ".zip").toFile()
                .writeText("incomplete export")
            val incoming = Files.createTempDirectory(lease.directory.toPath(), ".craftplan-restore-").toFile()
            File(incoming, "incoming.zip").writeText("incomplete restore")
            File(incoming, UUID.randomUUID().toString()).writeText("staged photo")
            File(root, "confirmed-photo.jpg").writeText("confirmed photo fixture")
            File(root, "last-verified-backup.zip").writeText("verified backup fixture")
            File(root, ".craftplan-backup-123.zip").writeText("unowned legacy fixture")
            File(lease.directory, "unknown.txt").writeText("not owned")
            syncPrivateDirectory(incoming)
            syncPrivateDirectory(lease.directory)
            val ready = File(root, ".ready-tmp")
            ready.writeText(Process.myPid().toString())
            Files.move(ready.toPath(), File(root, "ready").toPath())
            syncPrivateDirectory(root)
            if (!CountDownLatch(1).await(60, TimeUnit.SECONDS)) {
                error("Test harness must force-stop m2qa before the lease closes")
            }
        }
    }

    @Test
    fun restartReclaimsStagesWithoutTouchingPreviousBackup() {
        val root = fixture()
        check(root.isDirectory)
        try {
            val producerPid = File(root, "ready").readText().toInt()
            assertNotEquals(producerPid, Process.myPid())
            val before = File(root, PortableBackupScratch.DIRECTORY_NAME)
            assertEquals(1, before.listFiles().orEmpty().count { it.name.startsWith(".craftplan-backup-") })
            assertEquals(1, before.listFiles().orEmpty().count { it.name.startsWith(".craftplan-restore-") })
            PortableBackupScratch.acquire(root).use { lease ->
                assertEquals(setOf(".lease", "unknown.txt"), lease.directory.list().orEmpty().toSet())
                assertEquals("not owned", File(lease.directory, "unknown.txt").readText())
            }
            assertEquals("confirmed photo fixture", File(root, "confirmed-photo.jpg").readText())
            assertEquals("verified backup fixture", File(root, "last-verified-backup.zip").readText())
            assertEquals("unowned legacy fixture", File(root, ".craftplan-backup-123.zip").readText())
            println("CRAFTPLAN_SCRATCH_ANDROID_CLEANUP producer=$producerPid verifier=${Process.myPid()}")
        } finally {
            check(root.deleteRecursively())
        }
    }
}
