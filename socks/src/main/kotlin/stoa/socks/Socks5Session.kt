package stoa.socks

import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.UnknownHostException

/** Outcome of the SOCKS5 negotiation phase. */
sealed class Establishment {
    /** Success reply already written to the client; [remote] rides the policy network. */
    data class Established(val remote: Duplex, val target: String) : Establishment()

    /** Failure reply (when the protocol allows one) already written. Caller closes the client. */
    data class Refused(val reason: String) : Establishment()
}

/**
 * One client connection's SOCKS5 negotiation: greeting, optional RFC 1929 auth, CONNECT.
 *
 * Runs entirely on the caller thread against [Duplex] streams, so it is unit-testable
 * with in-memory fakes. Protocol-level rejections return [Establishment.Refused];
 * transport failures (client socket died, stream truncated) propagate as [IOException].
 *
 * Only CONNECT is supported by design (see AGENTS.md): BIND and UDP ASSOCIATE get
 * `command not supported`, SOCKS4 greetings are dropped.
 */
class Socks5Session(
    private val credentials: Credentials?,
    private val resolver: Resolver,
    private val connector: Connector,
    private val connectTimeoutMs: Int = 10_000,
    private val maxAddressAttempts: Int = 4,
) {

    @Throws(IOException::class)
    fun establish(client: Duplex): Establishment {
        val input = client.input
        val out = client.output

        // Greeting: VER NMETHODS METHODS...
        val version = input.readU8()
        if (version != Socks5.VERSION) return Establishment.Refused("unsupported SOCKS version $version")
        val nMethods = input.readU8()
        if (nMethods == 0) return Establishment.Refused("zero auth methods offered")
        val methods = input.readExact(nMethods)

        val wanted = if (credentials != null) Socks5.METHOD_USERPASS else Socks5.METHOD_NO_AUTH
        if (methods.none { (it.toInt() and 0xFF) == wanted }) {
            out.writeAndFlush(Socks5.VERSION, Socks5.METHOD_NONE_ACCEPTABLE)
            return Establishment.Refused("no acceptable auth method")
        }
        out.writeAndFlush(Socks5.VERSION, wanted)

        if (credentials != null && !authenticate(client)) {
            return Establishment.Refused("authentication failed")
        }

        // Request: VER CMD RSV ATYP DST.ADDR DST.PORT
        val reqVersion = input.readU8()
        val cmd = input.readU8()
        input.readU8() // RSV
        val atyp = input.readU8()
        if (reqVersion != Socks5.VERSION) {
            reply(out, Socks5.REP_GENERAL_FAILURE)
            return Establishment.Refused("bad request version $reqVersion")
        }

        val target: Target = when (atyp) {
            Socks5.ATYP_IPV4 -> Target.Ip(InetAddress.getByAddress(input.readExact(4)))
            Socks5.ATYP_IPV6 -> Target.Ip(InetAddress.getByAddress(input.readExact(16)))
            Socks5.ATYP_DOMAIN -> {
                val len = input.readU8()
                if (len == 0) {
                    reply(out, Socks5.REP_GENERAL_FAILURE)
                    return Establishment.Refused("empty domain")
                }
                Target.Domain(String(input.readExact(len), Charsets.UTF_8))
            }
            else -> {
                reply(out, Socks5.REP_ATYP_NOT_SUPPORTED)
                return Establishment.Refused("unsupported address type $atyp")
            }
        }
        val port = input.readU16()

        if (cmd != Socks5.CMD_CONNECT) {
            reply(out, Socks5.REP_COMMAND_NOT_SUPPORTED)
            return Establishment.Refused("unsupported command $cmd")
        }

        return dial(client, target, port)
    }

    private fun dial(client: Duplex, target: Target, port: Int): Establishment {
        val out = client.output
        val addresses = try {
            when (target) {
                is Target.Ip -> listOf(target.address)
                is Target.Domain -> resolver.resolve(target.host)
            }
        } catch (e: IOException) {
            reply(out, replyCodeFor(e))
            return Establishment.Refused("resolve failed for ${target.describe()}: $e")
        }
        if (addresses.isEmpty()) {
            reply(out, Socks5.REP_HOST_UNREACHABLE)
            return Establishment.Refused("no addresses for ${target.describe()}")
        }

        var lastError: IOException? = null
        for (address in addresses.take(maxAddressAttempts)) {
            val remote = try {
                connector.connect(address, port, connectTimeoutMs)
            } catch (e: IOException) {
                lastError = e
                continue
            }
            try {
                reply(out, Socks5.REP_SUCCESS)
            } catch (e: IOException) {
                remote.closeQuietly()
                throw e
            }
            return Establishment.Established(remote, "${target.describe()}:$port")
        }
        reply(out, replyCodeFor(lastError!!))
        return Establishment.Refused("connect failed for ${target.describe()}:$port: $lastError")
    }

    private fun authenticate(client: Duplex): Boolean {
        val input = client.input
        val version = input.readU8()
        if (version != Socks5.AUTH_VERSION) return false // malformed: close without reply
        val user = input.readExact(input.readU8())
        val pass = input.readExact(input.readU8())
        val ok = credentials!!.matches(user, pass)
        client.output.writeAndFlush(
            Socks5.AUTH_VERSION,
            if (ok) Socks5.AUTH_SUCCESS else Socks5.AUTH_FAILURE,
        )
        return ok
    }

    private sealed class Target {
        class Ip(val address: InetAddress) : Target()
        class Domain(val host: String) : Target()

        fun describe(): String = when (this) {
            is Ip -> address.hostAddress ?: address.toString()
            is Domain -> host
        }
    }

    private companion object {
        /**
         * Failure semantics must stay honest: "no VPN" surfaces as NETWORK unreachable
         * (0x03), never as a silent fallback or a misleading success.
         */
        fun replyCodeFor(e: IOException): Int = when (e) {
            is NoRouteToHostException -> Socks5.REP_NETWORK_UNREACHABLE
            is UnknownHostException -> Socks5.REP_HOST_UNREACHABLE
            is ConnectException -> Socks5.REP_CONNECTION_REFUSED
            is InterruptedIOException -> Socks5.REP_TTL_EXPIRED // connect/DNS timeout
            else -> Socks5.REP_GENERAL_FAILURE
        }

        fun OutputStream.writeAndFlush(vararg bytes: Int) {
            write(ByteArray(bytes.size) { bytes[it].toByte() })
            flush()
        }

        /** REP with BND.ADDR/PORT zeroed (universally accepted by clients). */
        fun reply(out: OutputStream, code: Int) {
            out.write(
                byteArrayOf(
                    Socks5.VERSION.toByte(), code.toByte(), 0x00, Socks5.ATYP_IPV4.toByte(),
                    0, 0, 0, 0, 0, 0,
                ),
            )
            out.flush()
        }
    }
}
