package cz.craftplan.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BackupAndroidDocumentsQaTest {
    @Test
    fun settingsRequiresAnExplicitChoiceBeforeSavingOrSharing() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        requireIsolatedBackupQa(app.packageName)
        val activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            fun find(id: Int): AccessibilityNodeInfo? {
                val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
                val label = app.getString(id)
                val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
                while (queue.isNotEmpty()) {
                    val node = queue.removeFirst()
                    if (node.isVisibleToUser && node.packageName?.toString() == app.packageName &&
                        (node.text?.toString() == label || node.contentDescription?.toString() == label)) {
                        return node
                    }
                    for (n in 0 until node.childCount) node.getChild(n)?.let(queue::add)
                }
                return null
            }
            fun waitFor(label: String, check: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 8_000
                while (SystemClock.uptimeMillis() < deadline) {
                    if (check()) return
                    SystemClock.sleep(120)
                }
                fail("Timed out: " + label)
            }
            fun click(id: Int) = waitFor(app.getString(id)) {
                var node = find(id) ?: return@waitFor false
                while (!node.isClickable) node = node.parent ?: return@waitFor false
                node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            click(R.string.organization_menu)
            click(R.string.editor_settings)
            click(R.string.backup_settings)
            waitFor("unencrypted archive notice") { find(R.string.backup_unencrypted_notice) != null }
            assertNull(find(R.string.backup_save))
            assertNull(find(R.string.backup_share))
            click(R.string.backup_prepare)
            waitFor("prepared archive and two explicit delivery choices") {
                find(R.string.backup_prepared) != null && find(R.string.backup_save) != null &&
                    find(R.string.backup_share) != null
            }
            click(R.string.backup_close)
            waitFor("returned to settings") { find(R.string.editor_settings) != null }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    @Test
    fun shareUsesOnlyTheVerifiedCacheCopyAndAReadGrant() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        requireIsolatedBackupQa(app.packageName)
        val privateZip = Files.createTempFile(app.filesDir.toPath(), ".synthetic-share-qa-", ".zip").toFile()
        var sharedUri: Uri? = null
        try {
            ZipOutputStream(privateZip.outputStream()).use {
                it.putNextEntry(ZipEntry("fixture.txt"))
                it.write("Cvičné údaje".toByteArray(Charsets.UTF_8))
                it.closeEntry()
            }
            val chooser = PortableBackupAndroidDocuments(app).prepareShareChooser(privateZip, "Cvičné sdílení")
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val share = checkNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, share.action)
            assertEquals("application/zip", share.type)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, share.flags and
                (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
            val uri = checkNotNull(share.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            sharedUri = uri
            assertEquals("${app.packageName}.backup-share", uri.authority)
            assertEquals(1, share.clipData?.itemCount)
            assertEquals(uri, share.clipData?.getItemAt(0)?.uri)
            val provider = checkNotNull(app.packageManager.resolveContentProvider(checkNotNull(uri.authority), 0))
            assertFalse(provider.exported)
            assertTrue(provider.grantUriPermissions)
            assertArrayEquals(privateZip.readBytes(), checkNotNull(app.contentResolver.openInputStream(uri)).use { it.readBytes() })
            // Creating the chooser is not launching it or delivering a document.
        } finally {
            sharedUri?.let { app.contentResolver.delete(it, null, null) }
            privateZip.delete()
        }
    }
    private fun requireIsolatedBackupQa(packageName: String) {
        val arguments = InstrumentationRegistry.getArguments()
        check(BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        val emulator = arguments.getString("craftplanDisposableQa") == "true" &&
            Build.HARDWARE in setOf("ranchu", "goldfish")
        val ownTabletCopy = arguments.getString("craftplanIsolatedTabletQa") == "true" &&
            packageName == "cz.craftplan.app.m2qa" && Build.MODEL == "SM-X936B"
        check(emulator || ownTabletCopy)
    }

}
