package stoa.net

/**
 * Single source of truth for "which network is the egress right now", plus the set of
 * live sockets bound to each network.
 *
 * Epoch semantics: whenever the current network changes (new VPN, VPN reconnect with a
 * new handle, VPN gone), every socket that is not bound to the new current network must
 * be closed. Sockets bound to a dead `Network` would otherwise linger silently — the
 * kernel routes are gone but established TCP connections do not necessarily get an RST.
 *
 * Pure logic, generic over the network/socket handle types, so the epoch rules are
 * unit-testable on the JVM. All methods are thread-safe. Callers close the returned
 * sockets (the ledger never performs IO).
 */
class EgressLedger<N : Any, S : Any> {

    private val lock = Any()
    private val tracked = LinkedHashSet<N>() // insertion order = recency of availability
    private val sockets = HashMap<N, MutableSet<S>>()
    private var current: N? = null

    val currentNetwork: N?
        get() = synchronized(lock) { current }

    /** A network became available (or re-announced). Returns sockets that must be closed. */
    fun networkAvailable(network: N): Set<S> = synchronized(lock) {
        tracked.remove(network)
        tracked.add(network)
        setCurrentLocked(network)
    }

    /** A network was lost. Returns sockets that must be closed. */
    fun networkLost(network: N): Set<S> = synchronized(lock) {
        tracked.remove(network)
        val orphans = sockets.remove(network) ?: emptySet()
        val demoted = if (current == network) setCurrentLocked(tracked.lastOrNull()) else emptySet()
        orphans + demoted
    }

    /**
     * Track a socket bound to [network]. Returns false when [network] is no longer the
     * current egress — the caller must abort the connect instead of riding a stale epoch.
     */
    fun register(network: N, socket: S): Boolean = synchronized(lock) {
        if (network != current) return false
        sockets.getOrPut(network) { HashSet() }.add(socket)
        true
    }

    fun unregister(network: N, socket: S) {
        synchronized(lock) { sockets[network]?.remove(socket) }
    }

    /** Stop tracking everything. Returns all live sockets so the caller can close them. */
    fun clear(): Set<S> = synchronized(lock) {
        tracked.clear()
        current = null
        val all = sockets.values.flatten().toSet()
        sockets.clear()
        all
    }

    private fun setCurrentLocked(network: N?): Set<S> {
        if (current == network) return emptySet()
        current = network
        if (network == null) {
            val all = sockets.values.flatten().toSet()
            sockets.clear()
            return all
        }
        val stale = sockets.filterKeys { it != network }.values.flatten().toSet()
        sockets.keys.retainAll(setOf(network))
        return stale
    }
}
