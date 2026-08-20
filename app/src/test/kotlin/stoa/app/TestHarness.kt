package stoa.app

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import stoa.socks.Connector
import stoa.socks.Resolver
import stoa.socks.SocketDuplex

/** TCP echo server on an ephemeral loopback port; echoes until client EOF. */
class EchoServer : Closeable {
    private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort

    init {
        thread(name = "echo-accept", isDaemon = true) {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) {
                    socket.use { s ->
                        runCatching {
                            val input = s.getInputStream()
                            val output = s.getOutputStream()
                            val buf = ByteArray(8192)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                output.flush()
                            }
                            s.shutdownOutput()
                        }
                    }
                }
            }
        }
    }

    override fun close() {
        runCatching { server.close() }
    }
}

/** Stands in for VpnEgress on the JVM: plain direct connect, no policy network. */
val directConnector = Connector { address, port, timeoutMs ->
    val socket = Socket()
    socket.connect(InetSocketAddress(address, port), timeoutMs)
    SocketDuplex(socket)
}

val loopbackResolver = Resolver { listOf(InetAddress.getLoopbackAddress()) }

/** Minimal raw SOCKS5 client speaking exact wire bytes. */
class SocksTestClient(port: Int) : Closeable {
    private val socket = Socket().apply {
        connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 2_000)
        soTimeout = 8_000
        tcpNoDelay = true
    }
    private val input: InputStream = socket.getInputStream()
    private val output = socket.getOutputStream()

    fun greet(vararg methods: Int): Int {
        output.write(byteArrayOf(5, methods.size.toByte()) + ByteArray(methods.size) { methods[it].toByte() })
        output.flush()
        check(read8() == 5) { "bad greeting version" }
        return read8()
    }

    fun auth(user: String, pass: String): Int {
        val u = user.toByteArray()
        val p = pass.toByteArray()
        output.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
        output.flush()
        check(read8() == 1) { "bad auth version" }
        return read8()
    }

    /** Sends CONNECT to an IPv4 literal; returns the reply code after consuming BND. */
    fun connectIpv4(address: InetAddress, port: Int): Int {
        val a = address.address
        check(a.size == 4)
        output.write(
            byteArrayOf(5, 1, 0, 1, a[0], a[1], a[2], a[3], (port shr 8).toByte(), port.toByte()),
        )
        output.flush()
        check(read8() == 5) { "bad reply version" }
        val reply = read8()
        read8() // RSV
        val bndLen = when (val atyp = read8()) {
            1 -> 4
            4 -> 16
            3 -> read8()
            else -> error("unexpected BND atyp $atyp")
        }
        repeat(bndLen + 2) { read8() }
        return reply
    }

    fun send(data: ByteArray) {
        output.write(data)
        output.flush()
    }

    fun receive(n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            check(r >= 0) { "EOF after $off of $n" }
            off += r
        }
        return buf
    }

    /** True when the server closed the connection (EOF or reset). */
    fun serverClosed(): Boolean = try {
        input.read() == -1
    } catch (_: IOException) {
        true
    }

    fun shutdownOutput() {
        socket.shutdownOutput()
    }

    override fun close() {
        runCatching { socket.close() }
    }

    private fun read8(): Int {
        val b = input.read()
        if (b < 0) throw IOException("unexpected EOF")
        return b
    }
}

fun awaitTrue(timeoutMs: Long = 5_000, what: String = "condition", condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(20)
    }
    throw AssertionError("timed out waiting for $what")
}
