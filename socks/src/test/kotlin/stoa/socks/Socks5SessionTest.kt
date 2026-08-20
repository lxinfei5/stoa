package stoa.socks

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.Test

class Socks5SessionTest {

    private val neverResolve = Resolver { throw AssertionError("resolver must not be called") }
    private val neverConnect = Connector { _, _, _ -> throw AssertionError("connector must not be called") }

    private fun session(
        credentials: Credentials? = null,
        resolver: Resolver = neverResolve,
        connector: Connector = neverConnect,
        maxAttempts: Int = 4,
    ) = Socks5Session(credentials, resolver, connector, connectTimeoutMs = 100, maxAddressAttempts = maxAttempts)

    private val successReply = bytes(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0)

    private fun failureReply(code: Int) = bytes(0x05, code, 0x00, 0x01, 0, 0, 0, 0, 0, 0)

    // --- greeting ---------------------------------------------------------------

    @Test
    fun `no-auth greeting and ipv4 connect succeed`() {
        val remote = MemoryDuplex()
        val connector = FakeConnector { _, _ -> remote }
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x00) +
                bytes(0x05, 0x01, 0x00, 0x01, 93, 184, 216, 34, 0x00, 0x50),
        )

        val result = session(connector = connector).establish(client)

        assertIs<Establishment.Established>(result)
        assertEquals(remote, result.remote)
        assertContentEquals(bytes(0x05, 0x00) + successReply, client.written.toByteArray())
        assertEquals(listOf(addr("93.184.216.34") to 80), connector.attempts)
    }

    @Test
    fun `socks4 greeting is dropped without reply`() {
        val client = MemoryDuplex(bytes(0x04, 0x01, 0x00, 0x50, 1, 2, 3, 4, 0x00))
        val result = session().establish(client)
        assertIs<Establishment.Refused>(result)
        assertEquals(0, client.written.size())
    }

    @Test
    fun `zero auth methods is rejected`() {
        val client = MemoryDuplex(bytes(0x05, 0x00))
        assertIs<Establishment.Refused>(session().establish(client))
        assertEquals(0, client.written.size())
    }

    @Test
    fun `client without no-auth gets no-acceptable-method`() {
        val client = MemoryDuplex(bytes(0x05, 0x01, 0x02))
        assertIs<Establishment.Refused>(session().establish(client))
        assertContentEquals(bytes(0x05, 0xFF), client.written.toByteArray())
    }

    @Test
    fun `auth required but client only offers no-auth`() {
        val client = MemoryDuplex(bytes(0x05, 0x01, 0x00))
        val result = session(credentials = Credentials("u", "p")).establish(client)
        assertIs<Establishment.Refused>(result)
        assertContentEquals(bytes(0x05, 0xFF), client.written.toByteArray())
    }

    // --- RFC 1929 auth ----------------------------------------------------------

    @Test
    fun `userpass auth accepted then connect`() {
        val connector = FakeConnector { _, _ -> MemoryDuplex() }
        val client = MemoryDuplex(
            bytes(0x05, 0x02, 0x00, 0x02) +
                bytes(0x01, 0x01, 'u'.code, 0x01, 'p'.code) +
                bytes(0x05, 0x01, 0x00, 0x01, 10, 0, 0, 1, 0x1F, 0x90),
        )

        val result = session(credentials = Credentials("u", "p"), connector = connector).establish(client)

        assertIs<Establishment.Established>(result)
        assertContentEquals(
            bytes(0x05, 0x02) + bytes(0x01, 0x00) + successReply,
            client.written.toByteArray(),
        )
        assertEquals(listOf(addr("10.0.0.1") to 8080), connector.attempts)
    }

    @Test
    fun `wrong password is refused and connector never called`() {
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x02) +
                bytes(0x01, 0x01, 'u'.code, 0x05, 'w'.code, 'r'.code, 'o'.code, 'n'.code, 'g'.code),
        )
        val result = session(credentials = Credentials("u", "p")).establish(client)
        assertIs<Establishment.Refused>(result)
        assertContentEquals(bytes(0x05, 0x02) + bytes(0x01, 0x01), client.written.toByteArray())
    }

    @Test
    fun `bad auth version closes without auth reply`() {
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x02) + bytes(0x02, 0x01, 'u'.code, 0x01, 'p'.code),
        )
        val result = session(credentials = Credentials("u", "p")).establish(client)
        assertIs<Establishment.Refused>(result)
        assertContentEquals(bytes(0x05, 0x02), client.written.toByteArray())
    }

    // --- request parsing ----------------------------------------------------------

    @Test
    fun `domain is resolved and addresses tried in order`() {
        val a1 = addr("10.0.0.1")
        val a2 = addr("10.0.0.2")
        val remote = MemoryDuplex()
        val connector = FakeConnector { address, _ ->
            if (address == a1) throw ConnectException("refused") else remote
        }
        val resolver = Resolver { host ->
            assertEquals("example.com", host)
            listOf(a1, a2)
        }
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x00) +
                bytes(0x05, 0x01, 0x00, 0x03, 11) + "example.com".toByteArray() + bytes(0x01, 0xBB),
        )

        val result = session(resolver = resolver, connector = connector).establish(client)

        assertIs<Establishment.Established>(result)
        assertEquals(listOf(a1 to 443, a2 to 443), connector.attempts)
        assertContentEquals(bytes(0x05, 0x00) + successReply, client.written.toByteArray())
    }

    @Test
    fun `ipv6 literal reaches connector untouched`() {
        val connector = FakeConnector { address, port ->
            assertIs<Inet6Address>(address)
            assertEquals(addr("::1"), address)
            assertEquals(443, port)
            MemoryDuplex()
        }
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x00) +
                bytes(0x05, 0x01, 0x00, 0x04) + ByteArray(15) + bytes(1) + bytes(0x01, 0xBB),
        )
        assertIs<Establishment.Established>(session(connector = connector).establish(client))
        assertEquals(1, connector.attempts.size)
    }

    @Test
    fun `bind command gets command-not-supported`() {
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x00) + bytes(0x05, 0x02, 0x00, 0x01, 10, 0, 0, 1, 0x00, 0x50),
        )
        assertIs<Establishment.Refused>(session().establish(client))
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x07), client.written.toByteArray())
    }

    @Test
    fun `unknown address type gets atyp-not-supported`() {
        val client = MemoryDuplex(bytes(0x05, 0x01, 0x00) + bytes(0x05, 0x01, 0x00, 0x05))
        assertIs<Establishment.Refused>(session().establish(client))
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x08), client.written.toByteArray())
    }

    @Test
    fun `empty domain gets general failure`() {
        val client = MemoryDuplex(bytes(0x05, 0x01, 0x00) + bytes(0x05, 0x01, 0x00, 0x03, 0x00))
        assertIs<Establishment.Refused>(session().establish(client))
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x01), client.written.toByteArray())
    }

    @Test
    fun `bad request version gets general failure`() {
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x00) + bytes(0x04, 0x01, 0x00, 0x01, 10, 0, 0, 1, 0x00, 0x50),
        )
        assertIs<Establishment.Refused>(session().establish(client))
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x01), client.written.toByteArray())
    }

    @Test
    fun `truncated request propagates EOFException`() {
        val client = MemoryDuplex(bytes(0x05, 0x01, 0x00) + bytes(0x05, 0x01))
        assertFailsWith<EOFException> { session().establish(client) }
    }

    // --- failure reply codes (fail-closed semantics) -------------------------------

    private fun domainRequest(): ByteArray =
        bytes(0x05, 0x01, 0x00) +
            bytes(0x05, 0x01, 0x00, 0x03, 1, 'x'.code) + bytes(0x00, 0x50)

    @Test
    fun `unknown host maps to 0x04`() {
        val client = MemoryDuplex(domainRequest())
        val result = session(resolver = { throw UnknownHostException("x") }).establish(client)
        assertIs<Establishment.Refused>(result)
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x04), client.written.toByteArray())
    }

    @Test
    fun `vpn down maps to network unreachable 0x03`() {
        val client = MemoryDuplex(domainRequest())
        val result = session(resolver = { throw NoRouteToHostException("VPN network unavailable") })
            .establish(client)
        assertIs<Establishment.Refused>(result)
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x03), client.written.toByteArray())
    }

    @Test
    fun `vpn down during connect maps to 0x03`() {
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x00) + bytes(0x05, 0x01, 0x00, 0x01, 10, 0, 0, 1, 0x00, 0x50),
        )
        val result = session(
            connector = { _, _, _ -> throw NoRouteToHostException("VPN network unavailable") },
        ).establish(client)
        assertIs<Establishment.Refused>(result)
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x03), client.written.toByteArray())
    }

    @Test
    fun `connection refused maps to 0x05`() {
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x00) + bytes(0x05, 0x01, 0x00, 0x01, 10, 0, 0, 1, 0x00, 0x50),
        )
        val result = session(connector = { _, _, _ -> throw ConnectException("refused") }).establish(client)
        assertIs<Establishment.Refused>(result)
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x05), client.written.toByteArray())
    }

    @Test
    fun `connect timeout maps to 0x06`() {
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x00) + bytes(0x05, 0x01, 0x00, 0x01, 10, 0, 0, 1, 0x00, 0x50),
        )
        val result = session(connector = { _, _, _ -> throw SocketTimeoutException("timed out") }).establish(client)
        assertIs<Establishment.Refused>(result)
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x06), client.written.toByteArray())
    }

    @Test
    fun `generic io error maps to general failure`() {
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x00) + bytes(0x05, 0x01, 0x00, 0x01, 10, 0, 0, 1, 0x00, 0x50),
        )
        val result = session(connector = { _, _, _ -> throw IOException("boom") }).establish(client)
        assertIs<Establishment.Refused>(result)
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x01), client.written.toByteArray())
    }

    @Test
    fun `empty resolve result maps to 0x04`() {
        val client = MemoryDuplex(domainRequest())
        val result = session(resolver = { emptyList() }).establish(client)
        assertIs<Establishment.Refused>(result)
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x04), client.written.toByteArray())
    }

    @Test
    fun `address attempts are capped`() {
        val addresses = (1..6).map { addr("10.0.0.$it") }
        val connector = FakeConnector { _, _ -> throw ConnectException("refused") }
        val client = MemoryDuplex(domainRequest())

        val result = session(resolver = { addresses }, connector = connector, maxAttempts = 4)
            .establish(client)

        assertIs<Establishment.Refused>(result)
        assertEquals(4, connector.attempts.size)
        assertContentEquals(bytes(0x05, 0x00) + failureReply(0x05), client.written.toByteArray())
    }

    @Test
    fun `client death on success reply closes the dialed remote`() {
        val remote = MemoryDuplex()
        val connector = FakeConnector { _, _ -> remote }
        // Allow the 2-byte method reply, then fail on the 10-byte success reply.
        val client = FailingOutputDuplex(
            bytes(0x05, 0x01, 0x00) + bytes(0x05, 0x01, 0x00, 0x01, 10, 0, 0, 1, 0x00, 0x50),
            allowedBytes = 2,
        )

        assertFailsWith<IOException> { session(connector = connector).establish(client) }
        assertTrue(remote.isClosed, "remote leg must not leak when the client dies mid-reply")
    }

    @Test
    fun `port is parsed big-endian`() {
        val connector = FakeConnector { _, port ->
            assertEquals(443, port)
            MemoryDuplex()
        }
        val client = MemoryDuplex(
            bytes(0x05, 0x01, 0x00) + bytes(0x05, 0x01, 0x00, 0x01, 10, 0, 0, 1, 0x01, 0xBB),
        )
        assertIs<Establishment.Established>(session(connector = connector).establish(client))
    }
}
