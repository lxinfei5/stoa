package stoa.app

import stoa.socks.Credentials
import stoa.socks.Relay

/**
 * Engine configuration. Defaults follow the spec: loopback-only listen on 1080,
 * no auth, LAN exposure opt-in (and then only with credentials).
 */
data class ServerConfig(
    val port: Int = 1080,
    val bindAllInterfaces: Boolean = false,
    val credentials: Credentials? = null,
    val maxConnections: Int = 256,
    val handshakeTimeoutMs: Int = 10_000,
    val connectTimeoutMs: Int = 10_000,
    val idleTimeoutMs: Int = Relay.DEFAULT_IDLE_TIMEOUT_MS,
    val bufferSize: Int = Relay.DEFAULT_BUFFER_SIZE,
    val backlog: Int = 50,
) {
    init {
        require(port in 0..65535) { "port out of range: $port" } // 0 = ephemeral (tests)
        require(maxConnections > 0) { "maxConnections must be positive" }
        require(handshakeTimeoutMs > 0) { "handshakeTimeoutMs must be positive" }
        require(idleTimeoutMs >= 0) { "idleTimeoutMs must be non-negative" }
        require(!bindAllInterfaces || credentials != null) {
            "listening on all interfaces requires username/password auth"
        }
    }
}
