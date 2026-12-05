package cz.craftplan.app

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.Objects
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal class BackupProviderReadPending : IOException("A previous backup source is still closing or not responding")

/** One document reader per app process. The worker has no workspace, output
 * file, or publication callback. Only the caller writes to the existing restore
 * stage. Cancellation abandons the reader immediately, but retains its slot
 * until the provider returns and the reader has closed its own descriptor. */
internal class PortableBackupProviderRead {
    private val active = AtomicBoolean()

    fun open(checkpoint: () -> Unit, openProvider: () -> PortableBackupSizedSource): PortableBackupSizedSource {
        checkpoint()
        if (!active.compareAndSet(false, true)) {
            checkpoint()
            throw BackupProviderReadPending()
        }
        val channel = ReadChannel()
        try {
            thread(name = "CraftPlan-backup-source", isDaemon = true) {
                val terminal = try {
                    if (!channel.closed.get()) {
                        openProvider().use { source -> channel.serve(source) }
                    }
                    Message.End
                } catch (failure: Throwable) {
                    Message.Failed(failure)
                } finally {
                    active.set(false)
                }
                channel.send(terminal)
            }
        } catch (failure: Throwable) {
            active.set(false)
            throw failure
        }
        try {
            val info = channel.await(checkpoint) as Message.Header
            return PortableBackupSizedSource(channel.consumer(checkpoint), info.bytes)
        } catch (failure: Throwable) {
            channel.stop()
            throw failure
        }
    }

    private sealed interface Message {
        data class Header(val bytes: Long?) : Message
        data class Chunk(val buffer: ByteArray, val count: Int) : Message
        data class Failed(val cause: Throwable) : Message
        data object End : Message
    }

    private class ReadChannel {
        val closed = AtomicBoolean()
        private val demand = Semaphore(0)
        private val replies = ArrayBlockingQueue<Message>(1)

        fun stop() {
            if (closed.compareAndSet(false, true)) demand.release()
        }

        fun send(reply: Message) {
            if (!closed.get()) check(replies.offer(reply)) { "Unconsumed backup source reply" }
        }

        fun serve(source: PortableBackupSizedSource) {
            if (closed.get()) return
            send(Message.Header(source.knownBytes))
            val buffer = ByteArray(256 * 1024)
            while (!closed.get()) {
                demand.acquire()
                if (closed.get()) return
                val count = source.read(buffer)
                if (count < 0) return
                if (count == 0) throw IOException("Backup source did not advance")
                // Reuse is safe: the sole consumer asks for another chunk
                // only after copying the last byte of this chunk away.
                send(Message.Chunk(buffer, count))
            }
        }

        fun await(checkpoint: () -> Unit): Message {
            while (true) {
                checkpoint()
                check(!closed.get())
                val reply = try {
                    replies.poll(50, TimeUnit.MILLISECONDS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Waiting for backup source was interrupted").apply {
                        initCause(interrupted)
                    }
                }
                checkpoint()
                if (reply is Message.Failed) throw reply.cause
                if (reply != null) return reply
            }
        }

        fun consumer(checkpoint: () -> Unit): InputStream = object : InputStream() {
            private var chunk: Message.Chunk? = null
            private var offset = 0
            private var eof = false
            private val single = ByteArray(1)

            override fun read(): Int =
                if (read(single, 0, 1) == -1) -1 else single[0].toInt() and 0xff

            override fun read(target: ByteArray, from: Int, length: Int): Int {
                Objects.checkFromIndexSize(from, length, target.size)
                checkpoint()
                if (closed.get()) throw IOException("Backup source has been closed")
                if (length == 0) return 0
                if (eof) return -1
                if (chunk == null) {
                    demand.release()
                    when (val next = await(checkpoint)) {
                        is Message.Chunk -> { chunk = next; offset = 0 }
                        Message.End -> { eof = true; return -1 }
                        else -> error("Invalid backup source reply")
                    }
                }
                val current = checkNotNull(chunk)
                val count = minOf(length, current.count - offset)
                current.buffer.copyInto(target, from, offset, offset + count)
                offset += count
                if (offset == current.count) chunk = null
                return count
            }

            override fun close() { stop() }
        }
    }
}
