package cz.craftplan.app

import android.app.Application
import android.content.Intent
import android.os.Build
import android.graphics.Rect
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Exercises the actual lazy grid and real thumbnail loader against a private QA Room workspace. */
internal fun checkGalleryDeviceLoad(storage: DocumentStorage, count: Int, first: PhotoId,
    expected: List<PhotoDimension>, firstMediaForMissingCheck: File? = null) {
    val inst = InstrumentationRegistry.getInstrumentation()
    val app = inst.targetContext.applicationContext as Application
    check(app.wideBackupEnabled() && Build.MODEL == "SM-X936B" &&
        InstrumentationRegistry.getArguments().getString("craftplanGalleryLoadQa") == "true")
    val owners = ViewModelStore()
    val automation = inst.uiAutomation
    val activity = inst.startActivitySync(Intent(app, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
    lateinit var state: PhotoEditorState
    val frames = ConcurrentLinkedQueue<Long>()
    val measuring = AtomicBoolean(false)
    val thread = HandlerThread("gallery-qa-frames").apply { start() }
    val collect = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
        val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
        if (measuring.get() && total >= 0L) frames.add(total)
    }
    fun <T> onMain(action: () -> T): T {
        var result: T? = null
        inst.runOnMainSync { result = action() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
    try {
        val start = SystemClock.elapsedRealtime()
        val pssStart = Debug.getPss()
        inst.runOnMainSync {
            state = PhotoEditorState(app, storage.synthetic, storage)
            owners.put("isolated-gallery-load", state)
            state.chooseOrganizationViewMode(OrganizationViewMode.LARGE)
            activity.window.addOnFrameMetricsAvailableListener(collect, Handler(thread.looper))
            activity.setContent {
                MaterialTheme {
                    OrganizationHome(state, Modifier, onCapture = {}, onBuiltInCapture = {}, onCameraSeries = {},
                        onStopCameraWait = {})
                }
            }
            state.refreshImports()
        }
        fun nodes(): List<AccessibilityNodeInfo> {
            if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
            val root = automation.rootInActiveWindow ?: return emptyList()
            if (root.packageName?.toString() != app.packageName) return emptyList()
            val pending = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            val result = mutableListOf<AccessibilityNodeInfo>()
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                if (node.isVisibleToUser && node.packageName?.toString() == app.packageName) result.add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
            }
            return result
        }
        fun waitNode(stage: String, find: () -> AccessibilityNodeInfo?): AccessibilityNodeInfo {
            val until = SystemClock.uptimeMillis() + 12_000
            while (SystemClock.uptimeMillis() < until) {
                find()?.let { return it }
                SystemClock.sleep(20)
            }
            error("Gallery QA $count: exact control not visible: $stage")
        }
        fun label(value: String) = waitNode(value) {
            nodes().firstOrNull { it.text?.toString() == value || it.contentDescription?.toString() == value }
        }
        fun click(node: AccessibilityNodeInfo) {
            var n: AccessibilityNodeInfo? = node
            while (n != null && !n.isClickable && n.packageName?.toString() == app.packageName) n = n.parent
            check(n != null && n.isVisibleToUser && n.isEnabled && n.packageName?.toString() == app.packageName &&
                n.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        val tile1 = app.getString(R.string.import_open_confirmed, 1)
        label(tile1)
        val homeMs = SystemClock.elapsedRealtime() - start
        check(onMain { state.importedPhotos.confirmed.size } == count)
        val openGallery = label(app.getString(R.string.organization_gallery))
        val galleryStart = SystemClock.elapsedRealtime()
        click(openGallery)
        val source = app.getString(R.string.organization_gallery_show, app.getString(R.string.organization_all_photos))
        label(source)
        label(tile1)
        val galleryMs = SystemClock.elapsedRealtime() - galleryStart
        fun mode(id: Int) = app.getString(R.string.organization_view_mode, app.getString(id))
        val transitions = linkedMapOf<String, Long>()
        var modeId = R.string.organization_view_large
        for ((key, to) in listOf(
            "small" to R.string.organization_view_small, "list" to R.string.organization_view_list,
            "names" to R.string.organization_view_names, "large" to R.string.organization_view_large,
        )) {
            click(label(mode(modeId)))
            val choice = label(app.getString(to))
            val begin = SystemClock.elapsedRealtime()
            click(choice)
            label(mode(to))
            label(tile1)
            label(source)
            transitions[key] = SystemClock.elapsedRealtime() - begin
            modeId = to
        }
        if (firstMediaForMissingCheck != null) {
            fun readOnlyPreview(result: Int) {
                val longClick = AccessibilityNodeInfo.ACTION_LONG_CLICK
                val tile = label(tile1)
                var actionNode: AccessibilityNodeInfo? = tile
                while (actionNode != null && actionNode.actionList.none { it.id == longClick }) {
                    actionNode = actionNode.parent
                }
                val selectionTarget = checkNotNull(actionNode)
                check(selectionTarget.packageName?.toString() == app.packageName &&
                    selectionTarget.performAction(longClick))
                click(label(app.getString(R.string.organization_selection_actions)))
                click(label(app.getString(R.string.organization_photo_preview)))
                label(app.getString(result))
                check(onMain { state.currentPhoto == null })
                click(label(app.getString(android.R.string.ok)))
                click(label(app.getString(R.string.cancel_value)))
                label(tile1)
            }
            val media = firstMediaForMissingCheck.toPath()
            val withheld = media.resolveSibling(media.fileName.toString() + ".gallery-qa-withheld")
            check(Files.isRegularFile(media) && !Files.exists(withheld))
            val digest = sha256(Files.readAllBytes(media))
            readOnlyPreview(R.string.organization_photo_preview_read_only)
            Files.move(media, withheld)
            try {
                readOnlyPreview(R.string.organization_photo_preview_unavailable)
                check(!Files.exists(media) && sha256(Files.readAllBytes(withheld)) == digest)
                check(onMain { state.importedPhotos.confirmed.size == count })
            } finally {
                Files.move(withheld, media)
            }
            readOnlyPreview(R.string.organization_photo_preview_read_only)
            check(sha256(Files.readAllBytes(media)) == digest)
            inst.sendStatus(2, Bundle().apply {
                putString("stream", "\nCRAFTPLAN_GALLERY_READ_ONLY_MISSING_VERIFIED\n")
            })
        }
        if (InstrumentationRegistry.getArguments().getString("craftplanGalleryDragQa") == "true") {
            check(count == 10)
            click(label(mode(modeId)))
            click(label(app.getString(R.string.organization_view_names)))
            label(mode(R.string.organization_view_names))
            val tile3 = app.getString(R.string.import_open_confirmed, 3)
            fun centerY(value: String) = Rect().also { label(value).getBoundsInScreen(it) }.exactCenterY()
            val x = Rect().also { label(tile3).getBoundsInScreen(it) }.exactCenterX()
            val from = centerY(tile3)
            val to = centerY(tile1)
            check(from > to)
            fun swipe(holdMs: Long) {
                val down = SystemClock.uptimeMillis()
                fun event(action: Int, y: Float) {
                    val motion = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                    try {
                        motion.source = InputDevice.SOURCE_TOUCHSCREEN
                        check(automation.injectInputEvent(motion, true))
                    } finally { motion.recycle() }
                }
                event(MotionEvent.ACTION_DOWN, from)
                try {
                    SystemClock.sleep(holdMs)
                    for (step in 1..8) {
                        event(MotionEvent.ACTION_MOVE, from + (to - from) * step / 8f)
                        SystemClock.sleep(22)
                    }
                } finally { event(MotionEvent.ACTION_UP, to) }
            }
            swipe(ViewConfiguration.getLongPressTimeout().toLong() + 180L)
            label(app.getString(R.string.organization_selection_count, 3))
            val selectedLabels = nodes().filter { it.isSelected }.mapNotNull { it.text?.toString()?.removePrefix("✓  ") }.toSet()
            check((1..3).all { app.getString(R.string.import_open_confirmed, it) in selectedLabels })
            click(label(app.getString(R.string.cancel_value)))
            label(tile3)
            swipe(0)
            SystemClock.sleep(450)
            check(nodes().none { it.text?.toString()?.startsWith(app.getString(R.string.organization_selection_count, 1)
                .substringBeforeLast(' ')) == true })
            check(onMain { state.currentPhoto == null })
            click(label(mode(R.string.organization_view_names)))
            click(label(app.getString(R.string.organization_view_large)))
            label(mode(R.string.organization_view_large))
            inst.sendStatus(2, Bundle().apply {
                putString("stream", "\nCRAFTPLAN_GALLERY_HOLD_DRAG_AND_NORMAL_SWIPE_VERIFIED\n")
            })
        }
        click(label(tile1))
        val openDeadline = SystemClock.uptimeMillis() + 12_000
        while (onMain { state.currentPhoto?.id } == null && SystemClock.uptimeMillis() < openDeadline) {
            SystemClock.sleep(30)
        }
        check(onMain { state.currentPhoto?.id == first && state.scene.dimensions == expected }) {
            "Gallery opened different photo or kóty at $count"
        }
        inst.runOnMainSync { state.closePhoto() }
        label(tile1)
        // Track the set of actually rendered photo labels, not merely a scroll request.
        val tileTexts = (1..count).map { app.getString(R.string.import_open_confirmed, it) }.toHashSet()
        fun visiblePhotos() = nodes().mapNotNull { it.text?.toString() }.filter { it in tileTexts }.toSet()
        val before = visiblePhotos()
        val forward = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.id
        val observed = linkedSetOf<String>()
        measuring.set(true)
        try {
            for (step in 0 until if (count < 100) 2 else 12) {
                val container = nodes().firstOrNull { it.isScrollable && it.actionList.any { a -> a.id == forward } }
                    ?: break
                if (!container.performAction(forward)) break
                SystemClock.sleep(210)
                observed += visiblePhotos()
            }
        } finally { measuring.set(false) }
        val added = observed - before
        if (count >= 100) check(added.isNotEmpty()) { "Gallery viewport did not advance at $count" }
        if (InstrumentationRegistry.getArguments().getString("craftplanGalleryTransferQa") == "true") {
            check(count == 10)
            val action = AccessibilityNodeInfo.ACTION_LONG_CLICK
            fun text(id: Int) = app.getString(id)
            fun press(id: Int) = click(label(text(id)))
            fun assignName(name: String) {
                val setText = AccessibilityNodeInfo.ACTION_SET_TEXT
                val field = waitNode("organization name") {
                    nodes().firstOrNull { it.isEditable && it.actionList.any { a -> a.id == setText } }
                }
                check(field.performAction(setText, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, name)
                }))
            }
            fun selectThree(copy: Boolean = false) {
                val tile = waitNode(tile1) {
                    var n = nodes().firstOrNull { it.text?.toString() == tile1 }
                    while (n != null && n.actionList.none { it.id == action }) n = n.parent
                    n
                }
                check(tile.performAction(action))
                click(label(app.getString(R.string.import_open_confirmed, 2)))
                click(label(app.getString(R.string.import_open_confirmed, 3)))
                label(app.getString(R.string.organization_selection_count, 3))
                press(R.string.organization_selection_actions)
                press(if (copy) R.string.organization_copy_photos else R.string.organization_move_photos)
            }
            press(R.string.organization_back)
            click(label(mode(R.string.organization_view_large)))
            press(R.string.organization_view_names)
            label(mode(R.string.organization_view_names))
            val ids = onMain { state.importedPhotos.confirmed.take(3) }
            check(ids.size == 3)
            label(text(R.string.organization_jobs))
            selectThree()
            label(text(R.string.organization_move_no_destinations))
            press(R.string.organization_new_job)
            label(text(R.string.organization_choose_customer))
            press(R.string.organization_new_customer)
            assignName("QA zákazník")
            press(R.string.organization_continue_to_job)
            assignName("QA zakázka")
            press(R.string.organization_save_job)
            label(app.getString(R.string.organization_selection_count, 3))
            click(label("QA zákazník / QA zakázka"))
            press(R.string.organization_move_confirm)
            label(text(R.string.organization_jobs))
            val job = onMain { state.organizationNodes.orEmpty().single { it.kind == OrganizationKind.JOB } }
            val placement = checkNotNull(storage.organization)
            check(kotlinx.coroutines.runBlocking { ids.all { placement.placement(it) == job.id } })
            press(R.string.organization_jobs)
            click(label("QA zákazník"))
            label(text(R.string.organization_kind_customer))
            label(text(R.string.organization_new_job))
            check(nodes().none { it.text?.toString() == text(R.string.organization_new_folder) })
            click(label("QA zakázka"))
            label(text(R.string.organization_kind_job))
            press(R.string.organization_new_folder)
            assignName("QA složka")
            press(R.string.organization_save_folder)
            label("QA složka")
            label(text(R.string.organization_kind_folder))
            press(R.string.organization_back)
            selectThree()
            click(label("QA zákazník / QA zakázka / QA složka"))
            press(R.string.organization_move_confirm)
            label(text(R.string.organization_back))
            val folder = onMain { state.organizationNodes.orEmpty().single { it.kind == OrganizationKind.FOLDER } }
            check(kotlinx.coroutines.runBlocking { ids.all { placement.placement(it) == folder.id } })
            click(label("QA složka"))
            label(app.getString(R.string.import_open_confirmed, 3))
            selectThree(copy = true)
            val customerPath = "QA zákazník / " + text(R.string.organization_unassigned)
            click(label(customerPath))
            press(R.string.organization_copy_confirm)
            label(text(R.string.organization_copy_committed))
            label(app.getString(R.string.organization_move_destination, customerPath))
            val work = onMain { checkNotNull(state.organizationCopyWork) }
            val receipt = checkNotNull(work.receipt)
            val customer = onMain { state.organizationNodes.orEmpty().single { it.kind == OrganizationKind.CUSTOMER } }
            check(receipt.destination == customer.id)
            check(kotlinx.coroutines.runBlocking {
                ids.all { placement.placement(it) == folder.id } &&
                    receipt.origins.size == 3 && receipt.origins.all { placement.placement(PhotoId(it.targetId)) == customer.id }
            })
            inst.sendStatus(2, Bundle().apply {
                putString("stream", "\nCRAFTPLAN_THREE_PHOTOS_MOVED_TO_NEW_JOB_AND_FOLDER\n")
            })
        }
        val samples = frames.sorted()
        val p95Us = samples.getOrNull((samples.size * 0.95).toInt().coerceAtMost(samples.lastIndex))
            ?.div(1000L) ?: -1
        val metrics = "count=$count home_ms=$homeMs gallery_ms=$galleryMs " +
            transitions.entries.joinToString(" ") { (mode, ms) -> "$mode=$ms" } +
            " newly_visible=" + added.size + " frames=" + samples.size + " p95_us=$p95Us" +
            " pss_start_kib=$pssStart pss_after_kib=" + Debug.getPss()
        inst.sendStatus(2, Bundle().apply { putString("stream", "\nCRAFTPLAN_GALLERY_LOAD $metrics\n") })
    } finally {
        measuring.set(false)
        inst.runOnMainSync {
            activity.window.removeOnFrameMetricsAvailableListener(collect)
            owners.clear()
            activity.finish()
        }
        thread.quitSafely()
        val expires = SystemClock.uptimeMillis() + 5_000
        while (!onMain { activity.isDestroyed } && SystemClock.uptimeMillis() < expires) SystemClock.sleep(30)
        check(onMain { activity.isDestroyed })
    }
}
