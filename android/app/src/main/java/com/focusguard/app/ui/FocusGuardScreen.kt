package com.focusguard.app.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.focusguard.app.core.AppCatalog
import com.focusguard.app.core.DomainAndYoutubeMatcher
import com.focusguard.app.core.InstalledApp
import com.focusguard.app.core.PairStartResult
import com.focusguard.app.core.PairStatusResult
import com.focusguard.app.core.RelayClient
import com.focusguard.app.core.ScannedChannel
import com.focusguard.app.core.SchedulerEngine
import com.focusguard.app.core.SecurityManager
import com.focusguard.app.core.UpdateChecker
import com.focusguard.app.core.UpdateInfo
import com.focusguard.app.core.YoutubeEducationFilter
import com.focusguard.app.data.ConfigRepository
import java.io.File
import com.focusguard.app.model.ActiveMode
import com.focusguard.app.model.FocusConfig
import com.focusguard.app.model.ProtectionMode
import com.focusguard.app.model.ScheduleRule
import com.focusguard.app.model.ScheduleType
import com.focusguard.app.model.UsageLockoutRule
import com.focusguard.app.model.UsageScope
import com.focusguard.app.service.FocusAccessibilityService
import com.focusguard.app.service.UsageMonitorService
import com.focusguard.app.ui.PermissionHelper
import com.focusguard.app.ui.theme.FgAmber
import com.focusguard.app.ui.theme.FgBg

class FocusGuardScreen {

    @Composable
    fun BankingPauseCard(
        context: Context,
        repo: ConfigRepository,
        onBankingPauseToggle: (active: Boolean) -> Unit,
        onResumeClicked: () -> Unit,
        canAutoResume: Boolean,
        tamperEnabled: Boolean
    ) {
        val bankingPauseActive = repo.isBankingPauseActive(context)
        val usageOk = PermissionHelper.isUsageAccessGranted(context)
        val overlayOk = PermissionHelper.isOverlayPermissionGranted(context)

        if (!bankingPauseActive) {
            // Show Pause for Banking card - disabled until both permissions are granted
            Column(
                horizontalArrangement = Arrangement.start,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "Pause for Banking Mode",
                    color = FgText,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp
                )
                Text(
                    "Strict banking apps (DBBL NexusPay, Rocket, etc.) will remain usable\nwhile other apps are locked. Non-banking apps will be blocked.",
                    color = FgMuted,
                    fontSize = 12.sp
                )

                // Keep Pause now disabled if either permission is missing (fail-closed)
                if (usageOk && overlayOk) {
                    OutlinedButton(
                        onClick = {
                            // Set banking pause flag first
                            BankingPauseManager.setBankingPauseActive(context, true)
                            repo.setBankingPauseActive(context, true)
                            // Save VPN state before stopping
                            BankingPauseManager.setResumeVpnOnReconnect(context, BankingVpnManager.isRunning(context))
                            BankingVpnManager.stop(context)
                            // Stop the accessibility service
                            FocusAccessibilityService.instance?.disableSelf()
                            // Start the banking lock service
                            val bankingIntent = Intent(context, BankingLockForegroundService::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                            }
                            context.startForegroundService(bankingIntent)
                            onBankingPauseToggle(true)
                        },
                        border = BorderStroke(1.dp, FgTeal),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Pause now", color = FgTeal, fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    // Show disabled state or one-tap Settings buttons
                    if (!usageOk) {
                        OutlinedButton(
                            onClick = { PermissionHelper.openUsageAccessSettings(context) },
                            border = BorderStroke(1.dp, FgAmber),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Enable Usage Access", color = FgAmber, fontSize = 12.sp)
                        }
                    }
                    if (!overlayOk) {
                        OutlinedButton(
                            onClick = { PermissionHelper.openOverlaySettings(context) },
                            border = BorderStroke(1.dp, FgAmber),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Enable Overlay", color = FgAmber, fontSize = 12.sp)
                        }
                    }
                }
            }
        } else {
            // Banking Pause is Active - show lock overlay state
            Column(
                horizontalArrangement = Arrangement.start,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "Banking Pause Active — Only banking/MFS apps allowed",
                    color = FgDanger,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )

                // Resume FocusGuard button (1-tap auto-resume when possible)
                OutlinedButton(
                    onClick = onResumeClicked,
                    border = BorderStroke(1.dp, FgTeal),
                    modifier = Modifier.weight(1f)
                ) {
                    if (canAutoResume) {
                        Text("Resume FocusGuard", color = FgTeal, fontWeight = FontWeight.SemiBold)
                    } else {
                        Text("Open Accessibility Settings", color = FgAmber, fontSize = 12.sp)
                    }
                }

                // Secondary button only when !canAutoResume
                if (!canAutoResume) {
                    OutlinedButton(
                        onClick = {
                            if (tamperEnabled) {
                                // Turn off without resuming (challenge-gated if tamperEnabled)
                                BankingPauseManager.setBankingPauseActive(context, false)
                                repo.setBankingPauseActive(context, false)
                                BankingVpnManager.stop(context)
                                onBankingPauseToggle(false)
                            } else {
                                // Turn off banking pause without challenge
                                BankingPauseManager.setBankingPauseActive(context, false)
                                repo.setBankingPauseActive(context, false)
                                BankingVpnManager.stop(context)
                                onBankingPauseToggle(false)
                            }
                        },
                        border = BorderStroke(1.dp, FgAmber),
                        modifier = Modifier.weight(1f)
                    ) {
                        if (tamperEnabled) {
                            Text("Turn off without resuming", color = FgAmber, fontSize = 12.sp)
                        } else {
                            Text("Turn off banking pause", color = FgAmber, fontSize = 12.sp)
                        }
                    }
                }

                // 1-line ADB tip when !canAutoResume
                if (!canAutoResume) {
                    Text(
                        "ADB tip: `adb shell pm grant com.focusguard.app android.permission.WRITE_SECURE_SETTINGS`",
                        color = FgMuted,
                        fontSize = 11.sp
                    )
                }
            }
        }
    }
}