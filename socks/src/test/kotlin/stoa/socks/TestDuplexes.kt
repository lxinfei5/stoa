package stoa.socks

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress

fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

/** Scripted duplex: [input] replays [script], [output] is recorded. */
class MemoryDuplex(script: ByteArray = ByteArray(0)) : Duplex {
    override val input: InputStream = ByteArrayInputStream(script)
    val written = ByteArrayOutputStream()
    override val output: OutputStream = written

    @Volatile
    var outputShutdown = false
        private set

    @Volatile
    var isClosed = false
        private set

    override fun shutdownOutput() {
        outputShutdown = true
    }

    override fun close() {
        isClosed = true
    }
}

/** Duplex whose output starts failing after [allowedBytes] bytes were written. */
class FailingOutputDuplex(script: ByteArray, private val allowedBytes: Int) : Duplex {
    override val input: InputStream = ByteArrayInputStream(script)
    private var writtenSoFar = 0
    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            if (writtenSoFar >= allowedBytes) throw IOException("simulated client death")
            writtenSoFar++
        }
    }

    @Volatile
    var isClosed = false
        private set

    override fun shutdownOutput() {}

    override fun close() {
        isClosed = true
    }
}

/** One end of an in-memory bidirectional link built on piped streams. */
class PipeDuplex internal constructor(
    private val src: PipedInputStream,
    private val sink: PipedOutputStream,
) : Duplex {
    @Volatile
    var isClosed = false
        private set

    override val input: InputStream = src
    override val output: OutputStream = sink

    override fun shutdownOutput() {
        sink.close()
    }

    override fun close() {
        isClosed = true
        runCatching { sink.close() }
        runCatching { src.close() }
    }
}

/** Two connected duplexes: writes to one side are readable at the other. */
fun duplexPair(): Pair<PipeDuplex, PipeDuplex> {
    val aOut = PipedOutputStream()
    val bIn = PipedInputStream(aOut, 1 shl 16)
    val bOut = PipedOutputStream()
    val aIn = PipedInputStream(bOut, 1 shl 16)
    return PipeDuplex(aIn, aOut) to PipeDuplex(bIn, bOut)
}

class FakeConnector(private val behavior: (InetAddress, Int) -> Duplex) : Connector {
    val attempts = mutableListOf<Pair<InetAddress, Int>>()

    override fun connect(address: InetAddress, port: Int, timeoutMs: Int): Duplex {
        attempts += address to port
        return behavior(address, port)
    }
}

fun addr(literal: String): InetAddress = InetAddress.getByName(literal) // numeric literals only: no DNS
