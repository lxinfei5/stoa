package stoa.app

import android.content.Context
import androidx.core.content.edit
import stoa.socks.Credentials

object Prefs {
    const val DEFAULT_PORT = 1080

    data class Values(
        val port: Int = DEFAULT_PORT,
        val listenAll: Boolean = false,
        val authEnabled: Boolean = false,
        val username: String = "",
        val password: String = "",
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("stoa", Context.MODE_PRIVATE)

    fun load(context: Context): Values = prefs(context).let { p ->
        Values(
            port = p.getInt("port", DEFAULT_PORT),
            listenAll = p.getBoolean("listen_all", false),
            authEnabled = p.getBoolean("auth_enabled", false),
            username = p.getString("auth_user", "").orEmpty(),
            password = p.getString("auth_pass", "").orEmpty(),
        )
    }

    fun save(context: Context, values: Values) {
        prefs(context).edit {
            putInt("port", values.port)
            putBoolean("listen_all", values.listenAll)
            putBoolean("auth_enabled", values.authEnabled)
            putString("auth_user", values.username)
            putString("auth_pass", values.password)
        }
    }
}

/** @throws IllegalArgumentException when the combination is unsafe (LAN without auth). */
fun Prefs.Values.toServerConfig(): ServerConfig {
    val credentials =
        if (authEnabled && username.isNotEmpty() && password.isNotEmpty()) {
            Credentials(username, password)
        } else {
            null
        }
    return ServerConfig(
        port = port,
        bindAllInterfaces = listenAll,
        credentials = credentials,
    )
}
