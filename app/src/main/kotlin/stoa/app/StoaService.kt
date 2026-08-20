package stoa.app

import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.ServiceCompat
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import stoa.net.VpnEgress

/**
 * Foreground service owning the engine + egress lifecycles.
 *
 * Battery/stability posture for multi-day runs:
 * - No wakelocks, no timers, no polling anywhere in the background path. The only
 *   scheduled work in the whole app is the UI's 1 Hz counter poll while visible.
 * - Notification is IMPORTANCE_LOW and re-posted only when its text actually changes
 *   (state transitions), not per connection or per byte.
 * - START_STICKY: if the system reclaims the process, the proxy comes back listening.
 */
class StoaService : Service() {

    private var engine: ServerEngine? = null
    private var egress: VpnEgress? = null
    private var sweepExecutor: ExecutorService? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastNotificationText: String? = null

    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP -> {
                stopEverything(error = null)
                stopSelf()
                START_NOT_STICKY
            }
            else -> {
                startEverything()
                START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopEverything(error = StoaRuntime.status.value.error)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startEverything() {
        if (engine != null) return
        val prefs = Prefs.load(this)

        goForeground(getString(R.string.notif_paused))

        val config = try {
            prefs.toServerConfig()
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "invalid configuration", e)
            stopEverything(error = e.message)
            stopSelf()
            return
        }

        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "stoa-sweep").apply { isDaemon = true }
        }
        val vpnEgress = VpnEgress(
            connectivity = getSystemService(ConnectivityManager::class.java),
            sweepExecutor = executor,
        ) { _ -> mainHandler.post { publishStatus() } }
        val serverEngine = ServerEngine(config, vpnEgress, vpnEgress) { message ->
            Log.d(TAG, message)
        }

        sweepExecutor = executor
        egress = vpnEgress
        engine = serverEngine

        vpnEgress.startTracking()
        try {
            serverEngine.start()
        } catch (e: IOException) {
            Log.w(TAG, "cannot bind listener", e)
            stopEverything(error = getString(R.string.error_bind, config.port, e.message ?: ""))
            stopSelf()
            return
        }
        StoaRuntime.counters = { serverEngine.counters() }
        publishStatus()
        Log.i(TAG, "started on port ${config.port} (lan=${config.bindAllInterfaces})")
    }

    private fun stopEverything(error: String?) {
        StoaRuntime.counters = null
        engine?.stop()
        engine = null
        egress?.stopTracking()
        egress = null
        sweepExecutor?.shutdown()
        sweepExecutor = null
        lastNotificationText = null
        val prefs = Prefs.load(this)
        StoaRuntime.status.value = StoaStatus(
            running = false,
            vpnPresent = false,
            port = prefs.port,
            listenAll = prefs.listenAll,
            error = error,
        )
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    /** Recomputes public status; re-posts the notification only when its text changed. */
    private fun publishStatus() {
        val runningEngine = engine ?: return
        val vpn = egress?.vpnPresent == true
        val prefs = Prefs.load(this)
        StoaRuntime.status.value = StoaStatus(
            running = true,
            vpnPresent = vpn,
            port = runningEngine.localAddress?.port ?: prefs.port,
            listenAll = prefs.listenAll,
            error = null,
        )
        val text = if (vpn) {
            val host = if (prefs.listenAll) "0.0.0.0" else "127.0.0.1"
            getString(R.string.notif_serving, "$host:${StoaRuntime.status.value.port}")
        } else {
            getString(R.string.notif_paused)
        }
        if (text != lastNotificationText) {
            lastNotificationText = text
            getSystemService(NotificationManager::class.java)
                .notify(Notifications.ID, Notifications.build(this, text))
        }
    }

    private fun goForeground(text: String) {
        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, Notifications.ID, Notifications.build(this, text), type)
    }

    companion object {
        const val ACTION_START = "stoa.app.START"
        const val ACTION_STOP = "stoa.app.STOP"
        private const val TAG = "StoaService"
    }
}
