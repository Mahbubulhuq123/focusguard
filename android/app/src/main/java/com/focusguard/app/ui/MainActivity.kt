package com.focusguard.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import com.focusguard.app.data.ConfigRepository
import com.focusguard.app.service.UsageMonitorService
import com.focusguard.app.ui.theme.FocusGuardTheme

class MainActivity : ComponentActivity() {

    private val promptUnlockFromTamper = mutableStateOf(false)

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional notification permission */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val repo = ConfigRepository.getInstance(this)
        if (repo.config.value.setupCompleted) {
            runCatching { UsageMonitorService.start(this) }
            runCatching { PermissionHelper.syncUninstallHardening(this, repo.config.value, repo.isUnlockedNow()) }
        }

        setContent {
            FocusGuardTheme {
                FocusGuardRoot(
                    repo = repo,
                    openUnlockRequested = promptUnlockFromTamper.value,
                    onConsumeUnlockRequest = { promptUnlockFromTamper.value = false }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("open_unlock", false) == true) {
            promptUnlockFromTamper.value = true
        }
    }
}
