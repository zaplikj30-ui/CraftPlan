package cz.craftplan.app

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.WRITE

/** Writes only the caller's existing empty reservation. Caller holds the capture write lease. */
internal fun writeFastCameraOutput(target: File, encoded: ByteArray) {
    require(encoded.isNotEmpty())
    FileChannel.open(target.toPath(), WRITE, NOFOLLOW_LINKS).use { channel ->
        check(channel.size() == 0L)
        val data = ByteBuffer.wrap(encoded)
        while (data.hasRemaining()) check(channel.write(data) > 0)
        channel.force(true)
    }
}
