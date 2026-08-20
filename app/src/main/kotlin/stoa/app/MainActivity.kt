package stoa.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import stoa.app.ui.StoaScreen
import stoa.app.ui.StoaTheme

class MainActivity : ComponentActivity() {

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // The proxy must run either way; the permission only controls notification visibility.
            startProxyService()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            StoaTheme {
                StoaScreen(onStart = ::startWithPermission, onStop = ::stopProxyService)
            }
        }
    }

    private fun startWithPermission() {
        val needsPrompt = Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needsPrompt) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startProxyService()
        }
    }

    private fun startProxyService() {
        ContextCompat.startForegroundService(
            this,
            Intent(this, StoaService::class.java).setAction(StoaService.ACTION_START),
        )
    }

    private fun stopProxyService() {
        startService(Intent(this, StoaService::class.java).setAction(StoaService.ACTION_STOP))
    }
}
