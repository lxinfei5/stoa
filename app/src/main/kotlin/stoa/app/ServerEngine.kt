package stoa.app

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.LongAdder
import kotlin.concurrent.thread
import stoa.socks.Connector
import stoa.socks.Duplex
import stoa.socks.Establishment
import stoa.socks.Relay
import stoa.socks.Resolver
import stoa.socks.SocketDuplex
import stoa.socks.Socks5Session
import stoa.socks.closeQuietly

/**
 * Accept loop + connection registry around [Socks5Session] and [Relay].
 *
 * Pure JVM (no `android.*`) so the whole request path is unit-testable off-device.
 * Threading: one accept thread, then two pooled threads per live connection (blocking
 * pumps). Bounded by [ServerConfig.maxConnections]; over-cap accepts are closed
 * immediately, so memory and thread usage have a hard ceiling — this is what makes
 * multi-day runs on a phone predictable. Idle relays are reaped by
 * [ServerConfig.idleTimeoutMs] on the pump threads (`Socket.soTimeout`), so a
 * half-closed peer that never FINs cannot pin a slot. No timer thread, no polling.
 *
 * Lifecycle: single-shot. `start()` once; `stop()` closes the listener and every
 * registered connection, which unblocks all pumps and drains the pool.
 */
class ServerEngine(
    private val config: ServerConfig,
    resolver: Resolver,
    connector: Connector,
    private val log: (String) -> Unit = {},
) {
    data class Counters(val activeConnections: Int, val bytesUp: Long, val bytesDown: Long)

    private enum class State { NEW, RUNNING, STOPPED }

    private val session =
        Socks5Session(config.credentials, resolver, connector, config.connectTimeoutMs)
    private val relay = Relay(
        bufferSize = config.bufferSize,
        idleTimeoutMs = config.idleTimeoutMs,
        onIdleTimeout = { log("idle timeout, closing relay") },
    )
    private val connections = ConcurrentHashMap.newKeySet<Connection>()
    private val bytesUp = LongAdder()
    private val bytesDown = LongAdder()
    private val meter = object : Relay.Meter {
        override fun onClientToRemote(bytes: Int) = bytesUp.add(bytes.toLong())
        override fun onRemoteToClient(bytes: Int) = bytesDown.add(bytes.toLong())
    }

    private val state = AtomicReference(State.NEW)
    private val workerSeq = AtomicInteger()
    private val pool = ThreadPoolExecutor(
        0,
        config.maxConnections * 2 + 2,
        30, TimeUnit.SECONDS,
        SynchronousQueue(),
    ) { r -> Thread(r, "stoa-io-${workerSeq.incrementAndGet()}").apply { isDaemon = true } }

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val localAddress: InetSocketAddress?
        get() = serverSocket?.localSocketAddress as? InetSocketAddress

    @Throws(IOException::class)
    fun start() {
        check(state.compareAndSet(State.NEW, State.RUNNING)) { "engine is single-shot" }
        val bindAddress = if (config.bindAllInterfaces) null else InetAddress.getLoopbackAddress()
        val listener = ServerSocket()
        try {
            listener.reuseAddress = true
            listener.bind(InetSocketAddress(bindAddress, config.port), config.backlog)
        } catch (e: IOException) {
            runCatching { listener.close() }
            state.set(State.STOPPED)
            throw e
        }
        serverSocket = listener
        acceptThread = thread(name = "stoa-accept", isDaemon = true) { acceptLoop(listener) }
        log("listening on ${listener.localSocketAddress}")
    }

    fun stop(awaitPoolMs: Long = 3_000) {
        if (!state.compareAndSet(State.RUNNING, State.STOPPED)) {
            state.set(State.STOPPED)
            return
        }
        serverSocket?.let { runCatching { it.close() } }
        acceptThread?.let { runCatching { it.join(2_000) } }
        connections.forEach { it.close() } // unblocks every pump
        pool.shutdown()
        runCatching { pool.awaitTermination(awaitPoolMs, TimeUnit.MILLISECONDS) }
        connections.clear()
        log("stopped")
    }

    fun counters() = Counters(connections.size, bytesUp.sum(), bytesDown.sum())

    private fun acceptLoop(listener: ServerSocket) {
        while (state.get() == State.RUNNING) {
            val socket = try {
                listener.accept()
            } catch (e: IOException) {
                if (state.get() != State.RUNNING) break
                // Transient accept failure (e.g. fd pressure): back off briefly, keep serving.
                log("accept failed: $e")
                runCatching { Thread.sleep(50) }
                continue
            }
            handleAccepted(socket)
        }
    }

    private fun handleAccepted(socket: Socket) {
        if (connections.size >= config.maxConnections) {
            log("connection cap ${config.maxConnections} reached, dropping client")
            runCatching { socket.close() }
            return
        }
        val connection = Connection(SocketDuplex(socket))
        connections.add(connection)
        try {
            pool.execute { runConnection(connection) }
        } catch (e: RejectedExecutionException) {
            connections.remove(connection)
            connection.close()
        }
    }

    private fun runConnection(connection: Connection) {
        val socket = connection.client.socket
        try {
            socket.tcpNoDelay = true
            // Bounded negotiation: a silent client cannot pin a thread forever.
            socket.soTimeout = config.handshakeTimeoutMs
            when (val outcome = session.establish(connection.client)) {
                is Establishment.Established -> {
                    connection.attachRemote(outcome.remote)
                    if (connection.isClosed) return // engine stopped mid-negotiation
                    socket.soTimeout = 0 // relay reads block until EOF/close
                    log("relay open: ${outcome.target}")
                    relay.run(connection.client, outcome.remote, pool, meter)
                }
                is Establishment.Refused -> log("refused: ${outcome.reason}")
            }
        } catch (_: IOException) {
            // Client died or timed out mid-negotiation; cleanup happens below.
        } catch (e: RuntimeException) {
            log("connection error: $e")
        } finally {
            connections.remove(connection)
            connection.close()
        }
    }

    /** Close is idempotent and safe from any thread (stop path races the worker path). */
    private class Connection(val client: SocketDuplex) {
        @Volatile
        private var remote: Duplex? = null

        @Volatile
        var isClosed = false
            private set

        fun attachRemote(remote: Duplex) {
            this.remote = remote
            if (isClosed) remote.closeQuietly()
        }

        fun close() {
            isClosed = true
            client.closeQuietly()
            remote?.closeQuietly()
        }
    }
}
