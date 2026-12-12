package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Both ends of the pipe are ordinary app processes. Only the fixed Droidspaces invocation uses su. */
internal object DroidspacesCommand {
    fun run(argv: List<String>, timeoutSec: Long, bytes: ByteArray? = null, tar: List<String>? = null): Pair<Int, String> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec)
        val output = ByteArrayOutputStream()
        val ioError = AtomicReference<Exception?>()
        var source: Process? = null
        var guest: Process? = null
        fun remaining() = (deadline - System.nanoTime()).coerceAtLeast(0)
        fun drain(input: java.io.InputStream, capture: Boolean) = thread(isDaemon = true, name = "ds-drain") {
            try {
                input.use { stream ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = stream.read(buf)
                        if (n < 0) break
                        if (capture) output.write(buf, 0, minOf(n, 128 * 1024 - output.size()))
                    }
                }
            } catch (e: Exception) { ioError.compareAndSet(null, e) }
        }
        try {
            val p = ProcessBuilder(argv).redirectErrorStream(true).start().also { guest = it }
            val reader = drain(p.inputStream, true)
            val producer = tar?.let { ProcessBuilder(it).start() }.also { source = it }
            val tarErrors = producer?.let { it.outputStream.close(); drain(it.errorStream, false) }
            val writer = thread(isDaemon = true, name = "ds-stdin") {
                try {
                    p.outputStream.use { out ->
                        if (producer != null) sendArchive(out, producer)
                        else if (bytes != null) out.write(bytes)
                    }
                } catch (e: Exception) { ioError.compareAndSet(null, e) }
            }
            if (!p.waitFor(remaining(), TimeUnit.NANOSECONDS)) return -1 to "command timeout"
            for (pump in listOfNotNull(writer, reader, tarErrors)) {
                val ms = TimeUnit.NANOSECONDS.toMillis(remaining())
                if (ms > 0) pump.join(ms)
                if (pump.isAlive) return -1 to "pipe timeout"
            }
            val code = p.exitValue()
            if (code != 0) {
                // A failed local tar is the earliest possible cause; name it without echoing its stderr.
                val tarExit = producer?.takeIf { !it.isAlive && it.exitValue() != 0 }?.exitValue()
                if (tarExit != null) return code to (output.toString("UTF-8") + "\ndsh-host-tar-exit:$tarExit")
            }
            return if (code == 0 && ioError.get() != null) -1 to "pipe failed"
            else code to output.toString("UTF-8")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return -1 to "command interrupted"
        } catch (e: Exception) {
            return -1 to e.javaClass.simpleName
        } finally {
            // Never close a synchronized stream on this deadline thread while its pump is blocked.
            // Terminating the direct tar and su clients lets their own pumps close the descriptors.
            for (p in listOfNotNull(source, guest)) if (p.isAlive) {
                // Some Process implementations synchronously close stdin in destroyForcibly().
                // A surviving pipe holder must not keep the caller past its deadline.
                thread(isDaemon = true, name = "ds-cancel") { runCatching { p.destroyForcibly() } }
            }
        }
    }

    private fun sendArchive(out: OutputStream, tar: Process) {
        val digest = MessageDigest.getInstance("SHA-256")
        val framed = DataOutputStream(out.buffered(64 * 1024))
        tar.inputStream.use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                framed.writeInt(n)
                framed.write(buf, 0, n)
                digest.update(buf, 0, n)
            }
        }
        check(tar.waitFor() == 0) { "source tar failed" }
        // A syntactically complete prefix of a failed tar is not a successful transfer.
        framed.writeInt(0)
        framed.write(digest.digest())
        framed.flush()
    }
}
