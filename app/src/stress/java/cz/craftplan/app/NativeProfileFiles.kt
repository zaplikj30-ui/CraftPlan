package cz.craftplan.app

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Only accepts a completed system profiling result, never a document or photo. */
internal object NativeProfileFiles {
    fun result(filesDir: File): File = File(filesDir, "craftplan-native-profile.perfetto-trace")

    fun publish(filesDir: File, path: String): File {
        val root = File(filesDir, "profiling").canonicalFile
        val source = File(path).canonicalFile
        val destination = result(filesDir)
        require(source.parentFile == root && source.isFile && source.length() > 0) {
            "Missing or unexpected profiling result"
        }
        check(!destination.exists()) { "Previous profile must be removed explicitly" }
        // Both paths are inside app files. No fallback to a non-atomic copy.
        // On failure the original system output is left alone.
        Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return destination
    }
}
