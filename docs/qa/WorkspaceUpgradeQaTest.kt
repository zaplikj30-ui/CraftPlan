package cz.craftplan.app

import android.content.Context
import android.os.Build
import androidx.room3.useReaderConnection
import androidx.sqlite.async.step
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Separate Android install/upgrade QA. Never open the user's CraftPlan package. */
class WorkspaceUpgradeQaTest {
    private val context get(): Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile get() = File(context.filesDir, "m1-documents.db")

    private fun guard(version: Long): File {
        val token = InstrumentationRegistry.getArguments().getString("craftplanWorkspaceUpgradeQa").orEmpty()
        check(BuildConfig.DEBUG && Build.MODEL == "SM-X936B" &&
            context.packageName == "cz.craftplan.app.workspaceupgradeqa" && token.matches(Regex("[a-f0-9]{32}")))
        check(context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode == version)
        return File(context.filesDir, "workspace-upgrade-$token.json")
    }

    private val DocumentSave.ack get() = DocumentAck(operationId, editGeneration,
        DocumentVersion(base.storageGeneration, targetId))

    @Test
    fun seedWithM1() = runBlocking {
        val proof = guard(1266L)
        check(!proof.exists() && !dbFile.exists())
        val imports = AppDocumentStorage.get(context).imports
        assertTrue(imports.list().confirmed.isEmpty())
        val jpeg = context.resources.openRawResource(R.raw.synthetic_workbench).use { it.readBytes() }
        val candidate = imports.receive(jpeg.inputStream())
        val preview = previewJpeg(candidate, jpeg, null)
        preview.bitmap.recycle()
        val open = imports.confirm(candidate, preview.photo)

        val dimension = PhotoDimension(UUID.randomUUID(), candidate.photoId,
            PhotoAnchor(0.1f, 0.2f), PhotoAnchor(0.8f, 0.5f), note = "Izolovaná zkouška přechodu")
        val firstSnapshot = open.snapshot.copy(dimensions = listOf(dimension.withManualLength("605 mm")))
        val first = DocumentSave(open.version, 1, firstSnapshot)
        val firstAck = imports.save(first)
        assertEquals(first.ack, firstAck)
        val exact = dimension.withManualLength("1/3 in")
        val zero = dimension.copy(id = UUID.randomUUID(), start = PhotoAnchor(0.3f, 0.3f))
            .withManualLength("0 mm")
        assertNotNull(exact.measurement)
        assertNotNull(zero.measurement)
        val finalSnapshot = open.snapshot.copy(dimensions = listOf(exact, zero))
        val second = DocumentSave(firstAck.version, 2, finalSnapshot)
        assertEquals(second.ack, imports.save(second))
        val reopened = imports.open(candidate.photoId)
        assertFalse(reopened.recovered)
        assertArrayEquals(jpeg, reopened.photoBytes)
        assertEquals(finalSnapshot, reopened.snapshot)
        val proofJson = JSONObject().put("id", candidate.photoId.name)
            .put("generation", reopened.version.storageGeneration).put("head", second.targetId)
            .put("previous", first.targetId).put("sha", sha256(jpeg))
            .put("firstSnap", sha256(SnapshotCodec.encode(firstSnapshot)))
            .put("lastSnap", sha256(SnapshotCodec.encode(finalSnapshot)))
            .put("uid", context.applicationInfo.uid)
        inspect(proofJson, 2L)
        proof.outputStream().use { out ->
            out.write(proofJson.toString().encodeToByteArray())
            out.fd.sync()
        }
        syncPrivateDirectory(context.filesDir)
        Unit
    }

    @Test
    fun verifyAfterM2Update() = runBlocking {
        val proof = guard(1267L)
        check(proof.isFile && dbFile.isFile)
        val saved = JSONObject(proof.readText())
        assertEquals(saved.getInt("uid"), context.applicationInfo.uid)
        val id = PhotoId(saved.getString("id"))
        val imports = AppDocumentStorage.get(context).imports
        assertEquals(listOf(id), imports.list().confirmed)
        val opened = imports.open(id)
        assertFalse(opened.recovered)
        assertEquals(saved.getString("generation"), opened.version.storageGeneration)
        assertEquals(saved.getString("head"), opened.version.revisionId)
        assertEquals(saved.getString("sha"), sha256(opened.photoBytes))
        assertEquals(saved.getString("lastSnap"), sha256(SnapshotCodec.encode(opened.snapshot)))
        assertEquals(2, opened.snapshot.dimensions.size)
        assertEquals(opened.snapshot.dimensions[0].copy(measurement = null).withManualLength("1/3 in").measurement,
            opened.snapshot.dimensions[0].measurement)
        assertEquals(opened.snapshot.dimensions[1].copy(measurement = null).withManualLength("0 mm").measurement,
            opened.snapshot.dimensions[1].measurement)
        inspect(saved, 15L)
    }

    private suspend fun inspect(saved: JSONObject, schema: Long) {
        val db = openDocumentDatabase(context, dbFile)
        try {
            db.useReaderConnection { reader ->
                reader.usePrepared("PRAGMA user_version") {
                    assertTrue(it.step())
                    assertEquals(schema, it.getLong(0))
                }
                reader.usePrepared("PRAGMA foreign_key_check") { assertFalse(it.step()) }
            }
            val docs = db.documents()
            val id = saved.getString("id")
            val first = checkNotNull(docs.revision(saved.getString("previous")))
            val last = checkNotNull(docs.revision(saved.getString("head")))
            assertEquals(id, first.documentId)
            assertEquals(id, last.documentId)
            assertEquals(first.revisionId, last.previousRevisionId)
            assertEquals(saved.getString("firstSnap"), sha256(first.snapshot))
            assertEquals(saved.getString("lastSnap"), sha256(last.snapshot))
            val count = docs.revisionCount(id)
            if (saved.has("count")) assertEquals(saved.getLong("count"), count)
            else saved.put("count", count)
        } finally { db.close() }
    }
}
