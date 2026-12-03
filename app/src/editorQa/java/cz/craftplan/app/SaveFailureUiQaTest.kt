package cz.craftplan.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.async.step
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class SaveFailureUiQaTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation

    @Test
    fun uncertainSaveStayRetryAndDiscardUseRealControls() {
        check(InstrumentationRegistry.getArguments().getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        val context = instrumentation.targetContext
        val dbFile = File(context.filesDir, "m1-documents.db")
        check(listOf("", "-journal", "-wal", "-shm").all { !File(dbFile.path + it).exists() })
        check(context.filesDir.listFiles().orEmpty().none { it.name.endsWith(".jpg") })
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        val state = main { ViewModelProvider(activity)[PhotoEditorState::class.java] }
        val observed = openDocumentDatabase(context, dbFile)

        val photos = PrivatePhotoStore(context.filesDir, ::syncPrivateDirectory) {
            error("Independent read must use already confirmed media")
        }
        val storage = DocumentRepository(RoomDocumentTransactions(observed), photos) {
            syncPrivateDirectory(context.filesDir)
        }

        fun open() {
            main { state.openPhoto(PhotoId.SYNTHETIC_WORKBENCH) }
            waitFor("synthetic editor saved") {
                main { state.photo != null && state.saveStatus == DocumentSaveStatus.SAVED }
            }
        }
        fun fault(active: Boolean) = runBlocking {
            observed.useWriterConnection { writer ->
                val sql = if (active) """
                    CREATE TRIGGER reject_ui_head BEFORE UPDATE OF revisionId ON document_head
                    WHEN NEW.documentId = '$SYNTHETIC_DOCUMENT_ID'
                    BEGIN SELECT RAISE(ABORT, 'qa rejects head update'); END
                """.trimIndent() else "DROP TRIGGER IF EXISTS reject_ui_head"
                writer.usePrepared(sql) { assertFalse(it.step()) }
                writer.usePrepared("SELECT 1 FROM sqlite_master WHERE type='trigger' AND name='reject_ui_head'") {
                    assertEquals("UI QA trigger registration", active, it.step())
                }
            }
        }
        fun submit(dimension: PhotoDimension) = main {
            assertTrue(state.applyDimensionChange(state.scene.copy(dimensions = listOf(dimension))))
        }
        fun checkSaved(expected: OpenDocument, count: Long) = runBlocking {
            val current = storage.open()
            assertEquals(expected.version, current.version)
            assertEquals(expected.snapshot, current.snapshot)
            assertArrayEquals(expected.photoBytes, current.photoBytes)
            assertEquals(StoredPhoto.synthetic.sha256, sha256(current.photoBytes))
            assertEquals(count, observed.documents().revisionCount(SYNTHETIC_DOCUMENT_ID))
        }
        fun verifyTrigger(expected: OpenDocument) = runBlocking {
            val head = checkNotNull(expected.version.revisionId)
            val failure = runCatching {
                RoomDocumentTransactions(observed).write {
                    // Only the existing head is targeted. If the trigger is missing,
                    // the explicit failure below rolls back any head mutation.
                    publish(SYNTHETIC_DOCUMENT_ID, expected.version.storageGeneration, head, head)
                    error("QA trigger did not reject the writer probe")
                }
            }.exceptionOrNull()
            assertTrue("Expected QA trigger abort on the isolated SQLite writer",
                generateSequence(failure) { it.cause }.any {
                    it is SQLiteException && it.message.orEmpty().contains("qa rejects head update")
                })
            Log.i("CraftPlanSaveUiQa", "Expected trigger abort verified on independent writer")
        }
        fun statusEvidence(confirmed: OpenDocument, count: Long): String {
            val stateSummary = main {
                "status=${state.saveStatus} pending=${state.hasUnsavedChanges} diagnostic=${state.storageDiagnostic}"
            }
            val disk = runCatching {
                runBlocking {
                    withTimeout(3_000) {
                        val dao = observed.documents()
                        val head = dao.head(SYNTHETIC_DOCUMENT_ID)
                        "headMatches=${head?.revisionId == confirmed.version.revisionId}" +
                            " revisions=${dao.revisionCount(SYNTHETIC_DOCUMENT_ID)} expected=$count"
                    }
                }
            }.getOrElse { "dbRead=${it.javaClass.simpleName}" }
            return "$stateSummary $disk"
        }

        fun checkUncertain(stage: String, expected: PhotoDimension, confirmed: OpenDocument, count: Long) {
            waitFor("$stage save attempt settled", { statusEvidence(confirmed, count) }) {
                main { state.saveStatus != DocumentSaveStatus.SAVING && state.saveStatus != DocumentSaveStatus.EDITING }
            }
            val evidence = "$stage ${statusEvidence(confirmed, count)}"
            assertEquals(evidence, DocumentSaveStatus.UNCERTAIN, main { state.saveStatus })
            assertTrue(evidence, main { state.hasUnsavedChanges })
            assertEquals(evidence, "REVISION_WRITE / SQLITE_ERROR", main { state.storageDiagnostic })
            assertEquals(listOf(expected), main { state.scene.dimensions })
            checkSaved(confirmed, count)
            Log.i("CraftPlanSaveUiQa", "$evidence; confirmed snapshot and medium verified")
            waitForNode(R.string.document_save_uncertain)
            waitForNode(R.string.document_retry)
            val saved = scan(R.string.document_saved)
            assertNull(saved.evidence, saved.node)
            assertTrue(saved.evidence, saved.complete)
        }
        fun back() {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(
                automation.executeShellCommand("input keyevent 4"),
            ).use { it.readBytes() }
        }
        var primaryFailure: Throwable? = null
        try {
            open()
            check(main { state.scene.dimensions.isEmpty() })
            val a = PhotoDimension(UUID.randomUUID(), PhotoId.SYNTHETIC_WORKBENCH,
                PhotoAnchor(0.1f, 0.3f), PhotoAnchor(0.8f, 0.7f)).withManualLength("1/3 in")
            submit(a)
            waitFor("A saved") { main { state.saveStatus == DocumentSaveStatus.SAVED && !state.hasUnsavedChanges } }
            waitForNode(R.string.document_saved)
            val savedA = runBlocking { storage.open() }
            assertEquals(listOf(a), savedA.snapshot.dimensions)
            val count = runBlocking { observed.documents().revisionCount(SYNTHETIC_DOCUMENT_ID) }
            val b = a.withManualLength("0 mm")
            fault(true)
            verifyTrigger(savedA)
            submit(b)
            checkUncertain("B", b, savedA, count)

            back()
            waitForNode(R.string.document_leave_warning)
            click(R.string.document_stay)
            waitFor("warning dismissed", { scan(R.string.document_leave_warning).evidence }) {
                val warning = scan(R.string.document_leave_warning)
                warning.complete && warning.node == null
            }
            checkUncertain("B after Stay", b, savedA, count)
            fault(false)
            click(R.string.document_retry)
            waitFor("B retry confirmed", { statusEvidence(savedA, count + 1) }) {
                main { state.saveStatus == DocumentSaveStatus.SAVED && !state.hasUnsavedChanges }
            }
            waitForNode(R.string.document_saved)
            val savedB = runBlocking { storage.open() }
            assertEquals(listOf(b), savedB.snapshot.dimensions)
            checkSaved(savedB, count + 1)
            back()
            waitFor("closed after successful save") { main { state.photo == null } }
            open()
            assertEquals(listOf(b), main { state.scene.dimensions })

            val c = b.withManualLength("12,5 mm")
            fault(true)
            verifyTrigger(savedB)
            submit(c)
            checkUncertain("C", c, savedB, count + 1)
            back()
            waitForNode(R.string.document_leave_warning)
            click(R.string.document_leave)
            waitFor("closed after confirmed discard") { main { state.photo == null } }
            fault(false)
            open()
            assertEquals(listOf(b), main { state.scene.dimensions })
            checkSaved(savedB, count + 1)
        } catch (failure: Throwable) {
            primaryFailure = failure
            captureFailure(activity, state)
            throw failure
        } finally {
            try {
                try {
                    fault(false)
                } finally {
                    try {
                        observed.close()
                    } finally {
                        main { activity.finish() }
                    }
                }
            } catch (cleanupFailure: Throwable) {
                val failure = primaryFailure ?: throw cleanupFailure
                failure.addSuppressed(cleanupFailure)
            }
        }
    }

    private fun captureFailure(activity: MainActivity, state: PhotoEditorState) {
        // Called only inside the guarded disposable synthetic fixture, before cleanup.
        runCatching {
            // UiAutomation invokes the executable directly, without shell syntax.
            val command = "screencap -p /data/local/tmp/craftplan-save-ui-failure.png"
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use {
                it.readBytes()
            }
        }.onFailure { Log.w("CraftPlanSaveUiQa", "Screenshot capture failed: ${it.javaClass.simpleName}") }

        runCatching {
            val tree = failureTree(activity, state)
            val (output, input) = automation.executeShellCommandRw(
                "dd of=/data/local/tmp/craftplan-save-ui-tree.txt",
            )
            ParcelFileDescriptor.AutoCloseInputStream(output).use { response ->
                ParcelFileDescriptor.AutoCloseOutputStream(input).bufferedWriter().use { it.write(tree) }
                response.readBytes()
            }
        }.onFailure { Log.w("CraftPlanSaveUiQa", "Tree capture failed: ${it.javaClass.simpleName}") }
    }

    private fun failureTree(activity: MainActivity, state: PhotoEditorState): String {
        val context = instrumentation.targetContext
        val labels = listOf(
            R.string.document_saved, R.string.document_save_uncertain, R.string.document_retry,
            R.string.document_leave_warning, R.string.document_stay, R.string.document_leave,
        ).associate { context.resources.getResourceEntryName(it) to context.getString(it) }
        fun describe(value: CharSequence?): String {
            if (value.isNullOrEmpty()) return "absent"
            val matches = labels.mapNotNull { (name, label) ->
                when {
                    value.toString() == label -> "$name:exact"
                    value.contains(label) -> "$name:contained"
                    else -> null
                }
            }
            return matches.ifEmpty { listOf("redacted") }.joinToString(",")
        }

        return buildString {
            appendLine(main {
                val decor = activity.window.decorView
                val insets = decor.rootWindowInsets
                val safe = insets?.getInsetsIgnoringVisibility(
                    android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.displayCutout(),
                )
                "status=${state.saveStatus} pending=${state.hasUnsavedChanges} photoOpen=${state.photo != null} " +
                    "windowFocused=${decor.hasWindowFocus()} decor=${decor.width}x${decor.height} " +
                    "safeInsetsIgnoringVisibility=$safe orientation=${context.resources.configuration.orientation}"
            })
            fun dump(root: AccessibilityNodeInfo?) {
                if (root == null || root.packageName?.toString() != context.packageName) {
                    appendLine(if (root == null) "root=absent" else "root=foreign")
                    return
                }
                val queue = ArrayDeque<Pair<Int, AccessibilityNodeInfo>>()
                queue.addLast(-1 to root)
                var visited = 0
                var next = 1
                while (queue.isNotEmpty() && visited < 300) {
                    val (parent, node) = queue.removeFirst()
                    val bounds = Rect().also(node::getBoundsInScreen)
                    val index = visited++
                    appendLine("node=$index parent=$parent class=${node.className} bounds=$bounds " +
                        "visible=${node.isVisibleToUser} enabled=${node.isEnabled} clickable=${node.isClickable} " +
                        "children=${node.childCount} text=${describe(node.text)} desc=${describe(node.contentDescription)}")
                    for (child in 0 until node.childCount) {
                        if (next >= 300) break
                        node.getChild(child)?.let {
                            queue.addLast(index to it)
                            next++
                        }
                    }
                }
                appendLine("nodes=$visited capReached=${next >= 300}")
            }

            appendLine("activeRoot before explicit refresh")
            dump(automation.rootInActiveWindow)
            appendLine("activeRoot after explicit refresh cacheCleared=${clearNodeCache()}")
            dump(automation.rootInActiveWindow?.takeIf { it.refresh() })
            val info = automation.serviceInfo
            val originalFlags = info.flags
            try {
                info.flags = originalFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                automation.serviceInfo = info
                appendLine("interactive windows including nodes not marked important")
                for (window in automation.windows.take(12)) {
                    val bounds = Rect().also(window::getBoundsInScreen)
                    appendLine("window=${window.id} type=${window.type} layer=${window.layer} " +
                        "active=${window.isActive} focused=${window.isFocused} bounds=$bounds")
                    dump(window.root)
                }
            } finally {
                info.flags = originalFlags
                automation.serviceInfo = info
            }
        }
    }

    private fun <T> main(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private fun waitFor(description: String, evidence: () -> String = { "" }, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        fail("Timeout: $description. ${evidence()}")
    }

    private fun waitForNode(id: Int) {
        waitFor("visible UI node ${instrumentation.targetContext.resources.getResourceEntryName(id)}",
            { scan(id).evidence }) { node(id) != null }
    }

    private fun node(id: Int) = scan(id).node

    private fun clearNodeCache(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && automation.clearCache()

    private data class Scan(val node: AccessibilityNodeInfo?, val evidence: String, val complete: Boolean = false)

    private fun scan(id: Int): Scan {
        val context = instrumentation.targetContext
        val cacheCleared = clearNodeCache()
        val root = automation.rootInActiveWindow ?: return Scan(null, "activeRoot=absent cacheCleared=$cacheCleared")
        if (!root.refresh()) return Scan(null, "activeRoot=obsolete cacheCleared=$cacheCleared")
        if (root.packageName?.toString() != context.packageName) {
            return Scan(null, "activeRoot=foreign windowId=${root.windowId}")
        }
        val text = context.getString(id)
        // Compose exposes virtual descendants, but its provider does not implement
        // findAccessibilityNodeInfosByText. Walk the actual accessibility tree.
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        var visited = 0
        var hiddenMatches = 0
        var unavailable = 0
        while (queue.isNotEmpty() && visited < 1_000) {
            val candidate = queue.removeFirst()
            visited++
            // refresh() bypasses the client node cache, including on API 33.
            if (candidate !== root && !candidate.refresh()) {
                unavailable++
                continue
            }
            if (candidate.text?.toString() == text || candidate.contentDescription?.toString() == text) {
                if (candidate.isVisibleToUser) return Scan(candidate, "visible=true cacheCleared=$cacheCleared")
                hiddenMatches++
            }
            for (index in 0 until candidate.childCount) {
                val child = candidate.getChild(index, 0)
                if (child == null) unavailable++ else queue.addLast(child)
            }
        }
        return Scan(null, "activeRoot=app windowId=${root.windowId} visited=$visited " +
            "hiddenMatches=$hiddenMatches unavailable=$unavailable truncated=${queue.isNotEmpty()} " +
            "cacheCleared=$cacheCleared", complete = unavailable == 0 && queue.isEmpty())
    }

    private fun click(id: Int) {
        var target = scan(id).let { checkNotNull(it.node) { "Accessible control missing: $id. ${it.evidence}" } }
        while (!target.isClickable) {
            target = checkNotNull(target.getParent(0)) { "Clickable ancestor missing: $id" }
            assertTrue("Clickable ancestor became obsolete: $id", target.refresh())
        }
        assertTrue("Control is not visible and enabled: $id", target.isVisibleToUser && target.isEnabled)
        assertTrue("Accessibility click failed: $id", target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }
}
