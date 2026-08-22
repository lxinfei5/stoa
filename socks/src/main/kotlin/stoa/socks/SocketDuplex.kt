package stoa.socks

import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [Duplex] over a JDK [Socket]. Pure `java.net`; used both for accepted client sockets
 * and for outbound sockets created by the egress layer.
 *
 * @param onClose invoked exactly once, after the first close, so owners (e.g. the egress
 *   ledger tracking sockets per VPN network) can deregister without leaking.
 */
class SocketDuplex(
    val socket: Socket,
    private val onClose: (() -> Unit)? = null,
) : Duplex {

    private val closed = AtomicBoolean(false)

    override val input: InputStream by lazy { socket.getInputStream() }
    override val output: OutputStream by lazy { socket.getOutputStream() }

    override fun shutdownOutput() {
        if (!socket.isClosed && !socket.isOutputShutdown) {
            socket.shutdownOutput()
        }
    }

    override fun setReadTimeoutMs(ms: Int) {
        try {
            if (!socket.isClosed) socket.soTimeout = ms.coerceAtLeast(0)
        } catch (_: Exception) {
        }
    }

    override fun close() {
        try {
            socket.close()
        } finally {
            if (closed.compareAndSet(false, true)) {
                onClose?.invoke()
            }
        }
    }
}
