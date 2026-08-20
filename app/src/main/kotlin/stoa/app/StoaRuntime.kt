package stoa.app

import kotlinx.coroutines.flow.MutableStateFlow

data class StoaStatus(
    val running: Boolean = false,
    val vpnPresent: Boolean = false,
    val port: Int = Prefs.DEFAULT_PORT,
    val listenAll: Boolean = false,
    val error: String? = null,
)

/**
 * Single-process bridge between [StoaService] and the UI. The service is the only
 * writer; the UI observes [status] and polls [counters] once per second — and only
 * while it is actually visible, so a backgrounded phone does zero periodic work.
 */
object StoaRuntime {
    val status = MutableStateFlow(StoaStatus())

    @Volatile
    var counters: (() -> ServerEngine.Counters)? = null
}
