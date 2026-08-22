package stoa.socks

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test

class RelayTest {

    private val pool = Executors.newCachedThreadPool()

    @After
    fun tearDown() {
        pool.shutdownNow()
        pool.awaitTermination(5, TimeUnit.SECONDS)
    }

    private class CountingMeter : Relay.Meter {
        val up = AtomicLong()
        val down = AtomicLong()
        override fun onClientToRemote(bytes: Int) {
            up.addAndGet(bytes.toLong())
        }

        override fun onRemoteToClient(bytes: Int) {
            down.addAndGet(bytes.toLong())
        }
    }

    @Test(timeout = 15_000)
    fun `bidirectional transfer is byte-exact and metered`() {
        val (clientNear, clientFar) = duplexPair()
        val (remoteNear, remoteFar) = duplexPair()
        val meter = CountingMeter()
        val upPayload = Random(1).nextBytes(100_000)
        val downPayload = Random(2).nextBytes(150_000)

        val relayThread = thread(name = "relay") { Relay().run(clientNear, remoteNear, pool, meter) }

        val upReceived = ByteArray(upPayload.size)
        val downReceived = ByteArray(downPayload.size)
        val writers = listOf(
            thread { clientFar.output.write(upPayload); clientFar.shutdownOutput() },
            thread { remoteFar.output.write(downPayload); remoteFar.shutdownOutput() },
        )
        val readers = listOf(
            thread { remoteFar.input.readFully(upReceived) },
            thread { clientFar.input.readFully(downReceived) },
        )
        (writers + readers).forEach { it.join(10_000) }
        relayThread.join(10_000)

        assertTrue(!relayThread.isAlive, "relay must terminate after both directions hit EOF")
        assertContentEquals(upPayload, upReceived)
        assertContentEquals(downPayload, downReceived)
        assertEquals(upPayload.size.toLong(), meter.up.get())
        assertEquals(downPayload.size.toLong(), meter.down.get())
        assertTrue(clientNear.isClosed && remoteNear.isClosed)
    }

    @Test(timeout = 15_000)
    fun `half-close lets the reverse direction keep flowing`() {
        val (clientNear, clientFar) = duplexPair()
        val (remoteNear, remoteFar) = duplexPair()

        val relayThread = thread(name = "relay") { Relay().run(clientNear, remoteNear, pool) }

        clientFar.output.write("request".toByteArray())
        clientFar.shutdownOutput()

        val request = ByteArray(7)
        remoteFar.input.readFully(request)
        assertContentEquals("request".toByteArray(), request)
        assertEquals(-1, remoteFar.input.read(), "remote must observe client EOF via half-close")

        // The reverse direction must still be open after the client-side EOF.
        remoteFar.output.write("response".toByteArray())
        remoteFar.shutdownOutput()

        val response = ByteArray(8)
        clientFar.input.readFully(response)
        assertContentEquals("response".toByteArray(), response)
        assertEquals(-1, clientFar.input.read())

        relayThread.join(10_000)
        assertTrue(!relayThread.isAlive)
    }

    @Test(timeout = 15_000)
    fun `write failure aborts both sides`() {
        val (clientNear, clientFar) = duplexPair()
        val brokenRemote = object : Duplex {
            @Volatile
            var isClosed = false
            override val input: InputStream = object : InputStream() {
                override fun read(): Int {
                    while (!isClosed) Thread.sleep(5)
                    throw IOException("closed")
                }
            }
            override val output: OutputStream = object : OutputStream() {
                override fun write(b: Int) = throw IOException("simulated remote failure")
            }
            override fun shutdownOutput() {}
            override fun close() {
                isClosed = true
            }
        }

        val relayThread = thread(name = "relay") { Relay().run(clientNear, brokenRemote, pool) }
        clientFar.output.write(1)
        clientFar.output.flush()

        relayThread.join(10_000)
        assertTrue(!relayThread.isAlive, "relay must unwind when a pump hits an IO error")
        assertTrue(clientNear.isClosed)
        assertTrue(brokenRemote.isClosed)
    }

    @Test(timeout = 10_000)
    fun `idle timeout aborts when both directions stall`() {
        val clock = AtomicLong(0)
        val client = ScriptedDuplex(
            listOf(ReadEvent.Timeout),
            onTimeout = { clock.set(TimeUnit.SECONDS.toNanos(2)) },
        )
        val remote = ScriptedDuplex(listOf(ReadEvent.BlockUntilClose))
        val relayThread = thread(name = "relay") {
            Relay(idleTimeoutMs = 1_000, nanoTime = { clock.get() }).run(client, remote, pool)
        }
        relayThread.join(5_000)
        assertTrue(!relayThread.isAlive, "relay must abort after bidirectional idle")
        assertTrue(client.isClosed && remote.isClosed)
    }

    @Test(timeout = 10_000)
    fun `client EOF with a silent remote is reaped by idle timeout`() {
        val clock = AtomicLong(0)
        val client = ScriptedDuplex(
            listOf(ReadEvent.Data("request".toByteArray()), ReadEvent.Eof),
        )
        val remote = ScriptedDuplex(
            listOf(ReadEvent.Timeout, ReadEvent.Timeout),
            onTimeout = { clock.addAndGet(TimeUnit.SECONDS.toNanos(1)) },
        )
        val relayThread = thread(name = "relay") {
            Relay(idleTimeoutMs = 1_000, nanoTime = { clock.get() }).run(client, remote, pool)
        }
        relayThread.join(5_000)
        assertTrue(!relayThread.isAlive, "half-closed silent remote must not pin the relay")
        assertTrue(client.isClosed && remote.isClosed)
    }

    @Test(timeout = 10_000)
    fun `idle tick is ignored while the other direction is still transferring`() {
        val clock = AtomicLong(0)
        // Remote keeps delivering bytes (each delivery is "recent" activity). Client
        // only sees soTimeout ticks — the production leak shape in reverse.
        val remote = ScriptedDuplex(
            listOf(
                ReadEvent.Data("chunk1".toByteArray()),
                ReadEvent.Data("chunk2".toByteArray()),
                ReadEvent.Eof,
            ),
        )
        val client = ScriptedDuplex(
            listOf(ReadEvent.Timeout, ReadEvent.Timeout, ReadEvent.Timeout, ReadEvent.Eof),
            onTimeout = { clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(100)) },
        )
        val relayThread = thread(name = "relay") {
            Relay(idleTimeoutMs = 1_000, nanoTime = { clock.get() }).run(client, remote, pool)
        }
        relayThread.join(5_000)
        assertTrue(!relayThread.isAlive)
        assertTrue(client.isClosed && remote.isClosed)
        assertContentEquals("chunk1chunk2".toByteArray(), client.written.toByteArray())
    }

    @Test(timeout = 10_000)
    fun `half-close linger is shorter than open idle`() {
        val clock = AtomicLong(0)
        val client = ScriptedDuplex(
            listOf(ReadEvent.Data("request".toByteArray()), ReadEvent.Eof),
        )
        val remote = ScriptedDuplex(
            listOf(ReadEvent.Timeout, ReadEvent.Timeout),
            onTimeout = { clock.addAndGet(TimeUnit.SECONDS.toNanos(2)) },
        )
        val relayThread = thread(name = "relay") {
            Relay(
                idleTimeoutMs = 10_000,
                halfCloseTimeoutMs = 1_000,
                nanoTime = { clock.get() },
            ).run(client, remote, pool)
        }
        relayThread.join(5_000)
        assertTrue(!relayThread.isAlive, "silent peer after FIN must not wait the full idle window")
        assertTrue(client.isClosed && remote.isClosed)
    }

    @Test
    fun `negative idle timeout is rejected`() {
        assertFailsWith<IllegalArgumentException> { Relay(idleTimeoutMs = -1) }
    }

    private fun InputStream.readFully(target: ByteArray) {
        var off = 0
        while (off < target.size) {
            val n = read(target, off, target.size - off)
            check(n >= 0) { "EOF after $off of ${target.size}" }
            off += n
        }
    }
}
