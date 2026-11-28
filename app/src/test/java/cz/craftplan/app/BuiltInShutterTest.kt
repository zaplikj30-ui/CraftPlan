package cz.craftplan.app

import java.io.File
import java.nio.file.NoSuchFileException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BuiltInShutterTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun onePressAndOneTerminalCallbackPerAttempt() {
        val shutter = BuiltInShutter()
        assertFalse(shutter.complete())
        assertFalse(shutter.started)
        assertTrue(shutter.begin())
        assertTrue(shutter.writing)
        assertFalse(shutter.begin())
        assertTrue(shutter.complete())
        assertFalse(shutter.writing)
        assertFalse(shutter.complete())
        assertFalse(shutter.begin())
    }

    @Test
    fun interruptedAttemptRejectsLateCallbackAndCannotBeReused() {
        val shutter = BuiltInShutter()
        assertTrue(shutter.begin())
        shutter.interrupt()
        assertTrue(shutter.started)
        assertFalse(shutter.complete())
        assertFalse(shutter.begin())
    }

    @Test
    fun recoveryCannotReadOrRemoveOutputUntilTheWriterCallbackReleasesItsLease() {
        val root = folder.newFolder()
        val store = CameraCaptureStore(File(root, CameraCaptureStore.DIRECTORY)) {}
        val id = store.begin()
        val shutter = BuiltInShutter()
        assertTrue(shutter.begin())
        val lease = checkNotNull(BuiltInCaptureWrites.claim(id))
        lease.use {
            shutter.interrupt()
            assertFalse(shutter.complete())
            assertTrue(BuiltInCaptureWrites.claim(id) == null)
            assertThrows(ImportValidationFailure::class.java) { store.readOutput(id) { it.read() } }
            assertThrows(ImportValidationFailure::class.java) { store.discardEmpty(id) }
            assertThrows(ImportValidationFailure::class.java) { store.remove(id) }
            assertTrue(store.hasOutput(id))
        }
        assertTrue(store.readOutput(id) { it.read() } == -1)
    }

    @Test
    fun cameraCanWriteOnlyToAnExistingUnusedReservation() {
        val root = folder.newFolder()
        val store = CameraCaptureStore(File(root, CameraCaptureStore.DIRECTORY)) {}
        val id = store.begin()
        val output = CameraCaptureStore.unusedOutputFile(root, id)
        assertTrue(output.isFile)
        output.writeBytes(byteArrayOf(11, 12))
        assertThrows(IllegalStateException::class.java) { CameraCaptureStore.unusedOutputFile(root, id) }
        assertTrue(output.readBytes().contentEquals(byteArrayOf(11, 12)))
        assertTrue(output.delete())
        assertThrows(NoSuchFileException::class.java) { CameraCaptureStore.unusedOutputFile(root, id) }
        assertTrue(output.mkdir())
        assertThrows(IllegalStateException::class.java) { CameraCaptureStore.unusedOutputFile(root, id) }
    }
}
