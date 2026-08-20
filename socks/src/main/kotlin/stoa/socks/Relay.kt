package stoa.socks

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bidirectional byte pump between an established client and remote.
 *
 * Design for long-running stability:
 * - Two blocking pumps: client->remote on the calling thread, remote->client on [Executor].
 * - One fixed buffer per direction, reused for the connection's lifetime (zero
 *   steady-state allocation on the data path).
 * - TCP half-close honoured: EOF in one direction only shuts down the peer's output,
 *   the opposite direction keeps flowing (required by curl/browsers).
 * - Any transport error aborts both sides immediately; [run] always returns with both
 *   duplexes closed, so callers cannot leak sockets or threads.
 */
class Relay(private val bufferSize: Int = DEFAULT_BUFFER_SIZE) {

    interface Meter {
        fun onClientToRemote(bytes: Int)
        fun onRemoteToClient(bytes: Int)
    }

    fun run(client: Duplex, remote: Duplex, executor: Executor, meter: Meter? = null) {
        val aborted = AtomicBoolean(false)
        val remoteDone = CountDownLatch(1)
        try {
            executor.execute {
                try {
                    pump(remote, client, aborted) { n -> meter?.onRemoteToClient(n) }
                } finally {
                    remoteDone.countDown()
                }
            }
            pump(client, remote, aborted) { n -> meter?.onClientToRemote(n) }
            awaitQuietly(remoteDone)
        } finally {
            client.closeQuietly()
            remote.closeQuietly()
        }
    }

    private fun pump(src: Duplex, dst: Duplex, aborted: AtomicBoolean, meter: (Int) -> Unit) {
        val buf = ByteArray(bufferSize)
        try {
            while (true) {
                val n = src.input.read(buf)
                if (n < 0) break
                if (n > 0) {
                    dst.output.write(buf, 0, n)
                    dst.output.flush()
                    meter(n)
                }
            }
            // Graceful EOF from src: half-close dst, let the opposite direction continue.
            try {
                dst.shutdownOutput()
            } catch (_: IOException) {
                abortBoth(src, dst, aborted)
            }
        } catch (_: IOException) {
            abortBoth(src, dst, aborted)
        }
    }

    private fun abortBoth(a: Duplex, b: Duplex, aborted: AtomicBoolean) {
        if (aborted.compareAndSet(false, true)) {
            a.closeQuietly()
            b.closeQuietly()
        }
    }

    private fun awaitQuietly(latch: CountDownLatch) {
        try {
            latch.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        const val DEFAULT_BUFFER_SIZE = 16 * 1024
    }
}
