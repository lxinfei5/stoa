package stoa.socks

import java.io.IOException
import java.net.InetAddress

/**
 * Resolves a hostname on the policy network.
 *
 * Contract (fail closed): implementations must resolve on the policy network only.
 * Throw [java.net.NoRouteToHostException] when there is no egress network at all,
 * and [java.net.UnknownHostException] when the name does not resolve.
 */
fun interface Resolver {
    @Throws(IOException::class)
    fun resolve(host: String): List<InetAddress>
}

/**
 * Opens a TCP connection through the policy network.
 *
 * Contract (fail closed): implementations must bind to the policy network before
 * connecting and must throw rather than fall back to any other network. Throw
 * [java.net.NoRouteToHostException] when there is no egress network.
 */
fun interface Connector {
    @Throws(IOException::class)
    fun connect(address: InetAddress, port: Int, timeoutMs: Int): Duplex
}
