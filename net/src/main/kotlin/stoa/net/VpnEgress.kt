package stoa.net

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.util.concurrent.Executor
import stoa.socks.Connector
import stoa.socks.Duplex
import stoa.socks.Resolver
import stoa.socks.SocketDuplex

/**
 * The egress authority: outbound traffic rides the current VPN [Network] or fails.
 *
 * Fail-closed by construction — this is the only [Resolver]/[Connector] implementation
 * wired into the server, and both paths start from "the current VPN network or throw
 * [NoRouteToHostException]". There is no code path to the default network, Wi-Fi or
 * cellular, and no `VpnService`/`protect()` anywhere (see AGENTS.md invariants).
 *
 * When the VPN network changes or disappears, every socket bound to a stale network is
 * closed (via [EgressLedger] epochs), which makes the blocked relay pumps unwind and
 * the connections die loudly instead of lingering on a dead route.
 */
class VpnEgress(
    private val connectivity: ConnectivityManager,
    private val sweepExecutor: Executor,
    private val onStateChanged: (vpnPresent: Boolean) -> Unit,
) : Resolver, Connector {

    private val ledger = EgressLedger<Network, Socket>()

    @Volatile
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.d(TAG, "VPN network available: $network")
            sweep(ledger.networkAvailable(network))
            onStateChanged(vpnPresent)
        }

        override fun onLost(network: Network) {
            Log.d(TAG, "VPN network lost: $network")
            sweep(ledger.networkLost(network))
            onStateChanged(vpnPresent)
        }
    }

    val vpnPresent: Boolean
        get() = ledger.currentNetwork != null

    fun startTracking() {
        // Default requests carry NOT_VPN; drop it so networks with TRANSPORT_VPN match.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        connectivity.registerNetworkCallback(request, callback)
        registered = true
    }

    fun stopTracking() {
        if (registered) {
            registered = false
            runCatching { connectivity.unregisterNetworkCallback(callback) }
        }
        sweep(ledger.clear())
        onStateChanged(false)
    }

    override fun resolve(host: String): List<InetAddress> {
        val network = ledger.currentNetwork ?: throw NoRouteToHostException(NO_VPN)
        return network.getAllByName(host).toList()
    }

    override fun connect(address: InetAddress, port: Int, timeoutMs: Int): Duplex {
        val network = ledger.currentNetwork ?: throw NoRouteToHostException(NO_VPN)
        val socket = Socket()
        try {
            network.bindSocket(socket)
            if (!ledger.register(network, socket)) {
                throw NoRouteToHostException("VPN network changed during connect")
            }
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(address, port), timeoutMs)
        } catch (e: Exception) {
            ledger.unregister(network, socket)
            runCatching { socket.close() }
            // Fail closed with honest semantics: binding refused (e.g. Stoa excluded from
            // the VPN) is "network unreachable", never a fallback to another network.
            throw if (e is IOException) e else NoRouteToHostException("cannot use VPN network: $e")
        }
        return SocketDuplex(socket) { ledger.unregister(network, socket) }
    }

    private fun sweep(stale: Collection<Socket>) {
        if (stale.isEmpty()) return
        sweepExecutor.execute {
            Log.d(TAG, "closing ${stale.size} socket(s) from stale VPN epoch")
            stale.forEach { runCatching { it.close() } }
        }
    }

    private companion object {
        const val TAG = "StoaEgress"
        const val NO_VPN = "VPN network unavailable"
    }
}
