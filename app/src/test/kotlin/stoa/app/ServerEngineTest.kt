package stoa.app

import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test
import stoa.socks.Credentials

class ServerEngineTest {

    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        cleanups.reversed().forEach { runCatching(it) }
        cleanups.clear()
    }

    private fun engine(config: ServerConfig = ServerConfig(port = 0)): ServerEngine {
        val started = ServerEngine(config, loopbackResolver, directConnector)
        started.start()
        cleanups += { started.stop() }
        return started
    }

    private fun echo(): EchoServer = EchoServer().also { cleanups += { it.close() } }

    private fun client(port: Int): SocksTestClient =
        SocksTestClient(port).also { cleanups += { it.close() } }

    private val loopback: InetAddress = InetAddress.getLoopbackAddress()

    @Test(timeout = 30_000)
    fun `end to end echo through the engine`() {
        val echoServer = echo()
        val server = engine()
        val port = server.localAddress!!.port

        val socksClient = client(port)
        assertEquals(0x00, socksClient.greet(0x00))
        assertEquals(0x00, socksClient.connectIpv4(loopback, echoServer.port))

        val payload = Random(7).nextBytes(64 * 1024)
        socksClient.send(payload)
        assertContentEquals(payload, socksClient.receive(payload.size))

        socksClient.close()
        awaitTrue(what = "connection cleanup") { server.counters().activeConnections == 0 }
        assertTrue(server.counters().bytesUp >= payload.size.toLong())
        assertTrue(server.counters().bytesDown >= payload.size.toLong())
    }

    @Test(timeout = 60_000)
    fun `24 concurrent clients all echo correctly`() {
        val echoServer = echo()
        val server = engine()
        val port = server.localAddress!!.port
        val failures = CountDownLatch(24)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()

        val threads = (1..24).map { i ->
            thread(name = "client-$i") {
                try {
                    SocksTestClient(port).use { c ->
                        check(c.greet(0x00) == 0x00)
                        check(c.connectIpv4(loopback, echoServer.port) == 0x00)
                        val payload = Random(i).nextBytes(8 * 1024)
                        c.send(payload)
                        val received = c.receive(payload.size)
                        check(payload.contentEquals(received)) { "payload mismatch" }
                    }
                } catch (t: Throwable) {
                    errors += t
                } finally {
                    failures.countDown()
                }
            }
        }
        assertTrue(failures.await(45, TimeUnit.SECONDS))
        threads.forEach { it.join(5_000) }
        assertTrue(errors.isEmpty(), "client failures: $errors")
        awaitTrue(what = "connection cleanup") { server.counters().activeConnections == 0 }
    }

    @Test(timeout = 30_000)
    fun `auth is enforced end to end`() {
        val echoServer = echo()
        val server = engine(
            ServerConfig(port = 0, credentials = Credentials("mil", "secret")),
        )
        val port = server.localAddress!!.port

        // Wrong password: auth failure reply, then the server closes.
        val bad = client(port)
        assertEquals(0x02, bad.greet(0x00, 0x02))
        assertEquals(0x01, bad.auth("mil", "wrong"))
        assertTrue(bad.serverClosed())

        // Right password: full echo.
        val good = client(port)
        assertEquals(0x02, good.greet(0x00, 0x02))
        assertEquals(0x00, good.auth("mil", "secret"))
        assertEquals(0x00, good.connectIpv4(loopback, echoServer.port))
        good.send(byteArrayOf(1, 2, 3))
        assertContentEquals(byteArrayOf(1, 2, 3), good.receive(3))
    }

    @Test(timeout = 30_000)
    fun `client offering no acceptable method is refused`() {
        val server = engine()
        val socksClient = client(server.localAddress!!.port)
        assertEquals(0xFF, socksClient.greet(0x02))
        assertTrue(socksClient.serverClosed())
    }

    @Test(timeout = 30_000)
    fun `vpn-down connector surfaces as network unreachable and server keeps serving`() {
        val server = ServerEngine(
            ServerConfig(port = 0),
            loopbackResolver,
            { _, _, _ -> throw NoRouteToHostException("VPN network unavailable") },
        )
        server.start()
        cleanups += { server.stop() }
        val port = server.localAddress!!.port

        repeat(3) {
            SocksTestClient(port).use { c ->
                assertEquals(0x00, c.greet(0x00))
                assertEquals(0x03, c.connectIpv4(loopback, 80), "must fail closed with 0x03")
            }
        }
        awaitTrue(what = "connection cleanup") { server.counters().activeConnections == 0 }
    }

    @Test(timeout = 30_000)
    fun `connection cap drops excess clients`() {
        val server = engine(ServerConfig(port = 0, maxConnections = 2))
        val port = server.localAddress!!.port

        val held1 = client(port)
        held1.greet(0x00)
        val held2 = client(port)
        held2.greet(0x00)
        awaitTrue(what = "two active") { server.counters().activeConnections == 2 }

        val rejected = client(port)
        // Accepted at TCP level (backlog) but closed immediately by the cap.
        assertTrue(rejected.serverClosed(), "third client must be dropped")
    }

    @Test(timeout = 30_000)
    fun `silent client is disconnected by the handshake timeout`() {
        val server = engine(ServerConfig(port = 0, handshakeTimeoutMs = 250))
        val silent = client(server.localAddress!!.port)
        val start = System.currentTimeMillis()
        assertTrue(silent.serverClosed(), "silent client must be dropped")
        assertTrue(System.currentTimeMillis() - start < 5_000)
        awaitTrue(what = "connection cleanup") { server.counters().activeConnections == 0 }
    }

    @Test(timeout = 30_000)
    fun `stop closes active relays and refuses new connections`() {
        val echoServer = echo()
        val server = engine()
        val port = server.localAddress!!.port

        val socksClient = client(port)
        socksClient.greet(0x00)
        socksClient.connectIpv4(loopback, echoServer.port)
        socksClient.send(byteArrayOf(9))
        assertContentEquals(byteArrayOf(9), socksClient.receive(1))

        server.stop()

        assertTrue(socksClient.serverClosed(), "active relay must be torn down")
        assertEquals(0, server.counters().activeConnections)
        assertFailsWith<IOException> {
            Socket().use { it.connect(InetSocketAddress(loopback, port), 1_000) }
        }
    }

    @Test(timeout = 30_000)
    fun `busy port fails start with IOException`() {
        val server = engine()
        val port = server.localAddress!!.port
        val second = ServerEngine(ServerConfig(port = port), loopbackResolver, directConnector)
        assertFailsWith<IOException> { second.start() }
        // First engine unaffected.
        val socksClient = client(port)
        assertEquals(0x00, socksClient.greet(0x00))
    }

    @Test(timeout = 30_000)
    fun `default bind is loopback only`() {
        val server = engine()
        assertTrue(server.localAddress!!.address.isLoopbackAddress)
    }

    @Test
    fun `lan listen without credentials is rejected by config`() {
        assertFailsWith<IllegalArgumentException> {
            ServerConfig(port = 0, bindAllInterfaces = true, credentials = null)
        }
    }

    @Test
    fun `negative idle timeout is rejected by config`() {
        assertFailsWith<IllegalArgumentException> {
            ServerConfig(port = 0, idleTimeoutMs = -1)
        }
    }

    @Test(timeout = 30_000)
    fun `idle timeout reaps a half-closed relay whose remote never EOFs`() {
        val hang = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val releaseRemote = CountDownLatch(1)
        cleanups += {
            releaseRemote.countDown()
            hang.close()
        }
        val accepted = AtomicReference<Socket>()
        thread(name = "hang-accept", isDaemon = true) {
            try {
                accepted.set(hang.accept())
                releaseRemote.await()
            } catch (_: IOException) {
            } finally {
                accepted.get()?.let { runCatching { it.close() } }
            }
        }

        val server = engine(ServerConfig(port = 0, idleTimeoutMs = 400))
        val socksClient = client(server.localAddress!!.port)
        assertEquals(0x00, socksClient.greet(0x00))
        assertEquals(0x00, socksClient.connectIpv4(loopback, hang.localPort))
        awaitTrue(what = "relay up") { server.counters().activeConnections == 1 }

        // TUN leak shape: client FINs, remote stays in FIN_WAIT2 / never EOFs.
        socksClient.shutdownOutput()
        awaitTrue(what = "idle timeout reaps half-closed relay", timeoutMs = 8_000) {
            server.counters().activeConnections == 0
        }
        releaseRemote.countDown()
    }

    @Test(timeout = 30_000)
    fun `half-close still delivers the remote response inside the idle window`() {
        val echoServer = echo()
        val server = engine(ServerConfig(port = 0, idleTimeoutMs = 3_000))
        val socksClient = client(server.localAddress!!.port)
        assertEquals(0x00, socksClient.greet(0x00))
        assertEquals(0x00, socksClient.connectIpv4(loopback, echoServer.port))

        val payload = byteArrayOf(9, 8, 7, 6)
        socksClient.send(payload)
        socksClient.shutdownOutput()
        assertContentEquals(payload, socksClient.receive(payload.size))
        awaitTrue(what = "echo finished") { server.counters().activeConnections == 0 }
    }

    @Test(timeout = 30_000)
    fun `active transfer is not killed by idle timeout`() {
        val echoServer = echo()
        val server = engine(ServerConfig(port = 0, idleTimeoutMs = 400))
        val socksClient = client(server.localAddress!!.port)
        assertEquals(0x00, socksClient.greet(0x00))
        assertEquals(0x00, socksClient.connectIpv4(loopback, echoServer.port))

        repeat(8) { i ->
            val chunk = Random(i).nextBytes(1024)
            socksClient.send(chunk)
            assertContentEquals(chunk, socksClient.receive(chunk.size))
            Thread.sleep(150)
        }
        socksClient.close()
        awaitTrue(what = "connection cleanup") { server.counters().activeConnections == 0 }
    }
}
