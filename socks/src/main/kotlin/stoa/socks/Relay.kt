package stoa.socks

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Bidirectional byte pump between an established client and remote.
 *
 * Design for long-running stability:
 * - Two blocking pumps: client->remote on the calling thread, remote->client on [Executor].
 * - One fixed buffer per direction, reused for the connection's lifetime (zero
 *   steady-state allocation on the data path).
 * - TCP half-close honoured: EOF in one direction only shuts down the peer's output,
 *   the opposite direction keeps flowing (required by curl/browsers).
 * - Bidirectional idle timeout: a `soTimeout` tick wakes a stalled pump; the relay
 *   aborts only when *neither* direction has transferred within [idleTimeoutMs].
 * - After a TCP half-close, the remaining direction is reaped after
 *   [halfCloseTimeoutMs] of silence (shorter than idle), so a client FIN whose
 *   remote never EOFs cannot pin a slot for the full idle window.
 * - Any transport error aborts both sides immediately; [run] always returns with both
 *   duplexes closed, so callers cannot leak sockets or threads.
 * - No timer thread: idle is detected on the existing pump threads via read timeout.
 *
 * @param idleTimeoutMs `0` disables open-connection idle abort.
 * @param halfCloseTimeoutMs `0` disables the shorter post-FIN linger (falls back to idle).
 * @param nanoTime injectable clock for tests; must be monotonic nanoseconds.
 */
class Relay(
    private val bufferSize: Int = DEFAULT_BUFFER_SIZE,
    private val idleTimeoutMs: Int = DEFAULT_IDLE_TIMEOUT_MS,
    private val nanoTime: () -> Long = System::nanoTime,
    private val onIdleTimeout: () -> Unit = {},
    private val halfCloseTimeoutMs: Int = DEFAULT_HALF_CLOSE_TIMEOUT_MS,
) {
    init {
        require(idleTimeoutMs >= 0) { "idleTimeoutMs must be non-negative" }
        require(halfCloseTimeoutMs >= 0) { "halfCloseTimeoutMs must be non-negative" }
    }

    interface Meter {
        fun onClientToRemote(bytes: Int)
        fun onRemoteToClient(bytes: Int)
    }

    fun run(client: Duplex, remote: Duplex, executor: Executor, meter: Meter? = null) {
        val aborted = AtomicBoolean(false)
        val halfClosed = AtomicBoolean(false)
        val lastActivityNs = AtomicLong(nanoTime())
        val remoteDone = CountDownLatch(1)
        val tickMs = readTickMs()
        client.setReadTimeoutMs(tickMs)
        remote.setReadTimeoutMs(tickMs)
        try {
            executor.execute {
                try {
                    pump(remote, client, aborted, halfClosed, lastActivityNs) { n -> meter?.onRemoteToClient(n) }
                } finally {
                    remoteDone.countDown()
                }
            }
            pump(client, remote, aborted, halfClosed, lastActivityNs) { n -> meter?.onClientToRemote(n) }
            awaitQuietly(remoteDone)
        } finally {
            client.closeQuietly()
            remote.closeQuietly()
        }
    }

    private fun pump(
        src: Duplex,
        dst: Duplex,
        aborted: AtomicBoolean,
        halfClosed: AtomicBoolean,
        lastActivityNs: AtomicLong,
        meter: (Int) -> Unit,
    ) {
        val buf = ByteArray(bufferSize)
        try {
            while (!aborted.get()) {
                val n = try {
                    src.input.read(buf)
                } catch (_: SocketTimeoutException) {
                    if (aborted.get()) return
                    if (idleTimedOut(halfClosed, lastActivityNs)) {
                        if (aborted.compareAndSet(false, true)) {
                            onIdleTimeout()
                            src.closeQuietly()
                            dst.closeQuietly()
                        }
                        return
                    }
                    continue
                }
                if (n < 0) {
                    halfClosed.set(true)
                    lastActivityNs.set(nanoTime())
                    break
                }
                if (n > 0) {
                    dst.output.write(buf, 0, n)
                    dst.output.flush()
                    lastActivityNs.set(nanoTime())
                    meter(n)
                }
            }
            if (aborted.get()) return
            try {
                dst.shutdownOutput()
            } catch (_: IOException) {
                abortBoth(src, dst, aborted)
            }
        } catch (_: IOException) {
            abortBoth(src, dst, aborted)
        }
    }

    private fun idleTimedOut(halfClosed: AtomicBoolean, lastActivityNs: AtomicLong): Boolean {
        val limitMs = limitMs(halfClosed.get()) ?: return false
        return nanoTime() - lastActivityNs.get() >= limitMs * 1_000_000L
    }

    private fun limitMs(halfClosed: Boolean): Int? {
        val open = idleTimeoutMs.takeIf { it > 0 }
        val linger = halfCloseTimeoutMs.takeIf { it > 0 }
        return when {
            halfClosed && linger != null && open != null -> minOf(open, linger)
            halfClosed && linger != null -> linger
            open != null -> open
            else -> null
        }
    }

    /** Wake often enough that idle is detected within about the active limit, not 2×. */
    private fun readTickMs(): Int {
        val open = idleTimeoutMs.takeIf { it > 0 }
        val linger = halfCloseTimeoutMs.takeIf { it > 0 }
        val cap = listOfNotNull(open, linger).minOrNull() ?: return 0
        return cap.coerceAtMost(MAX_READ_TICK_MS)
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
        const val DEFAULT_IDLE_TIMEOUT_MS = 60_000
        const val DEFAULT_HALF_CLOSE_TIMEOUT_MS = 15_000
        internal const val MAX_READ_TICK_MS = 5_000
    }
}
