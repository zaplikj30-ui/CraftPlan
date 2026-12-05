package cz.craftplan.app

import android.content.Context
import android.os.Build
import androidx.room3.useReaderConnection
import androidx.sqlite.async.step
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The same harness runs under each APK; the first writes through real M1 storage,
 * the second only reads those bytes after Android has installed the update. */
class SignedUpgradeRehearsalQaTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val marker get() = File(context.filesDir, "upgrade-qa-baseline.json")

    private fun admit(version: Long) {
        check(context.packageName == "cz.craftplan.app.m1m2upgradeqa" && Build.MODEL == "SM-X936B" &&
            InstrumentationRegistry.getArguments().getString("craftplanSignedUpgradeQa") == "true")
        assertEquals(version, context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode)
    }

    private fun db() = openDocumentDatabase(context, File(context.filesDir, "m1-documents.db"))

    private suspend fun evidence(ids: List<PhotoId>, schema: Long): JSONObject {
        val storage = AppDocumentStorage.get(context)
        assertEquals(ids.toSet(), storage.imports.list().confirmed.toSet())
        val database = db()
        return try {
            database.useReaderConnection { reader ->
                reader.usePrepared("PRAGMA user_version") {
                    check(it.step())
                    assertEquals(schema, it.getLong(0))
                }
            }
            JSONObject().put("photos", JSONArray().apply {
                for (id in ids) {
                    val opened = storage.imports.open(id)
                    assertFalse(opened.recovered)
                    val revisionCount = database.documents().revisionCount(id.documentId)
                    assertEquals(2L, revisionCount)
                    var next = opened.version.revisionId
                    val revisions = JSONArray()
                    while (next != null) {
                        check(revisions.length() < revisionCount)
                        val row = checkNotNull(database.documents().revision(next))
                        assertEquals(id.documentId, row.documentId)
                        assertEquals(opened.version.storageGeneration, row.storageGeneration)
                        assertEquals(row.snapshotDigest, sha256(row.snapshot))
                        revisions.put(JSONObject().put("id", row.revisionId)
                            .put("operation", row.saveOperationId).put("digest", row.snapshotDigest))
                        next = row.previousRevisionId
                    }
                    assertEquals(revisionCount, revisions.length().toLong())
                    put(JSONObject().put("id", id.documentId).put("generation", opened.version.storageGeneration)
                        .put("media", sha256(opened.photoBytes)).put("revisions", revisions))
                }
            })
        } finally { database.close() }
    }

    @Test
    fun writeRealM1Workspace() = runBlocking {
        admit(1266L)
        check(context.filesDir.listFiles().orEmpty().none {
            it.name.startsWith("m1-documents.db") || it.name == marker.name || it.name.startsWith("photo-")
        }) { "Expected a new disposable upgrade package; no existing data will be reset" }
        val storage = AppDocumentStorage.get(context)
        val lengths = listOf("1/3 in", "605 mm")
        val ids = withContext(Dispatchers.IO) {
            lengths.map { length ->
                val candidate = context.resources.openRawResource(R.raw.synthetic_workbench).use { storage.imports.receive(it) }
                val preview = storage.imports.preview(candidate, newExternalImport = true)
                val working = try {
                    storage.imports.confirmPreview(preview, PhotoConfirmation.EXPLICIT)
                } finally { preview.bitmap.recycle() }
                val id = working.snapshot.photo.id
                val dimension = PhotoDimension(UUID.randomUUID(), id, PhotoAnchor(0.1f, 0.3f), PhotoAnchor(0.8f, 0.4f),
                    note = "Synthetic upgrade witness").withManualLength(length)
                val request = DocumentSave(working.version, 2, working.snapshot.copy(dimensions = listOf(dimension)))
                val saved = storage.imports.save(request)
                val opened = storage.imports.open(id)
                assertEquals(saved.version, opened.version)
                assertEquals(ManualLengthMeasurement.parse(length), opened.snapshot.dimensions.single().measurement)
                id
            }
        }
        val before = evidence(ids, 2)
        withContext(Dispatchers.IO) {
            java.nio.channels.FileChannel.open(marker.toPath(), CREATE_NEW, WRITE).use { ch ->
                val bytes = java.nio.ByteBuffer.wrap(before.toString().toByteArray(Charsets.UTF_8))
                while (bytes.hasRemaining()) ch.write(bytes)
                ch.force(true)
            }
            syncPrivateDirectory(context.filesDir)
        }
        println("CRAFTPLAN_UPGRADE_REAL_M1_STORED photos=2 revisions=4")
    }

    @Test
    fun readMigratedM2Workspace() = runBlocking {
        admit(1267L)
        check(marker.isFile && marker.length() in 1..8192)
        val before = JSONObject(Files.readString(marker.toPath()))
        val photos = before.getJSONArray("photos")
        assertEquals(2, photos.length())
        val ids = List(photos.length()) { PhotoId(photos.getJSONObject(it).getString("id")) }
        val activity = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
        try {
            val after = evidence(ids, 17)
            assertEquals(before.toString(), after.toString())
            val opened = ids.map { AppDocumentStorage.get(context).imports.open(it) }
            assertEquals(listOf("1/3 in", "605 mm").map { ManualLengthMeasurement.parse(it) },
                opened.map { it.snapshot.dimensions.single().measurement })
            afterM2Startup(context)
            println("CRAFTPLAN_UPGRADE_M2_MATCHED photos=2 revisions=4")
        } finally { inst.runOnMainSync { activity.finishAndRemoveTask() } }
    }

    private suspend fun afterM2Startup(context: Context) {
        val storage = AppDocumentStorage.get(context)
        check(context.isolatedM1M2UpgradeRehearsalEnabled() && context.isolatedM2BackupRecoveryOnlyQaEnabled())
        StandardBackupRestartUi(inst.uiAutomation, context).await(R.string.organization_menu)
        val organization = checkNotNull(storage.organization)
        assertTrue(organization.nodes().isEmpty())
        for (id in storage.imports.list().confirmed) assertNull(organization.placement(id))
    }
}
