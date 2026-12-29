package com.focusguard.app.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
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
import androidx.compose.ui.platform.LocalLifecycleOwner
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
import com.focusguard.app.guard.ACTION_RESUME_FROM_BANKING
import com.focusguard.app.guard.BankingLockForegroundService
import com.focusguard.app.guard.BankingPauseManager
import com.focusguard.app.guard.BankingVpnManager
import com.focusguard.app.service.FocusAccessibilityService
import java.io.File
import com.focusguard.app.model.ActiveMode
import com.focusguard.app.model.FocusConfig
import com.focusguard.app.model.ProtectionMode
import com.focusguard.app.model.ScheduleRule
import com.focusguard.app.model.ScheduleType
import com.focusguard.app.model.UsageLockoutRule
import com.focusguard.app.model.UsageScope
import com.focusguard.app.service.UsageMonitorService
import com.focusguard.app.ui.theme.FgAmber
import com.focusguard.app.ui.theme.FgBg
import com.focusguard.app.ui.theme.FgBorder
import com.focusguard.app.ui.theme.FgDanger
import com.focusguard.app.ui.theme.FgMuted
import com.focusguard.app.ui.theme.FgSurface
import com.focusguard.app.ui.theme.FgTeal
import com.focusguard.app.ui.theme.FgText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

private val DAY_LABELS = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")

private data class PendingConfirm(
    val title: String,
    val message: String,
    val confirmText: String = "Yes, I'm Sure — Continue",
    val onConfirmed: () -> Unit
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FocusGuardRoot(
    repo: ConfigRepository,
    openUnlockRequested: Boolean,
    onConsumeUnlockRequest: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by repo.config.collectAsState()
    val unlocked by repo.unlocked.collectAsState()
    val effectiveUnlocked = !config.uninstallProtectionEnabled || unlocked
    var bannerMsg by remember { mutableStateOf("") }
    var bannerIsError by remember { mutableStateOf(false) }
    var showUnlockDialog by remember { mutableStateOf(false) }
    var pendingConfirm by remember { mutableStateOf<PendingConfirm?>(null) }
    var upToDateMessage by remember { mutableStateOf("") }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var updateBusy by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableIntStateOf(0) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var tick by remember { mutableIntStateOf(0) }
    var installedApps by remember { mutableStateOf<List<InstalledApp>>(emptyList()) }

    LaunchedEffect(Unit) {
        installedApps = withContext(Dispatchers.IO) {
            AppCatalog.loadLaunchableApps(context)
        }
    }

    fun requestConfirmedAction(title: String, message: String, confirmText: String = "Yes, I'm Sure — Continue", onConfirmed: () -> Unit) {
        pendingConfirm = PendingConfirm(title, message, confirmText, onConfirmed)
    }

    fun requestUnlockWithPause() {
        requestConfirmedAction(
            title = "Unlock FocusGuard Settings?",
            message = "Unlocking lets you delete schedules, remove blocked apps/sites, or change protection mode.\nAdding new rules or updating FocusGuard never requires unlocking."
        ) {
            showUnlockDialog = true
        }
    }

    LaunchedEffect(Unit) {
        repo.pruneExpiredRules()
        withContext(Dispatchers.IO) {
            runCatching { UpdateChecker.checkLatestRelease() }.getOrNull()
        }?.let { updateInfo = it }
        while (true) {
            delay(15_000)
            tick++
            repo.pruneExpiredRules()
            repo.isUnlockedNow()
        }
    }

    LaunchedEffect(openUnlockRequested) {
        if (openUnlockRequested && config.uninstallProtectionEnabled) {
            requestUnlockWithPause()
            bannerMsg = "Uninstall / Settings protection triggered. Confirm & unlock first to modify shield."
            bannerIsError = true
            onConsumeUnlockRequest()
        } else if (openUnlockRequested) {
            onConsumeUnlockRequest()
        }
    }

    fun showStatus(msg: String, isError: Boolean = false) {
        bannerMsg = msg
        bannerIsError = isError
    }

    fun runCheckForUpdate() {
        if (updateBusy) return
        updateBusy = true
        showStatus("Checking GitHub Releases for updates...", false)
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { UpdateChecker.checkLatestRelease() }
            }
            updateBusy = false
            res.onSuccess { info ->
                updateInfo = info
                if (info.updateAvailable) {
                    showStatus("Update available: ${info.latestVersion} (current v${info.currentVersion})!", false)
                } else {
                    showStatus("", false)
                    upToDateMessage = "FocusGuard v${info.currentVersion} is already the latest version."
                }
            }.onFailure {
                showStatus("Update check failed: ${it.message}", true)
            }
        }
    }

    fun runInAppApkUpdate() {
        if (updateBusy) return
        updateBusy = true
        updateProgress = 0
        showStatus("Checking for FocusGuard updates...", false)
        scope.launch {
            val checkRes = withContext(Dispatchers.IO) {
                runCatching { UpdateChecker.checkLatestRelease() }
            }
            val latestInfo = checkRes.getOrElse { err ->
                updateBusy = false
                showStatus("Update check failed: ${err.message}", true)
                return@launch
            }
            updateInfo = latestInfo
            if (!latestInfo.updateAvailable) {
                updateBusy = false
                showStatus("", false)
                upToDateMessage = "FocusGuard v${latestInfo.currentVersion} is already the latest version."
                return@launch
            }

            showStatus("Downloading FocusGuard ${latestInfo.latestVersion} APK in-app...", false)
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val url = latestInfo.downloadUrl
                    if (url.isBlank()) throw IllegalStateException("No APK asset found on latest GitHub Release.")
                    val dest = File(File(context.cacheDir, "updates"), "focusguard-update.apk")
                    UpdateChecker.downloadApk(url, dest) { pct -> updateProgress = pct }
                }
            }
            updateBusy = false
            res.onSuccess { apkFile ->
                val opened = runCatching { PermissionHelper.installApk(context, apkFile) }
                    .onFailure { showStatus("Could not launch installer: ${it.message}", true) }
                    .getOrDefault(false)
                if (opened) {
                    showStatus("Installer opened! Tap Install to update FocusGuard in-place.", false)
                } else {
                    showStatus("Allow 'Install unknown apps' for FocusGuard, then tap Update Now again.", true)
                }
            }.onFailure {
                showStatus("Update download failed: ${it.message}", true)
            }
        }
    }

    if (!config.setupCompleted) {
        OnboardingFlow(repo = repo, onNotify = ::showStatus)
        return
    }

    Scaffold(
        containerColor = FgBg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = FgSurface),
                title = {
                    Column {
                        Text("FocusGuard", color = FgTeal, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        val modeLabel = if (!config.uninstallProtectionEnabled) {
                            "Uninstall Protection: OFF"
                        } else when (config.partner.mode) {
                            ProtectionMode.TELEGRAM -> "Telegram Partner Lock"
                            ProtectionMode.EMAIL -> "Email Partner Lock"
                            ProtectionMode.MASTER_PASSWORD -> "Master Password Lock"
                        }
                        Text(
                            modeLabel,
                            color = if (!config.uninstallProtectionEnabled) FgAmber else FgMuted,
                            fontSize = 11.sp
                        )
                    }
                },
                actions = {
                    if (config.uninstallProtectionEnabled) {
                        if (unlocked) {
                            OutlinedButton(
                                onClick = {
                                    repo.lockNow()
                                    PermissionHelper.syncUninstallHardening(context, repo.config.value, unlocked = false)
                                    showStatus("Settings locked.")
                                },
                                border = BorderStroke(1.dp, FgTeal),
                                modifier = Modifier.padding(end = 8.dp)
                            ) {
                                Icon(Icons.Default.CheckCircle, null, tint = FgTeal)
                                Spacer(Modifier.width(4.dp))
                                Text("Lock", color = FgTeal)
                            }
                        } else {
                            Button(
                                onClick = { requestUnlockWithPause() },
                                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                                modifier = Modifier.padding(end = 8.dp)
                            ) {
                                Icon(Icons.Default.Lock, null)
                                Spacer(Modifier.width(4.dp))
                                Text("Unlock", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar(containerColor = FgSurface) {
                val tabs = listOf(
                    Triple("Overview", Icons.Default.Home, 0),
                    Triple("Lockouts", Icons.Default.Notifications, 1),
                    Triple("Schedules", Icons.Default.DateRange, 2),
                    Triple("Blocking", Icons.Default.Warning, 3),
                    Triple("Shield", Icons.Default.Settings, 4)
                )
                tabs.forEach { (label, icon, idx) ->
                    NavigationBarItem(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label, fontSize = 11.sp) }
                    )
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (bannerMsg.isNotEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (bannerIsError) Color(0xFF450A0A) else Color(0xFF064E3B)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(bannerMsg, color = FgText, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { bannerMsg = "" }) {
                            Text("Dismiss", color = FgTeal)
                        }
                    }
                }
            }

            when (selectedTab) {
                0 -> OverviewTab(
                    config = config,
                    unlocked = effectiveUnlocked,
                    tick = tick,
                    repo = repo,
                    updateInfo = updateInfo,
                    updateBusy = updateBusy,
                    updateProgress = updateProgress,
                    onInstallUpdate = ::runInAppApkUpdate,
                    onConfirmAction = ::requestConfirmedAction,
                    onNotify = ::showStatus
                )
                1 -> LockoutsTab(config, effectiveUnlocked, installedApps, repo, ::showStatus)
                2 -> SchedulesTab(config, effectiveUnlocked, installedApps, repo, ::showStatus)
                3 -> BlockingTab(config, effectiveUnlocked, installedApps, repo, ::showStatus)
                4 -> ShieldTab(
                    config = config,
                    unlocked = unlocked,
                    repo = repo,
                    updateInfo = updateInfo,
                    updateBusy = updateBusy,
                    updateProgress = updateProgress,
                    onCheckUpdate = ::runCheckForUpdate,
                    onInstallUpdate = ::runInAppApkUpdate,
                    onConfirmAction = ::requestConfirmedAction,
                    onNotify = ::showStatus,
                    onRequireUnlock = ::requestUnlockWithPause
                )
            }
        }
    }

    pendingConfirm?.let { pending ->
        AreYouSureDialog(
            title = pending.title,
            message = pending.message,
            confirmText = pending.confirmText,
            onCancel = { pendingConfirm = null },
            onConfirm = {
                val action = pending.onConfirmed
                pendingConfirm = null
                action()
            }
        )
    }

    if (upToDateMessage.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { upToDateMessage = "" },
            containerColor = FgSurface,
            title = { Text("You Are Up to Date", color = FgTeal, fontWeight = FontWeight.Bold) },
            text = { Text(upToDateMessage, color = FgText, fontSize = 14.sp) },
            confirmButton = {
                Button(
                    onClick = { upToDateMessage = "" },
                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
                ) {
                    Text("OK", fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }

    if (showUnlockDialog) {
        UnlockDialog(
            config = config,
            repo = repo,
            onDismiss = { showUnlockDialog = false },
            onSuccess = { msg ->
                showUnlockDialog = false
                showStatus(msg)
            }
        )
    }
}

@Composable
private fun OnboardingFlow(
    repo: ConfigRepository,
    onNotify: (String, Boolean) -> Unit
) {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(FgBg)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        Text("Welcome to FocusGuard", color = FgTeal, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("Quick Setup — Study & Work Blocker", color = FgMuted, fontSize = 13.sp)

        SectionCard("1. Grant Blocker Permissions") {
            Text(
                "Allow Accessibility & Usage Access so FocusGuard can enforce your website, app, and YouTube study schedules.",
                color = FgMuted,
                fontSize = 13.sp
            )
            PermissionsCardBody(showDeviceAdmin = false)
        }

        SectionCard("2. Uninstall Protection (OFF by Default)") {
            Text(
                "Uninstall Protection starts OFF by default so you can explore freely. Whenever you are ready, open the Shield tab -> Enable Uninstall Protection to lock settings & uninstall behind Master Password, Telegram, or Email Partner.",
                color = FgMuted,
                fontSize = 13.sp
            )
            Button(
                onClick = {
                    repo.completeQuickOnboarding()
                    runCatching { UsageMonitorService.start(context) }
                    onNotify("FocusGuard ready! Uninstall Protection is OFF by default.", false)
                },
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Start Using FocusGuard", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun OverviewTab(
    config: FocusConfig,
    unlocked: Boolean,
    tick: Int,
    repo: ConfigRepository,
    updateInfo: UpdateInfo?,
    updateBusy: Boolean,
    updateProgress: Int,
    onInstallUpdate: () -> Unit,
    onConfirmAction: (String, String, String, () -> Unit) -> Unit,
    onNotify: (String, Boolean) -> Unit
) {
    val context = LocalContext.current
    var permRefreshKey by remember { mutableIntStateOf(0) }
    val status = remember(config, tick) { SchedulerEngine.evaluateActiveState(config) }

    if (updateInfo?.updateAvailable == true) {
        SectionCard("Update Available: ${updateInfo.latestVersion}") {
            Text(
                "A newer FocusGuard Android version is ready on GitHub (current v${updateInfo.currentVersion}). Updates work in-app with no OTP.",
                color = FgMuted,
                fontSize = 12.sp
            )
            Button(
                enabled = !updateBusy,
                onClick = onInstallUpdate,
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (updateBusy) "Downloading (${updateProgress}%)..." else "Download & Install Update")
            }
        }
    }

    SectionCard("Focus Shield Status") {
        Text(
            text = if (status.active) "BLOCKING ACTIVE" else "SHIELD IDLE (ARMED)",
            color = if (status.active) FgDanger else FgTeal,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp
        )
        if (status.active) {
            val endTxt = SchedulerEngine.formatTimestamp12h(status.endsAtMs)
            Text("${status.reasonLabel} • Until $endTxt", color = FgText, fontSize = 14.sp)
            Text(
                "${status.effectiveBlockedPackages.size} apps • ${status.effectiveBlockedDomains.size} websites locked right now",
                color = FgMuted,
                fontSize = 12.sp
            )
            if (unlocked && (config.quickLockUntilMs > System.currentTimeMillis() || config.usageLockUntilMs > System.currentTimeMillis())) {
                OutlinedButton(
                    onClick = {
                        onConfirmAction(
                            "End Active Lockout Early?",
                            "You are about to end your active lockout before its scheduled finish time.\nTake 10 seconds to reconsider.",
                            "Yes, End Lockout"
                        ) {
                            runCatching { repo.cancelActiveLockouts() }
                                .onSuccess { onNotify("Active lockout cancelled.", false) }
                                .onFailure { onNotify(it.message ?: "Error", true) }
                        }
                    },
                    border = BorderStroke(1.dp, FgDanger)
                ) {
                    Text("End Active Lockout", color = FgDanger)
                }
            }
        } else {
            Text(
                "${config.schedules.count { it.enabled }} schedules • ${config.usageLockouts.count { it.enabled }} usage caps • ${config.blockedDomains.size} sites • ${config.blockedPackages.size} apps",
                color = FgMuted,
                fontSize = 13.sp
            )
        }

        Spacer(Modifier.height(6.dp))
        Text("Quick Regular Lockout (No OTP needed):", color = FgMuted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("25m" to 25, "50m" to 50, "2h" to 120).forEach { (label, mins) ->
                Button(
                    onClick = {
                        repo.startRegularLockout(System.currentTimeMillis() + mins * 60_000L)
                        runCatching { UsageMonitorService.start(context) }
                        onNotify("Regular Lockout started for $label!", false)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(label, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    SectionCard("Android Shield Permissions") {
        PermissionsCardBody(
            showDeviceAdmin = config.uninstallProtectionEnabled,
            externalRefreshKey = permRefreshKey,
            onRefresh = { permRefreshKey++ },
            onNotify = onNotify
        )
    }

    PauseForBankingCard(
        config = config,
        repo = repo,
        externalRefreshKey = permRefreshKey,
        onRefresh = { permRefreshKey++ },
        onConfirmAction = onConfirmAction,
        onNotify = onNotify
    )
}

@Composable
private fun PauseForBankingCard(
    config: FocusConfig,
    repo: ConfigRepository,
    externalRefreshKey: Int,
    onRefresh: () -> Unit,
    onConfirmAction: (String, String, String, () -> Unit) -> Unit,
    onNotify: (String, Boolean) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val accRunning by FocusAccessibilityService.isRunningFlow.collectAsState()
    var showPauseDialog by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                onRefresh()
                val active = repo.isBankingPauseActive(context)
                val accEnabled = PermissionHelper.isAccessibilityEnabled(context)
                val usageOk = PermissionHelper.isUsageAccessGranted(context)
                val overlayOk = PermissionHelper.isOverlayPermissionGranted(context)
                if (active && !accEnabled && usageOk && overlayOk) {
                    runCatching {
                        context.startForegroundService(
                            Intent(context, BankingLockForegroundService::class.java)
                        )
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val bankingPauseActive = remember(externalRefreshKey) { repo.isBankingPauseActive(context) }
    val accOk = remember(externalRefreshKey) { PermissionHelper.isAccessibilityEnabled(context) }
    val usageOk = remember(externalRefreshKey) { PermissionHelper.isUsageAccessGranted(context) }
    val overlayOk = remember(externalRefreshKey) { PermissionHelper.isOverlayPermissionGranted(context) }
    val canAutoResume = remember(externalRefreshKey) { BankingPauseManager.canAutoResumeAccessibility(context) }
    val tamperEnabled = config.setupCompleted && config.uninstallProtectionEnabled && config.protectionLocked

    SectionCard("Pause for Banking") {
        if (!bankingPauseActive) {
            Text(
                "Temporarily pause FocusGuard so strict banking apps (DBBL NexusPay, Rocket) can open. All non-banking apps will be locked.",
                color = FgMuted,
                fontSize = 12.sp
            )
            if (!accRunning) {
                Text(
                    "Accessibility Blocker is off. Enable it first to use Pause for Banking.",
                    color = FgAmber,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                OutlinedButton(
                    onClick = {
                        if (canAutoResume) {
                            val ok = BankingPauseManager.enableAccessibilityDirect(context, forceRebind = accOk)
                            if (ok) {
                                onRefresh()
                                onNotify("Accessibility Blocker enabled in-app.", false)
                            } else {
                                PermissionHelper.openAccessibilitySettings(context)
                            }
                        } else {
                            PermissionHelper.openAccessibilitySettings(context)
                        }
                    },
                    border = BorderStroke(1.dp, FgAmber),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Enable Accessibility Blocker", color = FgAmber, fontWeight = FontWeight.SemiBold)
                }
            }
            Button(
                onClick = { showPauseDialog = true },
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Pause for banking", fontWeight = FontWeight.SemiBold)
            }
        } else {
            Text(
                "Banking-only mode active — only banking & essential system apps are allowed.",
                color = FgDanger,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp
            )
            Button(
                onClick = {
                    val resumed = BankingPauseManager.resumeFromBankingPause(context)
                    if (resumed) {
                        onRefresh()
                        onNotify("FocusGuard resumed!", false)
                    } else {
                        PermissionHelper.openAccessibilitySettings(context)
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Resume FocusGuard", fontWeight = FontWeight.SemiBold)
            }

            if (!canAutoResume) {
                OutlinedButton(
                    onClick = {
                        val turnOff = {
                            repo.setBankingPauseActive(context, false)
                            repo.clearBankingPause(context)
                            context.stopService(Intent(context, BankingLockForegroundService::class.java))
                            onRefresh()
                            onNotify("Banking pause turned off.", false)
                        }
                        if (BankingPauseManager.requiresChallengeToBypassBankingLock(tamperEnabled, canAutoResume)) {
                            onConfirmAction(
                                "Turn off without resuming?",
                                "Uninstall Protection is ON. Complete the unlock challenge to turn off banking pause without resuming FocusGuard.",
                                "Turn off",
                                turnOff
                            )
                        } else {
                            turnOff()
                        }
                    },
                    border = BorderStroke(1.dp, FgAmber),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (tamperEnabled) "Turn off without resuming" else "Turn off banking pause",
                        color = FgAmber,
                        fontSize = 12.sp
                    )
                }
                Text(
                    "Tip for 1-tap auto-resume: adb shell pm grant com.focusguard.app android.permission.WRITE_SECURE_SETTINGS",
                    color = FgMuted,
                    fontSize = 11.sp
                )
            }
        }
    }

    if (showPauseDialog) {
        AlertDialog(
            onDismissRequest = { showPauseDialog = false },
            title = { Text("Pause for banking?", color = FgText) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "All non-banking apps will be locked while paused. Banking apps (DBBL NexusPay, Rocket, bKash, Nagad, etc.) will remain usable.",
                        color = FgMuted,
                        fontSize = 13.sp
                    )
                    if (!accRunning) {
                        OutlinedButton(
                            onClick = {
                                if (canAutoResume) {
                                    val ok = BankingPauseManager.enableAccessibilityDirect(context, forceRebind = accOk)
                                    if (ok) {
                                        onRefresh()
                                        onNotify("Accessibility Blocker enabled in-app.", false)
                                    } else {
                                        PermissionHelper.openAccessibilitySettings(context)
                                    }
                                } else {
                                    PermissionHelper.openAccessibilitySettings(context)
                                }
                            },
                            border = BorderStroke(1.dp, FgAmber),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Enable Accessibility Blocker", color = FgAmber)
                        }
                    }
                    if (!usageOk) {
                        OutlinedButton(
                            onClick = { PermissionHelper.openUsageAccessSettings(context) },
                            border = BorderStroke(1.dp, FgAmber),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Grant Usage Access", color = FgAmber)
                        }
                    }
                    if (!overlayOk) {
                        OutlinedButton(
                            onClick = { PermissionHelper.openOverlaySettings(context) },
                            border = BorderStroke(1.dp, FgAmber),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Grant Display Over Other Apps", color = FgAmber)
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = usageOk && overlayOk && accRunning,
                    onClick = {
                        val svc = FocusAccessibilityService.instance
                        if (!PermissionHelper.isUsageAccessGranted(context) ||
                            !PermissionHelper.isOverlayPermissionGranted(context) ||
                            svc == null
                        ) {
                            showPauseDialog = false
                            onNotify("Grant Usage access, Overlay, and enable Accessibility first.", true)
                            return@Button
                        }
                        repo.setResumeVpnOnReconnect(context, BankingVpnManager.isRunning(context))
                        BankingVpnManager.stop(context)
                        repo.setBankingPauseActive(context, true)
                        context.startForegroundService(
                            Intent(context, BankingLockForegroundService::class.java)
                        )
                        svc.disableSelf()
                        showPauseDialog = false
                        onRefresh()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
                ) {
                    Text("Pause now")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPauseDialog = false }) {
                    Text("Cancel", color = FgMuted)
                }
            }
        )
    }
}

@Composable
private fun PermissionsCardBody(
    showDeviceAdmin: Boolean = true,
    externalRefreshKey: Int = 0,
    onRefresh: () -> Unit = {},
    onNotify: (String, Boolean) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val accRunning by FocusAccessibilityService.isRunningFlow.collectAsState()
    var localRefreshKey by remember { mutableIntStateOf(0) }
    val combinedKey = externalRefreshKey + localRefreshKey
    val accOk = remember(combinedKey) { PermissionHelper.isAccessibilityEnabled(context) }
    val accActive = accOk && accRunning
    val canAutoResume = remember(combinedKey) { BankingPauseManager.canAutoResumeAccessibility(context) }
    val usageOk = remember(combinedKey) { PermissionHelper.isUsageAccessGranted(context) }
    val adminOk = remember(combinedKey) { PermissionHelper.isDeviceAdminActive(context) }

    PermRow(
        label = "Accessibility Blocker (Apps, Web, YouTube)",
        granted = accActive,
        statusOverride = when {
            accActive -> "Active"
            accOk && !accRunning -> "Reconnecting..."
            else -> "Not enabled"
        }
    ) {
        if (canAutoResume) {
            val ok = BankingPauseManager.enableAccessibilityDirect(context, forceRebind = accOk && !accRunning)
            if (ok) {
                if (repoIsBankingPauseActive(context)) {
                    BankingPauseManager.setBankingPauseActive(context, false)
                    BankingPauseManager.clearBankingPause(context)
                    runCatching {
                        context.stopService(Intent(context, BankingLockForegroundService::class.java))
                    }
                }
                onNotify("Accessibility Blocker enabled in-app.", false)
            } else {
                PermissionHelper.openAccessibilitySettings(context)
            }
        } else {
            PermissionHelper.openAccessibilitySettings(context)
        }
        localRefreshKey++
        onRefresh()
    }
    PermRow("Usage Access (Usage-Based Lockouts)", usageOk) {
        PermissionHelper.openUsageAccessSettings(context)
        localRefreshKey++
        onRefresh()
    }
    if (showDeviceAdmin) {
        PermRow("Device Admin (Uninstall Protection)", adminOk) {
            PermissionHelper.requestDeviceAdmin(context)
            localRefreshKey++
            onRefresh()
        }
    }
    TextButton(onClick = {
        localRefreshKey++
        onRefresh()
    }) {
        Text("Refresh Permission Status", color = FgTeal, fontSize = 12.sp)
    }
}

private fun repoIsBankingPauseActive(context: Context): Boolean =
    ConfigRepository.getInstance(context).isBankingPauseActive(context)

@Composable
private fun PermRow(label: String, granted: Boolean, statusOverride: String? = null, onFix: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = FgText, fontSize = 13.sp)
            Text(
                statusOverride ?: if (granted) "Active" else "Not enabled",
                color = if (granted) FgTeal else FgAmber,
                fontSize = 11.sp
            )
        }
        if (!granted) {
            OutlinedButton(onClick = onFix, border = BorderStroke(1.dp, FgAmber)) {
                Text("Enable", color = FgAmber, fontSize = 12.sp)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LockoutsTab(
    config: FocusConfig,
    unlocked: Boolean,
    installedApps: List<InstalledApp>,
    repo: ConfigRepository,
    onNotify: (String, Boolean) -> Unit
) {
    val context = LocalContext.current
    val appLabelByPkg = remember(installedApps) { installedApps.associate { it.packageName to it.label } }
    var customHours by remember { mutableStateOf("1") }
    var customMins by remember { mutableStateOf("30") }
    var untilDate by remember { mutableStateOf(LocalDate.now().toString()) }
    var untilHour12 by remember { mutableStateOf("10") }
    var untilMin by remember { mutableStateOf("00") }
    var untilAmPm by remember { mutableStateOf("PM") }
    var regCustomTargets by remember { mutableStateOf(false) }
    var regSelectedDomains by remember { mutableStateOf<List<String>>(emptyList()) }
    var regSelectedPackages by remember { mutableStateOf<List<String>>(emptyList()) }

    SectionCard("Regular Lockout (Lock Now / Until Time)") {
        Text("Starts immediately without Partner OTP.", color = FgMuted, fontSize = 12.sp)
        RuleTargetSelector(
            title = "What should this Regular Lockout block?",
            config = config,
            installedApps = installedApps,
            customTargets = regCustomTargets,
            onCustomTargetsChange = { regCustomTargets = it },
            selectedDomains = regSelectedDomains,
            onSelectedDomainsChange = { regSelectedDomains = it },
            selectedPackages = regSelectedPackages,
            onSelectedPackagesChange = { regSelectedPackages = it },
            onNotify = onNotify
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("25m" to 25, "50m" to 50, "2h" to 120, "4h" to 240).forEach { (label, mins) ->
                Button(
                    onClick = {
                        runCatching {
                            repo.startRegularLockout(
                                untilMs = System.currentTimeMillis() + mins * 60_000L,
                                customTargets = regCustomTargets,
                                domains = regSelectedDomains,
                                packages = regSelectedPackages
                            )
                            UsageMonitorService.start(context)
                            onNotify("Locked for $label!", false)
                        }.onFailure { onNotify(it.message ?: "Select at least one app or website.", true) }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(label, fontSize = 12.sp)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = customHours,
                onValueChange = { customHours = it.filter(Char::isDigit).take(2) },
                label = { Text("Hours") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = customMins,
                onValueChange = { customMins = it.filter(Char::isDigit).take(2) },
                label = { Text("Mins") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    val totalMins = (customHours.toIntOrNull() ?: 0) * 60 + (customMins.toIntOrNull() ?: 0)
                    if (totalMins !in 1..4320) {
                        onNotify("Enter between 1 min and 72 hours.", true)
                    } else {
                        runCatching {
                            repo.startRegularLockout(
                                untilMs = System.currentTimeMillis() + totalMins * 60_000L,
                                customTargets = regCustomTargets,
                                domains = regSelectedDomains,
                                packages = regSelectedPackages
                            )
                            UsageMonitorService.start(context)
                            onNotify("Regular Lockout started (${totalMins}m)!", false)
                        }.onFailure { onNotify(it.message ?: "Select at least one app or website.", true) }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
            ) {
                Text("Start")
            }
        }

        Text("Or Lock Until Date & 12-Hour Time:", color = FgMuted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = untilDate,
                onValueChange = { untilDate = it },
                label = { Text("YYYY-MM-DD") },
                modifier = Modifier.weight(1.6f)
            )
            OutlinedTextField(
                value = untilHour12,
                onValueChange = { untilHour12 = it.filter(Char::isDigit).take(2) },
                label = { Text("Hr") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(0.7f)
            )
            OutlinedTextField(
                value = untilMin,
                onValueChange = { untilMin = it.filter(Char::isDigit).take(2) },
                label = { Text("Min") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(0.7f)
            )
            FilterChip(
                selected = true,
                onClick = { untilAmPm = if (untilAmPm == "AM") "PM" else "AM" },
                label = { Text(untilAmPm) }
            )
        }
        Button(
            onClick = {
                runCatching {
                    val d = LocalDate.parse(untilDate.trim())
                    val minOfDay = parse12hToMinute(untilHour12, untilMin, untilAmPm)
                    val targetMs = LocalDateTime.of(d.year, d.monthValue, d.dayOfMonth, minOfDay / 60, minOfDay % 60)
                        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    repo.startRegularLockout(
                        untilMs = targetMs,
                        customTargets = regCustomTargets,
                        domains = regSelectedDomains,
                        packages = regSelectedPackages
                    )
                    UsageMonitorService.start(context)
                    onNotify("Locked until ${SchedulerEngine.formatTimestamp12h(targetMs)}!", false)
                }.onFailure { onNotify(it.message ?: "Invalid date or time.", true) }
            },
            colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Lock Until Specified Time")
        }
    }

    // Usage-Based Lockouts
    var uName by remember { mutableStateOf("") }
    var uScope by remember { mutableStateOf(UsageScope.DISTRACTING_APPS) }
    var uLimit by remember { mutableStateOf("20") }
    var uWindow by remember { mutableStateOf("60") }
    var uLock by remember { mutableStateOf("30") }
    var uActiveMode by remember { mutableStateOf(ActiveMode.ALWAYS) }
    var uDays by remember { mutableStateOf(setOf(1, 2, 3, 4, 5)) }
    var uStartDate by remember { mutableStateOf(LocalDate.now().toString()) }
    var uEndDate by remember { mutableStateOf(LocalDate.now().plusDays(6).toString()) }
    var uRepeatMonthly by remember { mutableStateOf(false) }
    var uCustomTargets by remember { mutableStateOf(false) }
    var uSelectedDomains by remember { mutableStateOf<List<String>>(emptyList()) }
    var uSelectedPackages by remember { mutableStateOf<List<String>>(emptyList()) }

    SectionCard("Usage-Based Lockouts (Add Without OTP)") {
        OutlinedTextField(
            value = uName,
            onValueChange = { uName = it },
            label = { Text("Rule Name (e.g. Social Media Cap)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            UsageScope.entries.forEach { sc ->
                FilterChip(
                    selected = uScope == sc,
                    onClick = { uScope = sc },
                    label = { Text(if (sc == UsageScope.DISTRACTING_APPS) "Distracting Apps" else "All Browsers") }
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = uLimit,
                onValueChange = { uLimit = it.filter(Char::isDigit).take(3) },
                label = { Text("Limit (m)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = uWindow,
                onValueChange = { uWindow = it.filter(Char::isDigit).take(4) },
                label = { Text("Window (m)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = uLock,
                onValueChange = { uLock = it.filter(Char::isDigit).take(4) },
                label = { Text("Lock (m)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                ActiveMode.ALWAYS to "Every Day",
                ActiveMode.WEEKLY to "Weekdays",
                ActiveMode.DATE_RANGE to "Date/Monthday"
            ).forEach { (mode, lbl) ->
                FilterChip(selected = uActiveMode == mode, onClick = { uActiveMode = mode }, label = { Text(lbl, fontSize = 11.sp) })
            }
        }
        if (uActiveMode == ActiveMode.WEEKLY) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                DAY_LABELS.forEachIndexed { idx, lbl ->
                    FilterChip(
                        selected = uDays.contains(idx),
                        onClick = { uDays = if (uDays.contains(idx)) uDays - idx else uDays + idx },
                        label = { Text(lbl, fontSize = 11.sp) }
                    )
                }
            }
        }
        if (uActiveMode == ActiveMode.DATE_RANGE) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = uStartDate, onValueChange = { uStartDate = it }, label = { Text("Start YYYY-MM-DD") }, modifier = Modifier.weight(1f))
                OutlinedTextField(value = uEndDate, onValueChange = { uEndDate = it }, label = { Text("End YYYY-MM-DD") }, modifier = Modifier.weight(1f))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = uRepeatMonthly, onCheckedChange = { uRepeatMonthly = it })
                Text("Repeat these monthdays every month", color = FgText, fontSize = 13.sp)
            }
        }
        RuleTargetSelector(
            title = "Apps & Websites for this Usage Lockout:",
            config = config,
            installedApps = installedApps,
            customTargets = uCustomTargets,
            onCustomTargetsChange = { uCustomTargets = it },
            selectedDomains = uSelectedDomains,
            onSelectedDomainsChange = { uSelectedDomains = it },
            selectedPackages = uSelectedPackages,
            onSelectedPackagesChange = { uSelectedPackages = it },
            onNotify = onNotify
        )
        Button(
            onClick = {
                if (uCustomTargets && uSelectedDomains.isEmpty() && uSelectedPackages.isEmpty()) {
                    onNotify("Select at least one app or website, or choose All Blocked Apps & Sites.", true)
                    return@Button
                }
                val lim = uLimit.toIntOrNull() ?: 20
                val win = uWindow.toIntOrNull() ?: 60
                val lck = uLock.toIntOrNull() ?: 30
                repo.addUsageLockout(
                    UsageLockoutRule(
                        name = uName.ifBlank { "Usage Cap" },
                        scope = uScope,
                        limitMinutes = lim.coerceIn(1, 720),
                        windowMinutes = win.coerceIn(5, 1440),
                        lockoutMinutes = lck.coerceIn(1, 1440),
                        activeMode = uActiveMode,
                        days = uDays,
                        startDate = uStartDate.trim(),
                        endDate = uEndDate.trim(),
                        repeatMonthly = uRepeatMonthly,
                        customTargets = uCustomTargets,
                        blockedDomains = if (uCustomTargets) uSelectedDomains else emptyList(),
                        blockedPackages = if (uCustomTargets) uSelectedPackages else emptyList()
                    )
                )
                uName = ""
                uCustomTargets = false
                uSelectedDomains = emptyList()
                uSelectedPackages = emptyList()
                onNotify("Usage-Based Lockout added!", false)
            },
            colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("+ Add Usage-Based Lockout")
        }

        config.usageLockouts.forEach { rule ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(FgBg, RoundedCornerShape(8.dp))
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(rule.name, color = FgText, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    val scopeTxt = if (rule.scope == UsageScope.DISTRACTING_APPS) "Distracting Apps" else "All Browsers"
                    val modeTxt = when (rule.activeMode) {
                        ActiveMode.ALWAYS -> "Every Day"
                        ActiveMode.WEEKLY -> rule.days.sorted().joinToString(",") { DAY_LABELS[it] }
                        ActiveMode.DATE_RANGE -> if (rule.repeatMonthly) "Monthly (${rule.startDate.takeLast(2)}-${rule.endDate.takeLast(2)})" else "${rule.startDate} to ${rule.endDate}"
                    }
                    Text("$scopeTxt • >${rule.limitMinutes}m in ${rule.windowMinutes}m -> Lock ${rule.lockoutMinutes}m • $modeTxt", color = FgMuted, fontSize = 11.sp)
                    Text(
                        formatTargetsBadge(rule.customTargets, rule.blockedPackages, rule.blockedDomains, appLabelByPkg),
                        color = FgTeal,
                        fontSize = 11.sp
                    )
                }
                IconButton(onClick = {
                    runCatching { repo.removeUsageLockout(rule.id) }
                        .onSuccess { onNotify("Removed ${rule.name}.", false) }
                        .onFailure { onNotify(it.message ?: "Unlock required to delete.", true) }
                }) {
                    Icon(Icons.Default.Delete, "Delete", tint = if (unlocked) FgDanger else FgMuted)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SchedulesTab(
    config: FocusConfig,
    unlocked: Boolean,
    installedApps: List<InstalledApp>,
    repo: ConfigRepository,
    onNotify: (String, Boolean) -> Unit
) {
    val appLabelByPkg = remember(installedApps) { installedApps.associate { it.packageName to it.label } }
    var name by remember { mutableStateOf("") }
    var type by remember { mutableStateOf(ScheduleType.WEEKLY) }
    var days by remember { mutableStateOf(setOf(1, 2, 3, 4, 5)) }
    var startDate by remember { mutableStateOf(LocalDate.now().toString()) }
    var endDate by remember { mutableStateOf(LocalDate.now().plusDays(6).toString()) }
    var repeatMonthly by remember { mutableStateOf(false) }
    var startHr by remember { mutableStateOf("10") }
    var startMin by remember { mutableStateOf("00") }
    var startAmPm by remember { mutableStateOf("AM") }
    var endHr by remember { mutableStateOf("1") }
    var endMin by remember { mutableStateOf("00") }
    var endAmPm by remember { mutableStateOf("PM") }
    var schedCustomTargets by remember { mutableStateOf(false) }
    var schedSelectedDomains by remember { mutableStateOf<List<String>>(emptyList()) }
    var schedSelectedPackages by remember { mutableStateOf<List<String>>(emptyList()) }

    SectionCard("Add Schedule (12-Hour Time, No OTP Needed)") {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Schedule Name (e.g. Exam Study)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = type == ScheduleType.WEEKLY, onClick = { type = ScheduleType.WEEKLY }, label = { Text("Weekly Days") })
            FilterChip(selected = type == ScheduleType.DATE_RANGE, onClick = { type = ScheduleType.DATE_RANGE }, label = { Text("Date / Monthday Range") })
        }

        if (type == ScheduleType.WEEKLY) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                DAY_LABELS.forEachIndexed { idx, lbl ->
                    FilterChip(
                        selected = days.contains(idx),
                        onClick = { days = if (days.contains(idx)) days - idx else days + idx },
                        label = { Text(lbl, fontSize = 11.sp) }
                    )
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = startDate, onValueChange = { startDate = it }, label = { Text("Start YYYY-MM-DD") }, modifier = Modifier.weight(1f))
                OutlinedTextField(value = endDate, onValueChange = { endDate = it }, label = { Text("End YYYY-MM-DD") }, modifier = Modifier.weight(1f))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = repeatMonthly, onCheckedChange = { repeatMonthly = it })
                Text("Repeat every month (e.g. Day 13 - 19)", color = FgText, fontSize = 13.sp)
            }
        }

        Text("Start Time (12h):", color = FgMuted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = startHr, onValueChange = { startHr = it.filter(Char::isDigit).take(2) }, label = { Text("Hr") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
            OutlinedTextField(value = startMin, onValueChange = { startMin = it.filter(Char::isDigit).take(2) }, label = { Text("Min") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
            FilterChip(selected = true, onClick = { startAmPm = if (startAmPm == "AM") "PM" else "AM" }, label = { Text(startAmPm) })
        }
        Text("End Time (12h):", color = FgMuted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = endHr, onValueChange = { endHr = it.filter(Char::isDigit).take(2) }, label = { Text("Hr") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
            OutlinedTextField(value = endMin, onValueChange = { endMin = it.filter(Char::isDigit).take(2) }, label = { Text("Min") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
            FilterChip(selected = true, onClick = { endAmPm = if (endAmPm == "AM") "PM" else "AM" }, label = { Text(endAmPm) })
        }

        RuleTargetSelector(
            title = "Apps & Websites for this Schedule:",
            config = config,
            installedApps = installedApps,
            customTargets = schedCustomTargets,
            onCustomTargetsChange = { schedCustomTargets = it },
            selectedDomains = schedSelectedDomains,
            onSelectedDomainsChange = { schedSelectedDomains = it },
            selectedPackages = schedSelectedPackages,
            onSelectedPackagesChange = { schedSelectedPackages = it },
            onNotify = onNotify
        )

        Button(
            onClick = {
                val trimmedName = name.trim()
                if (trimmedName.isEmpty()) {
                    onNotify("Please enter a schedule name.", true)
                    return@Button
                }
                if (schedCustomTargets && schedSelectedDomains.isEmpty() && schedSelectedPackages.isEmpty()) {
                    onNotify("Select at least one app or website, or choose All Blocked Apps & Sites.", true)
                    return@Button
                }
                runCatching {
                    val sm = parse12hToMinute(startHr, startMin, startAmPm)
                    val em = parse12hToMinute(endHr, endMin, endAmPm)
                    if (type == ScheduleType.DATE_RANGE) {
                        LocalDate.parse(startDate.trim())
                        if (endDate.isNotBlank()) LocalDate.parse(endDate.trim())
                    }
                    val newRule = ScheduleRule(
                        name = trimmedName,
                        type = type,
                        days = days,
                        startDate = startDate.trim(),
                        endDate = endDate.trim().ifBlank { startDate.trim() },
                        repeatMonthly = repeatMonthly,
                        startMinute = sm,
                        endMinute = em,
                        customTargets = schedCustomTargets,
                        blockedDomains = if (schedCustomTargets) schedSelectedDomains else emptyList(),
                        blockedPackages = if (schedCustomTargets) schedSelectedPackages else emptyList()
                    )
                    if (SchedulerEngine.isScheduleExpired(newRule)) {
                        onNotify("That schedule's date and end time have already passed.", true)
                    } else {
                        repo.addSchedule(newRule)
                        name = ""
                        schedCustomTargets = false
                        schedSelectedDomains = emptyList()
                        schedSelectedPackages = emptyList()
                        onNotify("Schedule added!", false)
                    }
                }.onFailure { onNotify(it.message ?: "Invalid schedule input.", true) }
            },
            colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("+ Add Schedule")
        }
    }

    SectionCard("Active Schedules (${config.schedules.size})") {
        if (config.schedules.isEmpty()) {
            Text("No schedules added yet.", color = FgMuted, fontSize = 13.sp)
        }
        config.schedules.forEach { s ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(FgBg, RoundedCornerShape(8.dp))
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(s.name, color = FgText, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    val rangeTxt = "${SchedulerEngine.formatMinute12h(s.startMinute)} - ${SchedulerEngine.formatMinute12h(s.endMinute)}"
                    val whenTxt = if (s.type == ScheduleType.WEEKLY) {
                        s.days.sorted().joinToString(", ") { DAY_LABELS[it] }
                    } else if (s.repeatMonthly) {
                        "Every month: Day ${s.startDate.takeLast(2)} - ${s.endDate.takeLast(2)}"
                    } else {
                        "${s.startDate} to ${s.endDate}"
                    }
                    Text("$rangeTxt • $whenTxt", color = FgMuted, fontSize = 12.sp)
                    Text(
                        formatTargetsBadge(s.customTargets, s.blockedPackages, s.blockedDomains, appLabelByPkg),
                        color = FgTeal,
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = s.enabled,
                    onCheckedChange = { checked ->
                        runCatching { repo.toggleSchedule(s.id, checked) }
                            .onFailure { onNotify(it.message ?: "Unlock required to pause schedule.", true) }
                    }
                )
                IconButton(onClick = {
                    runCatching { repo.removeSchedule(s.id) }
                        .onSuccess { onNotify("Deleted schedule.", false) }
                        .onFailure { onNotify(it.message ?: "Unlock required to delete.", true) }
                }) {
                    Icon(Icons.Default.Delete, "Delete", tint = if (unlocked) FgDanger else FgMuted)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BlockingTab(
    config: FocusConfig,
    unlocked: Boolean,
    installedApps: List<InstalledApp>,
    repo: ConfigRepository,
    onNotify: (String, Boolean) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var domainInput by remember { mutableStateOf("") }
    var appQuery by remember { mutableStateOf("") }
    var showBrowseApps by remember { mutableStateOf(false) }
    var ytInput by remember { mutableStateOf("") }
    var resolvingYt by remember { mutableStateOf(false) }
    var ytFilter by remember { mutableStateOf("") }
    var showAllWhitelisted by remember { mutableStateOf(false) }
    var showYtScanner by remember { mutableStateOf(false) }
    var importedChannels by remember { mutableStateOf<List<ScannedChannel>?>(null) }
    var importedLabel by remember { mutableStateOf("") }

    val appLabelByPkg = remember(installedApps) {
        installedApps.associate { it.packageName to it.label }
    }
    val blockedSet = remember(config.blockedPackages) { config.blockedPackages.toSet() }
    val appSuggestions = remember(installedApps, appQuery, blockedSet) {
        AppCatalog.filterSuggestions(installedApps, appQuery, blockedSet, limit = 8)
    }

    val importChannelsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: throw IllegalStateException("Could not read selected file.")
                    YoutubeEducationFilter.parseImportFile(text)
                }
            }
            res.onSuccess { parsed ->
                importedChannels = parsed.channels
                importedLabel = parsed.sourceLabel
                showYtScanner = true
            }.onFailure { err ->
                onNotify(err.message ?: "Could not import channels file.", true)
            }
        }
    }

    SectionCard("Blocked Websites (${config.blockedDomains.size})") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = domainInput,
                onValueChange = { domainInput = it },
                label = { Text("Domain (e.g. twitch.tv)") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    runCatching { repo.addBlockedDomain(domainInput) }
                        .onSuccess { domainInput = ""; onNotify("Website added!", false) }
                        .onFailure { onNotify(it.message ?: "Invalid domain.", true) }
                },
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
            ) {
                Text("+ Add")
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            config.blockedDomains.forEach { d ->
                FilterChip(
                    selected = false,
                    onClick = {
                        runCatching { repo.removeBlockedDomain(d) }
                            .onSuccess { onNotify("Removed $d.", false) }
                            .onFailure { onNotify(it.message ?: "Unlock required to remove.", true) }
                    },
                    label = { Text("$d  ×", fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(labelColor = if (unlocked) FgText else FgMuted)
                )
            }
        }
    }

    SectionCard("Blocked Distracting Apps (${config.blockedPackages.size})") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = appQuery,
                onValueChange = { appQuery = it },
                label = { Text("App name (e.g. Instagram, TikTok, PUBG)") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    val resolvedPkg = AppCatalog.resolveInputToPackage(appQuery, installedApps, blockedSet)
                    if (resolvedPkg == null) {
                        onNotify("No matching app found for \"$appQuery\". Try another name or browse apps.", true)
                    } else {
                        val displayName = appLabelByPkg[resolvedPkg] ?: resolvedPkg
                        runCatching { repo.addBlockedPackage(resolvedPkg) }
                            .onSuccess {
                                appQuery = ""
                                onNotify("Blocked $displayName!", false)
                            }
                            .onFailure { onNotify(it.message ?: "Could not add app.", true) }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
            ) {
                Text("+ Add")
            }
        }

        if (appQuery.isNotBlank()) {
            if (appSuggestions.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(FgBg, RoundedCornerShape(8.dp))
                        .padding(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("Matching installed apps (tap to block):", color = FgMuted, fontSize = 11.sp)
                    appSuggestions.forEach { app ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(FgSurface, RoundedCornerShape(6.dp))
                                .clickable {
                                    runCatching { repo.addBlockedPackage(app.packageName) }
                                        .onSuccess {
                                            appQuery = ""
                                            onNotify("Blocked ${app.label}!", false)
                                        }
                                        .onFailure { onNotify(it.message ?: "Could not add app.", true) }
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(app.label, color = FgText, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Text(app.packageName, color = FgMuted, fontSize = 10.sp)
                            }
                            Text("+ Block", color = FgTeal, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        }
                    }
                }
            } else if (!appQuery.contains('.')) {
                Text("No matching installed app found.", color = FgMuted, fontSize = 11.sp)
            }
        }

        val browsableApps = remember(installedApps, blockedSet) {
            installedApps.filter { it.packageName !in blockedSet }
        }
        if (browsableApps.isNotEmpty()) {
            TextButton(onClick = { showBrowseApps = !showBrowseApps }) {
                Text(
                    if (showBrowseApps) "Hide Installed Apps" else "Browse Installed Apps (${browsableApps.size})",
                    color = FgTeal,
                    fontSize = 12.sp
                )
            }
            if (showBrowseApps) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    browsableApps.take(40).forEach { app ->
                        FilterChip(
                            selected = false,
                            onClick = {
                                runCatching { repo.addBlockedPackage(app.packageName) }
                                    .onSuccess { onNotify("Blocked ${app.label}!", false) }
                                    .onFailure { onNotify(it.message ?: "Error", true) }
                            },
                            label = { Text("+ ${app.label}", fontSize = 11.sp) }
                        )
                    }
                }
            }
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            config.blockedPackages.forEach { p ->
                val display = appLabelByPkg[p] ?: p
                FilterChip(
                    selected = false,
                    onClick = {
                        runCatching { repo.removeBlockedPackage(p) }
                            .onSuccess { onNotify("Removed $display.", false) }
                            .onFailure { onNotify(it.message ?: "Unlock required to remove.", true) }
                    },
                    label = { Text("$display  ×", fontSize = 11.sp) },
                    colors = FilterChipDefaults.filterChipColors(labelColor = if (unlocked) FgText else FgMuted)
                )
            }
        }
    }

    SectionCard("YouTube Educational-Only Mode") {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Enable YouTube Filter during Focus", color = FgText, fontSize = 13.sp)
            Switch(
                checked = config.youtube.enabled,
                onCheckedChange = {
                    runCatching { repo.updateYoutubeFlags(enabled = it) }
                        .onFailure { err -> onNotify(err.message ?: "Unlock required.", true) }
                }
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Block YouTube Shorts", color = FgText, fontSize = 13.sp)
            Switch(
                checked = config.youtube.blockShorts,
                onCheckedChange = {
                    runCatching { repo.updateYoutubeFlags(blockShorts = it) }
                        .onFailure { err -> onNotify(err.message ?: "Unlock required.", true) }
                }
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Auto-allow Educational & Coding videos", color = FgText, fontSize = 13.sp)
                Text("Checks non-subscribed videos and allows study/coding lectures", color = FgMuted, fontSize = 11.sp)
            }
            Switch(
                checked = config.youtube.allowEducationalVideos,
                onCheckedChange = {
                    runCatching { repo.updateYoutubeFlags(allowEducationalVideos = it) }
                        .onFailure { err -> onNotify(err.message ?: "Unlock required.", true) }
                }
            )
        }

        Text(
            "Auto-scan your subscribed YouTube channels and filter educational channels in 1 click (or import your PC FocusGuard backup JSON / Google Takeout CSV):",
            color = FgMuted,
            fontSize = 12.sp
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    importedChannels = null
                    importedLabel = ""
                    showYtScanner = true
                },
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                modifier = Modifier.weight(1.25f)
            ) {
                Text("Scan YouTube Subs", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = {
                    importChannelsLauncher.launch(arrayOf("application/json", "text/csv", "text/comma-separated-values", "text/*", "*/*"))
                },
                modifier = Modifier.weight(1f)
            ) {
                Text("Import JSON/CSV", color = FgTeal, fontSize = 12.sp)
            }
        }

        OutlinedTextField(
            value = ytInput,
            onValueChange = { ytInput = it },
            label = { Text("Or add manually (channel URL, name, or @handle)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = !resolvingYt,
                onClick = {
                    val raw = ytInput.trim()
                    if (raw.isEmpty()) {
                        onNotify("Enter a YouTube channel name, @handle, or URL.", true)
                        return@Button
                    }
                    resolvingYt = true
                    scope.launch {
                        val resolved = withContext(Dispatchers.IO) {
                            YoutubeEducationFilter.resolveChannelDisplayLabel(raw)
                        }
                        resolvingYt = false
                        runCatching { repo.addYoutubeWhitelist(resolved) }
                            .onSuccess { ytInput = ""; onNotify("Whitelisted: $resolved", false) }
                            .onFailure { onNotify(it.message ?: "Invalid channel.", true) }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                modifier = Modifier.weight(1f)
            ) {
                Text(if (resolvingYt) "Resolving..." else "+ Whitelist")
            }
            Button(
                enabled = !resolvingYt,
                onClick = {
                    val raw = ytInput.trim()
                    if (raw.isEmpty()) {
                        onNotify("Enter a YouTube channel name, @handle, or URL.", true)
                        return@Button
                    }
                    resolvingYt = true
                    scope.launch {
                        val resolved = withContext(Dispatchers.IO) {
                            YoutubeEducationFilter.resolveChannelDisplayLabel(raw)
                        }
                        resolvingYt = false
                        runCatching { repo.addYoutubeBlocklist(resolved) }
                            .onSuccess { ytInput = ""; onNotify("Blocked: $resolved", false) }
                            .onFailure { onNotify(it.message ?: "Invalid channel.", true) }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = FgDanger, contentColor = FgText),
                modifier = Modifier.weight(1f)
            ) {
                Text(if (resolvingYt) "Resolving..." else "+ Block Channel")
            }
        }
        Text("Approved Educational Channels (${config.youtube.whitelistedChannels.size}):", color = FgMuted, fontSize = 12.sp)
        Text("Tap any whitelisted channel to remove it (always unlocked).", color = FgMuted, fontSize = 11.sp)
        if (config.youtube.whitelistedChannels.size > 12) {
            OutlinedTextField(
                value = ytFilter,
                onValueChange = { ytFilter = it },
                label = { Text("Filter whitelisted channels...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
        val filteredWhite = remember(config.youtube.whitelistedChannels, ytFilter) {
            val q = ytFilter.trim().lowercase()
            if (q.isEmpty()) config.youtube.whitelistedChannels
            else config.youtube.whitelistedChannels.filter { it.lowercase().contains(q) }
        }
        val displayedWhite = if (showAllWhitelisted || ytFilter.isNotBlank()) filteredWhite else filteredWhite.take(25)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            displayedWhite.forEach { ch ->
                FilterChip(
                    selected = true,
                    onClick = {
                        runCatching { repo.removeYoutubeWhitelist(ch) }
                            .onSuccess { onNotify("Removed $ch.", false) }
                            .onFailure { onNotify(it.message ?: "Unlock required to remove.", true) }
                    },
                    label = { Text("$ch  ×", fontSize = 11.sp) }
                )
            }
        }
        if (filteredWhite.size > 25 && ytFilter.isBlank()) {
            TextButton(onClick = { showAllWhitelisted = !showAllWhitelisted }) {
                Text(
                    if (showAllWhitelisted) "Show Less" else "Show All (${filteredWhite.size} channels)",
                    color = FgTeal,
                    fontSize = 12.sp
                )
            }
        }
        if (config.youtube.blockedChannels.isNotEmpty()) {
            Text("Explicitly Blocked Channels:", color = FgMuted, fontSize = 12.sp)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                config.youtube.blockedChannels.forEach { ch ->
                    FilterChip(
                        selected = false,
                        onClick = {
                            runCatching { repo.removeYoutubeBlocklist(ch) }
                                .onSuccess { onNotify("Removed $ch.", false) }
                                .onFailure { onNotify(it.message ?: "Unlock required to remove.", true) }
                        },
                        label = { Text("$ch  ×", fontSize = 11.sp) },
                        colors = FilterChipDefaults.filterChipColors(labelColor = if (unlocked) FgText else FgMuted)
                    )
                }
            }
        }
    }

    if (showYtScanner) {
        YoutubeScanDialog(
            initialChannels = importedChannels,
            initialSourceLabel = importedLabel,
            onRegisterYoutubePackage = { pkg -> repo.registerYoutubePackage(pkg) },
            onDismiss = {
                showYtScanner = false
                importedChannels = null
                importedLabel = ""
            },
            onAddSelected = { names ->
                val added = repo.addYoutubeWhitelistBatch(names)
                showYtScanner = false
                importedChannels = null
                importedLabel = ""
                onNotify(
                    if (added > 0) "Added $added educational YouTube channels to whitelist!"
                    else "All selected channels are already in your whitelist.",
                    false
                )
            }
        )
    }
}

@Composable
private fun ShieldTab(
    config: FocusConfig,
    unlocked: Boolean,
    repo: ConfigRepository,
    updateInfo: UpdateInfo?,
    updateBusy: Boolean,
    updateProgress: Int,
    onCheckUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onConfirmAction: (String, String, String, () -> Unit) -> Unit,
    onNotify: (String, Boolean) -> Unit,
    onRequireUnlock: () -> Unit
) {
    val context = LocalContext.current
    var enablingProtectionFlow by remember { mutableStateOf(false) }
    var confirmEnableProtection by remember { mutableStateOf(false) }
    var adminActive by remember { mutableStateOf(PermissionHelper.isDeviceAdminActive(context)) }
    var deviceOwnerActive by remember { mutableStateOf(PermissionHelper.isDeviceOwner(context)) }
    val deviceAdminLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val nowActive = PermissionHelper.isDeviceAdminActive(context)
        adminActive = nowActive
        deviceOwnerActive = PermissionHelper.isDeviceOwner(context)
        if (nowActive) {
            onNotify("Device Admin Uninstall Protection enabled!", false)
        }
    }
    DisposableEffect(context) {
        val owner = context as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                adminActive = PermissionHelper.isDeviceAdminActive(context)
                deviceOwnerActive = PermissionHelper.isDeviceOwner(context)
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    fun launchDeviceAdmin() {
        val launched = runCatching {
            deviceAdminLauncher.launch(PermissionHelper.buildDeviceAdminIntent(context))
            true
        }.getOrElse {
            PermissionHelper.requestDeviceAdmin(context)
        }
        if (!launched) {
            onNotify("Could not open Device Admin screen. Open Settings -> Security -> Device admin apps -> FocusGuard.", true)
        }
    }

    if (config.uninstallProtectionEnabled && enablingProtectionFlow) {
        enablingProtectionFlow = false
    }

    SectionCard("In-App Software Update (v${UpdateChecker.CURRENT_APP_VERSION})") {
        val infoTxt = if (updateInfo?.updateAvailable == true) {
            "New version ${updateInfo.latestVersion} available on GitHub! Updates in-app with no OTP."
        } else {
            "Checks GitHub Releases and installs updates in-app with no unlock or Partner OTP."
        }
        Text(infoTxt, color = FgMuted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = !updateBusy,
                onClick = onCheckUpdate,
                modifier = Modifier.weight(1f)
            ) {
                Text("Check Updates", color = FgTeal, fontSize = 12.sp)
            }
            Button(
                enabled = !updateBusy,
                onClick = onInstallUpdate,
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                modifier = Modifier.weight(1f)
            ) {
                Text(if (updateBusy) "Downloading ${updateProgress}%" else "Update Now", fontSize = 12.sp)
            }
        }
    }

    SectionCard("Uninstall & Settings Protection") {
        if (!config.uninstallProtectionEnabled && !enablingProtectionFlow) {
            Text("Uninstall Protection: OFF (Default)", color = FgAmber, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(
                "Deleting schedules/apps/sites, changing settings, and uninstalling FocusGuard are currently open. Enable Uninstall Protection to lock them behind Master Password, Telegram, or Email Partner.",
                color = FgMuted,
                fontSize = 12.sp
            )
            Button(
                onClick = { confirmEnableProtection = true },
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Enable Uninstall Protection", fontWeight = FontWeight.SemiBold)
            }
        } else if (!config.uninstallProtectionEnabled && enablingProtectionFlow) {
            Text("Step 2: Choose Protection Type", color = FgTeal, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(
                "Select Master Password, Telegram, or Email below and complete setup to turn Uninstall Protection ON.",
                color = FgMuted,
                fontSize = 12.sp
            )
            PartnerSetupWidget(
                config = config,
                unlocked = true,
                enablingFlow = true,
                repo = repo,
                onConfirmAction = onConfirmAction,
                onProtectionActivated = {
                    enablingProtectionFlow = false
                    if (!PermissionHelper.isDeviceAdminActive(context)) {
                        launchDeviceAdmin()
                    }
                },
                onNotify = onNotify
            )
            OutlinedButton(
                onClick = { enablingProtectionFlow = false },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Cancel", color = FgMuted)
            }
        } else {
            val activeTxt = when (config.partner.mode) {
                ProtectionMode.MASTER_PASSWORD -> "Active: Master Password"
                ProtectionMode.TELEGRAM -> "Active: Telegram Partner (${config.partner.partnerName}, ${SecurityManager.maskChatId(config.partner.target)})"
                ProtectionMode.EMAIL -> "Active: Email Partner (${config.partner.partnerName}, ${SecurityManager.maskEmail(config.partner.target)})"
            }
            Text(activeTxt, color = FgTeal, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            if (!unlocked) {
                Text("Unlock with your currently active mode to switch protection modes or turn Uninstall Protection OFF.", color = FgMuted, fontSize = 12.sp)
                Button(
                    onClick = onRequireUnlock,
                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
                ) {
                    Text("Unlock to Change / Disable Protection")
                }
            } else {
                PartnerSetupWidget(
                    config = config,
                    unlocked = unlocked,
                    enablingFlow = false,
                    repo = repo,
                    onConfirmAction = onConfirmAction,
                    onNotify = onNotify
                )
                Spacer(Modifier.height(4.dp))
                OutlinedButton(
                    onClick = {
                        onConfirmAction(
                            "Turn OFF Uninstall Protection?",
                            "Disabling Uninstall Protection turns off settings lock, accessibility tamper shield, and Device Admin.\nTake 10 seconds to make sure.",
                            "Yes, Turn Protection OFF"
                        ) {
                            runCatching {
                                repo.disableUninstallProtection()
                                PermissionHelper.syncUninstallHardening(context, repo.config.value, unlocked = true)
                                PermissionHelper.deactivateDeviceAdmin(context)
                                adminActive = PermissionHelper.isDeviceAdminActive(context)
                                deviceOwnerActive = PermissionHelper.isDeviceOwner(context)
                            }
                                .onSuccess { onNotify("Uninstall Protection is now OFF.", false) }
                                .onFailure { onNotify(it.message ?: "Could not disable protection.", true) }
                        }
                    },
                    border = BorderStroke(1.dp, FgDanger),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Turn OFF Uninstall Protection", color = FgDanger)
                }
            }
        }
    }

    if (confirmEnableProtection) {
        AreYouSureDialog(
            title = "Enable Uninstall Protection?",
            message = "Once enabled, deleting rules, changing settings, and uninstalling FocusGuard will require your chosen protection method.\nWait 10 seconds and tap Yes to select Master Password, Telegram, or Email.",
            confirmText = "Yes, I'm Sure — Continue",
            cancelText = "No",
            positiveConfirm = true,
            onCancel = { confirmEnableProtection = false },
            onConfirm = {
                confirmEnableProtection = false
                enablingProtectionFlow = true
            }
        )
    }

    if (config.uninstallProtectionEnabled || adminActive || deviceOwnerActive) {
        SectionCard("Device Admin Uninstall Shield & Emergency Escape") {
            Text(
                if (adminActive) "Device Admin Uninstall Protection: ENABLED" else "Device Admin Uninstall Protection: NOT ENABLED",
                color = if (adminActive) FgTeal else FgAmber,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "Active Device Admin blocks adb uninstall, pm uninstall, pm disable-user, and dpm remove-active-admin.",
                color = FgMuted,
                fontSize = 11.sp
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!adminActive) {
                    Button(
                        onClick = { launchDeviceAdmin() },
                        colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
                    ) {
                        Text("Enable Device Admin")
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            if (config.uninstallProtectionEnabled && !unlocked) {
                                onNotify("Unlock FocusGuard first before disabling Uninstall Protection.", true)
                                onRequireUnlock()
                            } else {
                                onConfirmAction(
                                    "Deactivate Device Admin Shield?",
                                    "Disabling Device Admin allows FocusGuard to be uninstalled from this phone.\nTake 10 seconds to make sure.",
                                    "Yes, Deactivate Shield"
                                ) {
                                    PermissionHelper.deactivateDeviceAdmin(context)
                                    adminActive = PermissionHelper.isDeviceAdminActive(context)
                                    onNotify("Device Admin deactivated. You may now uninstall FocusGuard.", false)
                                }
                            }
                        },
                        border = BorderStroke(1.dp, FgDanger)
                    ) {
                        Text("Deactivate Device Admin", color = FgDanger)
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            Text("Safe Mode & ADB Uninstall Protection", color = FgText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            if (deviceOwnerActive) {
                Text(
                    "Device Owner (OS Safe Mode & Uninstall Block): ENABLED",
                    color = FgTeal,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                OutlinedButton(
                    onClick = {
                        if (config.uninstallProtectionEnabled && !unlocked) {
                            onNotify("Unlock FocusGuard first before deactivating Device Owner.", true)
                            onRequireUnlock()
                        } else {
                            onConfirmAction(
                                "Deactivate Device Owner?",
                                "This removes OS-level Safe Mode and uninstall blocking.\nTake 10 seconds to make sure.",
                                "Yes, Deactivate"
                            ) {
                                val ok = PermissionHelper.deactivateDeviceOwner(context)
                                deviceOwnerActive = PermissionHelper.isDeviceOwner(context)
                                onNotify(
                                    if (ok) "Device Owner deactivated." else "Could not deactivate Device Owner.",
                                    !ok
                                )
                            }
                        }
                    },
                    border = BorderStroke(1.dp, FgDanger)
                ) {
                    Text("Deactivate Device Owner", color = FgDanger)
                }
            } else {
                Text(
                    "Device Owner (Blocks Hardware Safe Mode): NOT ENABLED",
                    color = FgAmber,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    "To block hardware-button Safe Mode at the OS level, provision once via ADB (Android requires temporarily removing signed-in accounts first): adb shell dpm set-device-owner com.focusguard.app/.admin.FocusDeviceAdminReceiver",
                    color = FgMuted,
                    fontSize = 11.sp
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Block USB & Wireless ADB Connections", color = FgText, fontSize = 13.sp)
                    Text(
                        "Auto-disables USB & Wireless Debugging while Uninstall Protection is ON (requires WRITE_SECURE_SETTINGS or Device Owner).",
                        color = FgMuted,
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = config.blockAdbWhenLocked,
                    onCheckedChange = { enable ->
                        if (enable) {
                            runCatching {
                                repo.setBlockAdbWhenLocked(true)
                                PermissionHelper.syncUninstallHardening(context, repo.config.value, repo.isUnlockedNow())
                            }.onSuccess {
                                onNotify("ADB & Wireless Debugging blocking enabled while locked.", false)
                            }.onFailure {
                                onNotify(it.message ?: "Failed to update ADB lock.", true)
                            }
                        } else {
                            if (config.uninstallProtectionEnabled && !unlocked) {
                                onNotify("Unlock FocusGuard first before disabling ADB blocking.", true)
                                onRequireUnlock()
                            } else {
                                runCatching {
                                    repo.setBlockAdbWhenLocked(false)
                                    PermissionHelper.syncUninstallHardening(context, repo.config.value, repo.isUnlockedNow())
                                }.onSuccess {
                                    onNotify("ADB blocking turned off.", false)
                                }.onFailure {
                                    onNotify(it.message ?: "Failed to update ADB lock.", true)
                                }
                            }
                        }
                    }
                )
            }

            if (config.uninstallProtectionEnabled && config.partner.isPartnerActive()) {
                Spacer(Modifier.height(6.dp))
                if (config.partner.emergencyUnlockAt > System.currentTimeMillis()) {
                    Text(
                        "72h Emergency Escape active — unlocks at ${SchedulerEngine.formatTimestamp12h(config.partner.emergencyUnlockAt)}",
                        color = FgAmber,
                        fontSize = 12.sp
                    )
                    OutlinedButton(onClick = {
                        repo.cancelEmergencyEscape()
                        onNotify("Emergency Escape cancelled.", false)
                    }) {
                        Text("Cancel Emergency Escape", color = FgTeal)
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            onConfirmAction(
                                "Start 72-Hour Emergency Escape?",
                                "Your Accountability Partner will be alerted immediately.\nTake 10 seconds to confirm.",
                                "Yes, Start 72h Escape"
                            ) {
                                repo.startEmergencyEscape()
                                onNotify("72-hour Emergency Escape started (partner alerted).", false)
                            }
                        },
                        border = BorderStroke(1.dp, FgAmber)
                    ) {
                        Text("Start 72h Emergency Escape", color = FgAmber)
                    }
                }
            }
        }
    }
}

@Composable
private fun PartnerSetupWidget(
    config: FocusConfig,
    unlocked: Boolean,
    enablingFlow: Boolean = false,
    repo: ConfigRepository,
    onConfirmAction: ((String, String, String, () -> Unit) -> Unit)? = null,
    onProtectionActivated: (() -> Unit)? = null,
    onNotify: (String, Boolean) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedMode by remember(config.partner.mode, enablingFlow) {
        mutableStateOf(if (enablingFlow) ProtectionMode.MASTER_PASSWORD else config.partner.mode)
    }
    var masterPass1 by remember { mutableStateOf("") }
    var masterPass2 by remember { mutableStateOf("") }
    var partnerName by remember { mutableStateOf(config.partner.partnerName) }
    var emailInput by remember { mutableStateOf("") }
    var otpCode by remember { mutableStateOf("") }
    var awaitingVerify by remember { mutableStateOf(false) }
    var pairStart by remember { mutableStateOf<PairStartResult?>(null) }
    var pairStatus by remember { mutableStateOf<PairStatusResult?>(null) }
    var busy by remember { mutableStateOf(false) }

    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(
            ProtectionMode.MASTER_PASSWORD to "Master Pass",
            ProtectionMode.TELEGRAM to "Telegram",
            ProtectionMode.EMAIL to "Email"
        ).forEach { (m, lbl) ->
            FilterChip(
                selected = selectedMode == m,
                onClick = { selectedMode = m; awaitingVerify = false },
                label = { Text(lbl, fontSize = 12.sp) }
            )
        }
    }

    when (selectedMode) {
        ProtectionMode.MASTER_PASSWORD -> {
            val needsPasswordSetup = enablingFlow || (config.partner.isPartnerActive() && config.passwordHash.isBlank())
            if (needsPasswordSetup) {
                val hasExistingPw = config.passwordHash.isNotBlank()
                Text(
                    if (hasExistingPw) {
                        "Set a new Master Password (min 8 chars), or leave blank to reuse your saved password."
                    } else {
                        "Set a Master Password (min 8 chars) to lock deleting rules, settings, and uninstalling."
                    },
                    color = FgMuted,
                    fontSize = 12.sp
                )
                OutlinedTextField(
                    value = masterPass1,
                    onValueChange = { masterPass1 = it },
                    label = { Text(if (hasExistingPw) "New Password (optional)" else "Master Password (min 8 chars)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (masterPass1.isNotEmpty() || !hasExistingPw) {
                    OutlinedTextField(
                        value = masterPass2,
                        onValueChange = { masterPass2 = it },
                        label = { Text("Confirm Master Password") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Button(
                    enabled = !busy,
                    onClick = {
                        if (masterPass1.isNotEmpty() && masterPass1 != masterPass2) {
                            onNotify("Passwords do not match.", true)
                            return@Button
                        }
                        runCatching { repo.enableMasterPasswordProtection(masterPass1) }
                            .onSuccess {
                                PermissionHelper.syncUninstallHardening(context, repo.config.value, unlocked = false)
                                masterPass1 = ""
                                masterPass2 = ""
                                onProtectionActivated?.invoke()
                                onNotify("Uninstall Protection is now ON (Master Password mode)!", false)
                            }
                            .onFailure { onNotify(it.message ?: "Failed to activate protection.", true) }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Activate Master Password Protection", fontWeight = FontWeight.SemiBold)
                }
            } else if (config.partner.isPartnerActive()) {
                Button(
                    onClick = {
                        val doSwitch = {
                            runCatching { repo.switchToMasterPassword() }
                                .onSuccess { onNotify("Switched protection to Master Password.", false) }
                                .onFailure { onNotify(it.message ?: "Error", true) }
                        }
                        if (onConfirmAction != null) {
                            onConfirmAction(
                                "Switch Back to Master Password?",
                                "Disabling Accountability Partner protection weakens uninstall protection. Your partner will be notified.",
                                "Yes, Switch Mode"
                            ) { doSwitch() }
                        } else {
                            doSwitch()
                        }
                    },
                    enabled = unlocked && !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = FgDanger, contentColor = FgText)
                ) {
                    Text("Switch to Master Password")
                }
            } else {
                Text("Master Password is active. No partner setup needed.", color = FgMuted, fontSize = 12.sp)
            }
        }

        ProtectionMode.TELEGRAM -> {
            Text(
                "Zero-Setup Telegram: generate a 1-click invite link and share it with your partner. No @BotFather needed!",
                color = FgMuted,
                fontSize = 12.sp
            )
            OutlinedTextField(
                value = partnerName,
                onValueChange = { partnerName = it },
                label = { Text("Partner Name (e.g. Friend / Sibling)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                runCatching { RelayClient.startTelegramPair(config.partner.relayUrl) }
                            }
                            busy = false
                            res.onSuccess {
                                pairStart = it
                                pairStatus = null
                                onNotify("Invite link ready! Share it with your partner.", false)
                            }.onFailure { onNotify(it.message ?: "Relay error.", true) }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
                ) {
                    Text("1. Generate Link")
                }
                val invite = pairStart?.inviteUrl
                if (invite != null) {
                    OutlinedButton(onClick = { PermissionHelper.shareInviteLink(context, invite) }) {
                        Text("Share Link", color = FgTeal)
                    }
                }
            }
            pairStart?.let { ps ->
                Text(ps.inviteUrl, color = FgTeal, fontSize = 12.sp)
                Button(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                runCatching { RelayClient.checkTelegramPair(config.partner.relayUrl, ps.pairCode) }
                            }
                            busy = false
                            res.onSuccess { st ->
                                if (!st.paired) {
                                    onNotify("Partner has not tapped Start on the link yet.", true)
                                } else {
                                    pairStatus = st
                                    if (partnerName.isBlank()) partnerName = st.name
                                    busy = true
                                    val sendRes = withContext(Dispatchers.IO) {
                                        runCatching {
                                            repo.startPartnerSetup(
                                                ProtectionMode.TELEGRAM,
                                                partnerName.ifBlank { st.name },
                                                st.chatId,
                                                st.partnerToken
                                            )
                                        }
                                    }
                                    busy = false
                                    sendRes.onSuccess { msg ->
                                        awaitingVerify = true
                                        onNotify(msg, false)
                                    }.onFailure { onNotify(it.message ?: "Failed to send OTP.", true) }
                                }
                            }.onFailure { onNotify(it.message ?: "Check failed.", true) }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("2. Check Partner Connected & Send Code")
                }
            }
            if (awaitingVerify) {
                OtpVerifyRow(otpCode, { otpCode = it }, busy) {
                    runCatching { repo.confirmPartnerSetup(otpCode) }
                        .onSuccess {
                            PermissionHelper.syncUninstallHardening(context, repo.config.value, repo.isUnlockedNow())
                            otpCode = ""
                            awaitingVerify = false
                            onProtectionActivated?.invoke()
                            onNotify("Zero-Setup Telegram Partner Lock Activated! Uninstall Protection is now ON.", false)
                        }
                        .onFailure { onNotify(it.message ?: "Verification failed.", true) }
                }
            }
        }

        ProtectionMode.EMAIL -> {
            Text(
                "Zero-Setup Email: enter only your partner's email address once — no API keys or App Passwords needed!",
                color = FgMuted,
                fontSize = 12.sp
            )
            OutlinedTextField(
                value = emailInput,
                onValueChange = { emailInput = it },
                label = { Text("Partner Email Address") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = partnerName,
                onValueChange = { partnerName = it },
                label = { Text("Partner Name (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                enabled = !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching {
                                repo.startPartnerSetup(ProtectionMode.EMAIL, partnerName, emailInput)
                            }
                        }
                        busy = false
                        res.onSuccess { msg ->
                            awaitingVerify = true
                            onNotify(msg, false)
                        }.onFailure { onNotify(it.message ?: "Email send failed.", true) }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Send 6-Digit Test Code")
            }
            if (awaitingVerify) {
                OtpVerifyRow(otpCode, { otpCode = it }, busy) {
                    runCatching { repo.confirmPartnerSetup(otpCode) }
                        .onSuccess {
                            PermissionHelper.syncUninstallHardening(context, repo.config.value, repo.isUnlockedNow())
                            otpCode = ""
                            awaitingVerify = false
                            onProtectionActivated?.invoke()
                            onNotify("Zero-Setup Email Partner Lock Activated! Uninstall Protection is now ON.", false)
                        }
                        .onFailure { onNotify(it.message ?: "Verification failed.", true) }
                }
            }
        }
    }
}

@Composable
private fun OtpVerifyRow(
    code: String,
    onCodeChange: (String) -> Unit,
    busy: Boolean,
    onConfirm: () -> Unit
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = code,
            onValueChange = { onCodeChange(it.filter(Char::isDigit).take(6)) },
            label = { Text("6-Digit Code") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.weight(1f)
        )
        Button(
            enabled = !busy && code.length == 6,
            onClick = onConfirm,
            colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
        ) {
            Text("Verify")
        }
    }
}

@Composable
private fun AreYouSureDialog(
    title: String,
    message: String,
    confirmText: String = "Yes, I'm Sure — Continue",
    cancelText: String = "No",
    positiveConfirm: Boolean = false,
    onCancel: () -> Unit,
    onConfirm: () -> Unit
) {
    var secondsLeft by remember { mutableIntStateOf(10) }

    LaunchedEffect(Unit) {
        while (secondsLeft > 0) {
            delay(1000L)
            secondsLeft--
        }
    }

    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = FgSurface,
        title = {
            Column {
                Text(
                    "FOCUS DEFENSE SHIELD — ARE YOU SURE?",
                    color = if (positiveConfirm) FgTeal else FgDanger,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp
                )
                Spacer(Modifier.height(4.dp))
                Text(title, color = FgText, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message, color = FgMuted, fontSize = 13.sp)
                Text(
                    if (secondsLeft > 0) "Pause ${secondsLeft}s to make sure you really want to continue."
                    else "Countdown finished. Continue, or tap $cancelText to cancel.",
                    color = if (secondsLeft > 0) FgAmber else FgTeal,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp
                )
            }
        },
        confirmButton = {
            Button(
                enabled = secondsLeft == 0,
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (positiveConfirm) FgTeal else FgDanger,
                    contentColor = if (positiveConfirm) FgBg else FgText
                )
            ) {
                Text(if (secondsLeft > 0) "Wait ${secondsLeft}s..." else confirmText)
            }
        },
        dismissButton = {
            if (positiveConfirm) {
                OutlinedButton(onClick = onCancel) {
                    Text(cancelText, color = FgMuted, fontWeight = FontWeight.SemiBold)
                }
            } else {
                Button(
                    onClick = onCancel,
                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
                ) {
                    Text(cancelText, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    )
}

@Composable
private fun UnlockDialog(
    config: FocusConfig,
    repo: ConfigRepository,
    onDismiss: () -> Unit,
    onSuccess: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val partnerMode = config.partner.isPartnerActive()
    var secret by remember { mutableStateOf("") }
    var infoMsg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = FgSurface,
        title = {
            Text(
                if (partnerMode) "Unlock via ${if (config.partner.mode == ProtectionMode.TELEGRAM) "Telegram" else "Email"} Partner OTP"
                else "Unlock with Master Password",
                color = FgText
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (partnerMode) {
                    Button(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching { repo.requestActivePartnerOtp("unlock") }
                                }
                                busy = false
                                infoMsg = res.getOrElse { it.message ?: "Failed to send OTP." }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Send 6-Digit Code to Partner")
                    }
                }
                if (infoMsg.isNotEmpty()) {
                    Text(infoMsg, color = FgAmber, fontSize = 12.sp)
                }
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = {
                        Text(
                            if (partnerMode) "Enter 6-Digit Code"
                            else "Master Password"
                        )
                    },
                    visualTransformation = if (!partnerMode) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    runCatching { repo.unlock(secret) }
                        .onSuccess {
                            PermissionHelper.syncUninstallHardening(context, repo.config.value, unlocked = true)
                            onSuccess(it)
                        }
                        .onFailure { infoMsg = it.message ?: "Unlock failed." }
                },
                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
            ) {
                Text("Unlock")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = FgMuted) }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleTargetSelector(
    title: String,
    config: FocusConfig,
    installedApps: List<InstalledApp>,
    customTargets: Boolean,
    onCustomTargetsChange: (Boolean) -> Unit,
    selectedDomains: List<String>,
    onSelectedDomainsChange: (List<String>) -> Unit,
    selectedPackages: List<String>,
    onSelectedPackagesChange: (List<String>) -> Unit,
    onNotify: (String, Boolean) -> Unit
) {
    var domainDraft by remember { mutableStateOf("") }
    var appQuery by remember { mutableStateOf("") }
    val appLabelByPkg = remember(installedApps) { installedApps.associate { it.packageName to it.label } }
    val selectedPkgSet = remember(selectedPackages) { selectedPackages.toSet() }
    val appSuggestions = remember(installedApps, appQuery, selectedPkgSet) {
        AppCatalog.filterSuggestions(installedApps, appQuery, selectedPkgSet, limit = 6)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(FgBg, RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(title, color = FgMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(
                selected = !customTargets,
                onClick = { onCustomTargetsChange(false) },
                label = { Text("All Blocked Apps & Sites", fontSize = 11.sp) }
            )
            FilterChip(
                selected = customTargets,
                onClick = { onCustomTargetsChange(true) },
                label = { Text("Select Specific Apps / Sites", fontSize = 11.sp) }
            )
        }

        if (customTargets) {
            Text(
                "Websites (${selectedDomains.size} selected):",
                color = FgMuted,
                fontSize = 11.sp
            )
            val domainPool = remember(config.blockedDomains, selectedDomains) {
                (config.blockedDomains + selectedDomains).distinct()
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                domainPool.forEach { d ->
                    val picked = selectedDomains.contains(d)
                    FilterChip(
                        selected = picked,
                        onClick = {
                            onSelectedDomainsChange(if (picked) selectedDomains - d else selectedDomains + d)
                        },
                        label = { Text(d, fontSize = 11.sp) }
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = domainDraft,
                    onValueChange = { domainDraft = it },
                    label = { Text("Add website (e.g. reddit.com)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        val norm = DomainAndYoutubeMatcher.normalizeDomain(domainDraft)
                        if (norm == null) {
                            onNotify("Invalid domain (example: reddit.com).", true)
                        } else {
                            if (!selectedDomains.contains(norm)) {
                                onSelectedDomainsChange(selectedDomains + norm)
                            }
                            domainDraft = ""
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
                ) {
                    Text("+")
                }
            }

            Text(
                "Apps (${selectedPackages.size} selected):",
                color = FgMuted,
                fontSize = 11.sp
            )
            val pkgPool = remember(config.blockedPackages, selectedPackages) {
                (config.blockedPackages + selectedPackages).distinct()
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                pkgPool.forEach { p ->
                    val picked = selectedPackages.contains(p)
                    val label = appLabelByPkg[p] ?: p
                    FilterChip(
                        selected = picked,
                        onClick = {
                            onSelectedPackagesChange(if (picked) selectedPackages - p else selectedPackages + p)
                        },
                        label = { Text(label, fontSize = 11.sp) }
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = appQuery,
                    onValueChange = { appQuery = it },
                    label = { Text("Search installed app by name...") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        val resolved = AppCatalog.resolveInputToPackage(appQuery, installedApps, selectedPkgSet)
                        if (resolved == null) {
                            onNotify("No matching app found for \"$appQuery\".", true)
                        } else {
                            if (!selectedPackages.contains(resolved)) {
                                onSelectedPackagesChange(selectedPackages + resolved)
                            }
                            appQuery = ""
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg)
                ) {
                    Text("+")
                }
            }
            if (appQuery.isNotBlank() && appSuggestions.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    appSuggestions.forEach { app ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(FgSurface, RoundedCornerShape(6.dp))
                                .clickable {
                                    if (!selectedPackages.contains(app.packageName)) {
                                        onSelectedPackagesChange(selectedPackages + app.packageName)
                                    }
                                    appQuery = ""
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(app.label, color = FgText, fontSize = 12.sp, modifier = Modifier.weight(1f))
                            Text("+ Select", color = FgTeal, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            val total = selectedDomains.size + selectedPackages.size
            Text(
                text = if (total == 0) "Pick at least 1 app or website above."
                else "Selected: ${selectedPackages.size} app${if (selectedPackages.size == 1) "" else "s"}, ${selectedDomains.size} website${if (selectedDomains.size == 1) "" else "s"}",
                color = if (total == 0) FgAmber else FgTeal,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

private fun formatTargetsBadge(
    customTargets: Boolean,
    packages: List<String>,
    domains: List<String>,
    appLabelByPkg: Map<String, String>
): String {
    if (!customTargets) return "Targets: All Blocked Apps & Sites"
    val parts = mutableListOf<String>()
    if (packages.isNotEmpty()) {
        val names = packages.take(2).map { appLabelByPkg[it] ?: it }
        val extra = if (packages.size > 2) " +${packages.size - 2}" else ""
        parts.add("Apps: ${names.joinToString(", ")}$extra")
    }
    if (domains.isNotEmpty()) {
        val sites = domains.take(2).joinToString(", ")
        val extra = if (domains.size > 2) " +${domains.size - 2}" else ""
        parts.add("Sites: $sites$extra")
    }
    return if (parts.isEmpty()) "Targets: Custom (none)" else "Targets: ${parts.joinToString(" • ")}"
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = FgSurface),
        border = BorderStroke(1.dp, FgBorder),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(title, color = FgText, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            content()
        }
    }
}

private fun parse12hToMinute(hrStr: String, minStr: String, amPm: String): Int {
    val h12 = hrStr.toIntOrNull() ?: throw IllegalArgumentException("Invalid hour (1-12).")
    val m = minStr.toIntOrNull() ?: 0
    require(h12 in 1..12 && m in 0..59) { "Enter a valid 12-hour time (1-12 and 00-59)." }
    val h24 = when {
        amPm == "AM" && h12 == 12 -> 0
        amPm == "PM" && h12 != 12 -> h12 + 12
        else -> h12
    }
    return h24 * 60 + m
}
