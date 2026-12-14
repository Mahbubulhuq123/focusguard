package com.focusguard.app.ui

import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.focusguard.app.core.AppCatalog
import com.focusguard.app.core.InstalledApp
import com.focusguard.app.core.ScannedChannel
import com.focusguard.app.core.YoutubeEducationFilter
import com.focusguard.app.core.YoutubeScanSession
import com.focusguard.app.ui.theme.FgAmber
import com.focusguard.app.ui.theme.FgBg
import com.focusguard.app.ui.theme.FgBorder
import com.focusguard.app.ui.theme.FgMuted
import com.focusguard.app.ui.theme.FgSurface
import com.focusguard.app.ui.theme.FgTeal
import com.focusguard.app.ui.theme.FgText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private const val YOUTUBE_SUBS_URL = "https://www.youtube.com/feed/channels"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun YoutubeScanDialog(
    initialChannels: List<ScannedChannel>? = null,
    initialSourceLabel: String = "",
    onRegisterYoutubePackage: (String) -> Unit = {},
    onDismiss: () -> Unit,
    onAddSelected: (List<String>) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val isScanning by YoutubeScanSession.isScanning.collectAsState()
    val capturedNames by YoutubeScanSession.capturedChannels.collectAsState()

    var scannedChannels by remember(initialChannels) { mutableStateOf(initialChannels) }
    var sourceLabel by remember(initialSourceLabel) { mutableStateOf(initialSourceLabel) }
    var selectedKeys by remember(initialChannels) {
        mutableStateOf(
            initialChannels
                ?.filter { it.isEducational }
                ?.map { channelKey(it) }
                ?.toSet()
                ?: emptySet()
        )
    }
    var errorMsg by remember { mutableStateOf("") }
    var filterText by remember { mutableStateOf("") }
    var showOnlyEdu by remember { mutableStateOf(false) }
    var ytApps by remember { mutableStateOf<List<InstalledApp>>(emptyList()) }
    var allApps by remember { mutableStateOf<List<InstalledApp>>(emptyList()) }
    var selectedYtApp by remember { mutableStateOf<InstalledApp?>(null) }
    var showCustomAppPicker by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val loadedYt = withContext(Dispatchers.IO) { AppCatalog.loadEnabledYoutubeApps(context) }
        ytApps = loadedYt
        if (selectedYtApp == null) {
            selectedYtApp = loadedYt.firstOrNull()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        errorMsg = ""
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: throw IllegalStateException("Could not read selected file.")
                    YoutubeEducationFilter.parseImportFile(text)
                }
            }
            res.onSuccess { parsed ->
                YoutubeScanSession.stop()
                sourceLabel = parsed.sourceLabel
                scannedChannels = parsed.channels
                selectedKeys = parsed.channels.filter { it.isEducational }.map { channelKey(it) }.toSet()
            }.onFailure { err ->
                errorMsg = err.message ?: "Could not parse file."
            }
        }
    }

    Dialog(
        onDismissRequest = {
            YoutubeScanSession.stop()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = FgBg,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, FgBorder),
            modifier = Modifier
                .fillMaxSize()
                .padding(10.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (scannedChannels == null) "Scan YouTube Subscriptions" else "Review Educational Channels",
                            color = FgTeal,
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp
                        )
                        if (sourceLabel.isNotBlank() && scannedChannels != null) {
                            Text("Source: $sourceLabel", color = FgMuted, fontSize = 11.sp)
                        }
                    }
                    TextButton(onClick = {
                        YoutubeScanSession.stop()
                        onDismiss()
                    }) {
                        Text("Close", color = FgMuted)
                    }
                }

                if (errorMsg.isNotEmpty()) {
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF450A0A))) {
                        Text(errorMsg, color = FgText, fontSize = 12.sp, modifier = Modifier.padding(10.dp))
                    }
                }

                val list = scannedChannels
                if (list == null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        val accOk = PermissionHelper.isAccessibilityEnabled(context)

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
                                Text(
                                    "1. Scan from YouTube App (Official or Patched — No Login)",
                                    color = FgText,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                                Text(
                                    "Works with both official YouTube and patched/modded YouTube (ReVanced, RVX, Vanced, etc.) — no Google sign-in required:\n" +
                                        "• Tap Start Scan below to open your YouTube app.\n" +
                                        "• Open Subscriptions → All and scroll slowly through your channels.\n" +
                                        "• Switch back to FocusGuard and tap \"Finish & Auto-Filter\".",
                                    color = FgMuted,
                                    fontSize = 12.sp
                                )

                                if (ytApps.size > 1) {
                                    Text("Select YouTube App:", color = FgMuted, fontSize = 11.sp)
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        ytApps.forEach { app ->
                                            FilterChip(
                                                selected = selectedYtApp?.packageName == app.packageName,
                                                onClick = { selectedYtApp = app },
                                                label = { Text(app.label, fontSize = 11.sp) }
                                            )
                                        }
                                    }
                                } else if (selectedYtApp != null) {
                                    Text(
                                        "Detected: ${selectedYtApp!!.label} (${selectedYtApp!!.packageName})",
                                        color = FgTeal,
                                        fontSize = 11.sp
                                    )
                                } else {
                                    Text(
                                        "No standard YouTube app auto-detected. You can start scan and open your YouTube app manually, or pick it below.",
                                        color = FgAmber,
                                        fontSize = 11.sp
                                    )
                                }

                                if (!accOk) {
                                    Text(
                                        "Enable FocusGuard Accessibility Service first so FocusGuard can read your scrolled Subscriptions list.",
                                        color = FgAmber,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    OutlinedButton(
                                        onClick = { PermissionHelper.openAccessibilitySettings(context) },
                                        border = BorderStroke(1.dp, FgAmber),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Enable Accessibility Service", color = FgAmber)
                                    }
                                }

                                if (isScanning || capturedNames.isNotEmpty()) {
                                    Card(
                                        colors = CardDefaults.cardColors(containerColor = FgBg),
                                        border = BorderStroke(1.dp, FgTeal),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Text(
                                                "Captured ${capturedNames.size} subscribed channels",
                                                color = FgTeal,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 13.sp
                                            )
                                            Text(
                                                if (isScanning) "Scan is active — switch to YouTube and scroll your All Subscriptions list, then return here."
                                                else "Ready to filter educational channels.",
                                                color = FgMuted,
                                                fontSize = 11.sp
                                            )
                                        }
                                    }
                                }

                                val activeApp = selectedYtApp
                                Button(
                                    enabled = accOk,
                                    onClick = {
                                        errorMsg = ""
                                        if (activeApp != null) {
                                            onRegisterYoutubePackage(activeApp.packageName)
                                            YoutubeScanSession.start(targetPkg = activeApp.packageName)
                                            val deepLink = Intent(Intent.ACTION_VIEW, Uri.parse(YOUTUBE_SUBS_URL)).apply {
                                                setPackage(activeApp.packageName)
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            val launched = runCatching {
                                                context.startActivity(deepLink)
                                                true
                                            }.getOrDefault(false)
                                            if (!launched) {
                                                val fallback = context.packageManager.getLaunchIntentForPackage(activeApp.packageName)
                                                if (fallback != null) {
                                                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    context.startActivity(fallback)
                                                } else {
                                                    errorMsg = "Could not launch ${activeApp.label}. Open it manually while Scan is active."
                                                }
                                            }
                                        } else {
                                            YoutubeScanSession.start(targetPkg = "")
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        when {
                                            activeApp != null && isScanning -> "Re-Open ${activeApp.label} (Keep Scanning)"
                                            activeApp != null -> "Open ${activeApp.label} & Start Scan"
                                            isScanning -> "Scan Active — Open Your YouTube App Now"
                                            else -> "Start Scan (Then Open Your YouTube App)"
                                        },
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }

                                TextButton(
                                    onClick = {
                                        showCustomAppPicker = !showCustomAppPicker
                                        if (showCustomAppPicker && allApps.isEmpty()) {
                                            scope.launch {
                                                allApps = withContext(Dispatchers.IO) {
                                                    AppCatalog.loadLaunchableApps(context)
                                                }
                                            }
                                        }
                                    }
                                ) {
                                    Text(
                                        if (showCustomAppPicker) "Hide Custom App Picker" else "Using a different modded YouTube? Pick App",
                                        color = FgTeal,
                                        fontSize = 11.sp
                                    )
                                }
                                if (showCustomAppPicker && allApps.isNotEmpty()) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        allApps.take(40).forEach { app ->
                                            FilterChip(
                                                selected = selectedYtApp?.packageName == app.packageName,
                                                onClick = {
                                                    selectedYtApp = app
                                                    onRegisterYoutubePackage(app.packageName)
                                                    showCustomAppPicker = false
                                                },
                                                label = { Text(app.label, fontSize = 11.sp) }
                                            )
                                        }
                                    }
                                }

                                if (capturedNames.isNotEmpty()) {
                                    Button(
                                        onClick = {
                                            YoutubeScanSession.stop()
                                            val classified = capturedNames
                                                .map { YoutubeEducationFilter.classifyChannel("", "", it, "") }
                                                .sortedWith(
                                                    compareByDescending<ScannedChannel> { it.isEducational }
                                                        .thenBy { it.name.lowercase(Locale.US) }
                                                )
                                            sourceLabel = activeApp?.label?.let { "$it Scan" } ?: "YouTube App Scan"
                                            scannedChannels = classified
                                            selectedKeys = classified.filter { it.isEducational }.map { channelKey(it) }.toSet()
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = FgAmber, contentColor = FgBg),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            "Finish & Auto-Filter (${capturedNames.size} Channels)",
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }

                        Card(
                            colors = CardDefaults.cardColors(containerColor = FgSurface),
                            border = BorderStroke(1.dp, FgBorder),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    "2. Or Import PC FocusGuard Backup / Takeout CSV",
                                    color = FgText,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                                Text(
                                    "Already have your educational channels on Windows FocusGuard? Export Backup (.json) from PC or download subscriptions.csv from Google Takeout, then import it here in 1 tap.",
                                    color = FgMuted,
                                    fontSize = 12.sp
                                )
                                OutlinedButton(
                                    onClick = {
                                        importLauncher.launch(arrayOf("application/json", "text/csv", "text/comma-separated-values", "text/*", "*/*"))
                                    },
                                    border = BorderStroke(1.dp, FgTeal),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Import JSON / CSV File", color = FgTeal, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                } else {
                    val eduCount = remember(list) { list.count { it.isEducational } }
                    Text(
                        "Found ${list.size} channels — $eduCount educational auto-selected. Uncheck or add any channel below:",
                        color = FgMuted,
                        fontSize = 12.sp
                    )

                    OutlinedTextField(
                        value = filterText,
                        onValueChange = { filterText = it },
                        label = { Text("Filter scanned channels...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = !showOnlyEdu,
                            onClick = { showOnlyEdu = false },
                            label = { Text("All (${list.size})", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = showOnlyEdu,
                            onClick = { showOnlyEdu = true },
                            label = { Text("Educational ($eduCount)", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = false,
                            onClick = {
                                selectedKeys = list.filter { it.isEducational }.map { channelKey(it) }.toSet()
                            },
                            label = { Text("Select Auto-Edu", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = false,
                            onClick = { selectedKeys = emptySet() },
                            label = { Text("Clear", fontSize = 11.sp) }
                        )
                    }

                    val visible = remember(list, filterText, showOnlyEdu) {
                        val q = filterText.trim().lowercase(Locale.US)
                        list.filter { ch ->
                            (!showOnlyEdu || ch.isEducational) &&
                                (q.isEmpty() ||
                                    ch.name.lowercase(Locale.US).contains(q) ||
                                    ch.handle.lowercase(Locale.US).contains(q) ||
                                    ch.description.lowercase(Locale.US).contains(q))
                        }
                    }

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(visible, key = { channelKey(it) }) { ch ->
                            val key = channelKey(ch)
                            val checked = key in selectedKeys
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(FgSurface, RoundedCornerShape(8.dp))
                                    .clickable {
                                        selectedKeys = if (checked) selectedKeys - key else selectedKeys + key
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { isChecked ->
                                        selectedKeys = if (isChecked) selectedKeys + key else selectedKeys - key
                                    }
                                )
                                Column(Modifier.weight(1f)) {
                                    val displayTitle = YoutubeEducationFilter.formatChannelEntry(ch.name, ch.handle, ch.id)
                                    Text(displayTitle, color = FgText, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                    val sub = buildString {
                                        if (ch.handle.isNotBlank() && !displayTitle.contains(ch.handle, ignoreCase = true)) {
                                            append(ch.handle)
                                        }
                                        if (ch.isEducational && ch.matchedReason.isNotBlank()) {
                                            if (isNotEmpty()) append(" • ")
                                            append("Edu: ${ch.matchedReason}")
                                        }
                                    }
                                    if (sub.isNotBlank()) {
                                        Text(
                                            sub,
                                            color = if (ch.isEducational) FgTeal else FgMuted,
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(2.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                YoutubeScanSession.clear()
                                scannedChannels = null
                                errorMsg = ""
                            },
                            modifier = Modifier.weight(0.8f)
                        ) {
                            Text("Rescan", color = FgAmber, fontSize = 12.sp)
                        }
                        Button(
                            enabled = selectedKeys.isNotEmpty(),
                            onClick = {
                                val chosenNames = list
                                    .filter { channelKey(it) in selectedKeys }
                                    .map { YoutubeEducationFilter.formatChannelEntry(it.name, it.handle, it.id) }
                                    .filter { it.isNotBlank() }
                                YoutubeScanSession.clear()
                                onAddSelected(chosenNames)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                            modifier = Modifier.weight(1.5f)
                        ) {
                            Text("Add Selected (${selectedKeys.size}) to Whitelist", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

private fun channelKey(ch: ScannedChannel): String =
    ch.id.ifBlank { ch.handle.ifBlank { ch.name } }.lowercase(Locale.US)
