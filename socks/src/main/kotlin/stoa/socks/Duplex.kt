package stoa.socks

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/**
 * A bidirectional byte stream with TCP-like half-close semantics.
 *
 * Implementations must make [close] idempotent and thread-safe: the relay closes from
 * multiple threads, and the egress layer may close a socket concurrently when the VPN
 * network it is bound to disappears.
 */
interface Duplex : Closeable {
    val input: InputStream
    val output: OutputStream

    /** Half-close: signal EOF to the peer while keeping [input] readable. */
    fun shutdownOutput()

    /**
     * Bound blocking [input] reads. `0` means wait forever.
     *
     * Socket implementations map this to `Socket.soTimeout` so an idle relay can
     * wake and decide whether the *other* direction is still alive. Default is a
     * no-op for in-memory fakes that do not support read timeouts.
     */
    fun setReadTimeoutMs(ms: Int) {}
}

/** Close swallowing errors; safe to call from cleanup paths and multiple times. */
fun Duplex.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
    }
}
