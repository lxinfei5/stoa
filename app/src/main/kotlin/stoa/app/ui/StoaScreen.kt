package stoa.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import stoa.app.Prefs
import stoa.app.R
import stoa.app.ServerEngine
import stoa.app.StoaRuntime

/** JetBrains Mono (OFL): the closest freely-embeddable cousin of Monaco. */
private val MonoFamily = FontFamily(
    Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
    Font(R.font.jetbrains_mono_bold, FontWeight.Bold),
)

private fun TextStyle.mono(): TextStyle = copy(fontFamily = MonoFamily)

private fun monoTypography(): Typography {
    val base = Typography()
    return Typography(
        displayLarge = base.displayLarge.mono(),
        displayMedium = base.displayMedium.mono(),
        displaySmall = base.displaySmall.mono(),
        headlineLarge = base.headlineLarge.mono(),
        headlineMedium = base.headlineMedium.mono(),
        headlineSmall = base.headlineSmall.mono(),
        titleLarge = base.titleLarge.mono(),
        titleMedium = base.titleMedium.mono(),
        titleSmall = base.titleSmall.mono(),
        bodyLarge = base.bodyLarge.mono(),
        bodyMedium = base.bodyMedium.mono(),
        bodySmall = base.bodySmall.mono(),
        labelLarge = base.labelLarge.mono(),
        labelMedium = base.labelMedium.mono(),
        labelSmall = base.labelSmall.mono(),
    )
}

@Composable
fun StoaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) {
            androidx.compose.material3.darkColorScheme()
        } else {
            androidx.compose.material3.lightColorScheme()
        },
        typography = remember { monoTypography() },
        content = content,
    )
}

@Composable
fun StoaScreen(onStart: () -> Unit, onStop: () -> Unit) {
    val context = LocalContext.current
    val status by StoaRuntime.status.collectAsStateWithLifecycle()

    var counters by remember { mutableStateOf(ServerEngine.Counters(0, 0, 0)) }
    LaunchedEffect(status.running) {
        // 1 Hz polling only while this screen is composed and the proxy runs.
        while (status.running) {
            counters = StoaRuntime.counters?.invoke() ?: ServerEngine.Counters(0, 0, 0)
            delay(1_000)
        }
        counters = ServerEngine.Counters(0, 0, 0)
    }

    var prefs by remember { mutableStateOf(Prefs.load(context)) }
    var portText by remember { mutableStateOf(prefs.port.toString()) }

    fun update(values: Prefs.Values) {
        prefs = values
        Prefs.save(context, values)
    }

    val portValid = portText.toIntOrNull()?.let { it in 1..65535 } == true
    val configError = when {
        !portValid -> "Port must be 1\u201365535"
        prefs.authEnabled && (prefs.username.isEmpty() || prefs.password.isEmpty()) ->
            "Auth is on: set username and password"
        else -> null
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                // targetSdk 35 draws edge-to-edge; keep content clear of status/nav bars.
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Header(status.running, status.vpnPresent)

            StatusCard(
                listenLabel = "${if (status.listenAll) "0.0.0.0" else "127.0.0.1"}:${status.port}",
                vpnPresent = status.vpnPresent,
                running = status.running,
                counters = counters,
            )

            if (status.running) {
                Button(
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                ) { Text("Stop") }
            } else {
                Button(
                    onClick = onStart,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = configError == null,
                ) { Text("Start") }
            }

            (status.error ?: configError)?.let { message ->
                Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            SettingsCard(
                prefs = prefs,
                portText = portText,
                portValid = portValid,
                enabled = !status.running,
                onPortText = { text ->
                    portText = text
                    text.toIntOrNull()?.takeIf { it in 1..65535 }?.let { update(prefs.copy(port = it)) }
                },
                onUpdate = ::update,
            )

            AdbHintCard(port = prefs.port)
        }
    }
}

@Composable
private fun Header(running: Boolean, vpnPresent: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Stoa", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.weight(1f))
        val (color, label) = when {
            running && vpnPresent -> Color(0xFF2E7D32) to "Serving"
            running -> Color(0xFFF9A825) to "Paused \u2014 no VPN"
            else -> Color(0xFF757575) to "Stopped"
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Spacer(
                Modifier
                    .size(10.dp)
                    .background(color, CircleShape),
            )
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun StatusCard(
    listenLabel: String,
    vpnPresent: Boolean,
    running: Boolean,
    counters: ServerEngine.Counters,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            InfoRow("Listen", listenLabel)
            InfoRow("VPN network", if (vpnPresent) "present" else "missing")
            if (running) {
                InfoRow("Connections", counters.activeConnections.toString())
                InfoRow(
                    "Traffic",
                    "\u2191 ${formatBytes(counters.bytesUp)} \u00b7 \u2193 ${formatBytes(counters.bytesDown)}",
                )
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun SettingsCard(
    prefs: Prefs.Values,
    portText: String,
    portValid: Boolean,
    enabled: Boolean,
    onPortText: (String) -> Unit,
    onUpdate: (Prefs.Values) -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Settings", style = MaterialTheme.typography.titleMedium)
            if (!enabled) {
                Text(
                    "Stop the proxy to edit settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            OutlinedTextField(
                value = portText,
                onValueChange = onPortText,
                label = { Text("Port") },
                isError = !portValid,
                enabled = enabled,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )

            HorizontalDivider()

            SwitchRow(
                title = "Require username/password",
                subtitle = "SOCKS5 auth (RFC 1929)",
                checked = prefs.authEnabled,
                // Auth cannot be turned off while LAN exposure is on.
                enabled = enabled && !(prefs.authEnabled && prefs.listenAll),
                onChecked = { onUpdate(prefs.copy(authEnabled = it)) },
            )
            if (prefs.authEnabled) {
                OutlinedTextField(
                    value = prefs.username,
                    onValueChange = { onUpdate(prefs.copy(username = it)) },
                    label = { Text("Username") },
                    enabled = enabled,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = prefs.password,
                    onValueChange = { onUpdate(prefs.copy(password = it)) },
                    label = { Text("Password") },
                    enabled = enabled,
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            HorizontalDivider()

            SwitchRow(
                title = "Listen on all interfaces",
                subtitle = "Off = loopback only (default). Turning this on forces auth and exposes the proxy to the local network.",
                checked = prefs.listenAll,
                enabled = enabled,
                onChecked = { checked ->
                    onUpdate(prefs.copy(listenAll = checked, authEnabled = prefs.authEnabled || checked))
                },
            )
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onChecked: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onChecked, enabled = enabled)
    }
}

@Composable
private fun AdbHintCard(port: Int) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("PC access over USB", style = MaterialTheme.typography.titleMedium)
            Text(
                "adb forward tcp:$port tcp:$port",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "curl --socks5-hostname 127.0.0.1:$port https://ifconfig.me",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatBytes(value: Long): String = when {
    value >= 1L shl 30 -> "%.1f GiB".format(value.toDouble() / (1L shl 30))
    value >= 1L shl 20 -> "%.1f MiB".format(value.toDouble() / (1L shl 20))
    value >= 1L shl 10 -> "%.1f KiB".format(value.toDouble() / (1L shl 10))
    else -> "$value B"
}
