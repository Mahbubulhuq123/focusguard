package com.focusguard.app.ui

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.focusguard.app.core.ScannedChannel
import com.focusguard.app.core.YoutubeEducationFilter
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

private const val YOUTUBE_SUBS_URL = "https://www.youtube.com/feed/channels"
private const val DESKTOP_CHROME_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private class YoutubeScannerJsBridge(
    private val onProgress: (Int) -> Unit,
    private val onComplete: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun onScanProgress(count: Int) {
        mainHandler.post { onProgress(count) }
    }

    @JavascriptInterface
    fun onScanComplete(json: String) {
        mainHandler.post { onComplete(json) }
    }

    @JavascriptInterface
    fun onScanError(message: String) {
        mainHandler.post { onError(message) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun YoutubeScanDialog(
    initialChannels: List<ScannedChannel>? = null,
    initialSourceLabel: String = "",
    onDismiss: () -> Unit,
    onAddSelected: (List<String>) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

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
    var scanning by remember { mutableStateOf(false) }
    var progressCount by remember { mutableIntStateOf(0) }
    var errorMsg by remember { mutableStateOf("") }
    var filterText by remember { mutableStateOf("") }
    var showOnlyEdu by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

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
                sourceLabel = parsed.sourceLabel
                scannedChannels = parsed.channels
                selectedKeys = parsed.channels.filter { it.isEducational }.map { channelKey(it) }.toSet()
            }.onFailure { err ->
                errorMsg = err.message ?: "Could not parse file."
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webViewRef?.stopLoading()
                webViewRef?.removeJavascriptInterface("FocusGuardScanner")
                webViewRef?.destroy()
                webViewRef = null
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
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
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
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
                    TextButton(onClick = onDismiss) {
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
                    Text(
                        "Sign in to your YouTube account below (session stays 100% local on your phone). Once your channels appear, tap Scan Now.",
                        color = FgMuted,
                        fontSize = 12.sp
                    )

                    AndroidView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.userAgentString = DESKTOP_CHROME_UA
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                val cm = CookieManager.getInstance()
                                cm.setAcceptCookie(true)
                                cm.setAcceptThirdPartyCookies(this, true)
                                webViewClient = WebViewClient()
                                webChromeClient = WebChromeClient()
                                val bridge = YoutubeScannerJsBridge(
                                    onProgress = { cnt -> progressCount = cnt },
                                    onComplete = { rawJson ->
                                        scanning = false
                                        runCatching { YoutubeEducationFilter.parseScannedChannelsJson(rawJson) }
                                            .onSuccess { parsed ->
                                                if (parsed.isEmpty()) {
                                                    errorMsg = "No subscribed channels found. Sign in and reload YouTube Subscriptions."
                                                } else {
                                                    sourceLabel = "YouTube Account Scan"
                                                    scannedChannels = parsed
                                                    selectedKeys = parsed.filter { it.isEducational }.map { channelKey(it) }.toSet()
                                                }
                                            }
                                            .onFailure { err ->
                                                errorMsg = err.message ?: "Failed to parse scanned channels."
                                            }
                                    },
                                    onError = { msg ->
                                        scanning = false
                                        errorMsg = msg
                                    }
                                )
                                addJavascriptInterface(bridge, "FocusGuardScanner")
                                loadUrl(YOUTUBE_SUBS_URL)
                                webViewRef = this
                            }
                        }
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            enabled = !scanning,
                            onClick = {
                                val wv = webViewRef ?: return@Button
                                errorMsg = ""
                                scanning = true
                                progressCount = 0
                                wv.evaluateJavascript(YoutubeEducationFilter.WEBVIEW_SCAN_JS, null)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                            modifier = Modifier.weight(1.4f)
                        ) {
                            Text(
                                if (scanning) {
                                    if (progressCount > 0) "Scanning ($progressCount)..." else "Scanning..."
                                } else {
                                    "Scan Subscriptions Now"
                                },
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp
                            )
                        }
                        OutlinedButton(
                            enabled = !scanning,
                            onClick = {
                                importLauncher.launch(arrayOf("application/json", "text/csv", "text/comma-separated-values", "text/*", "*/*"))
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Import JSON/CSV", color = FgTeal, fontSize = 12.sp)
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
                        val q = filterText.trim().lowercase()
                        list.filter { ch ->
                            (!showOnlyEdu || ch.isEducational) &&
                                (q.isEmpty() ||
                                    ch.name.lowercase().contains(q) ||
                                    ch.handle.lowercase().contains(q) ||
                                    ch.description.lowercase().contains(q))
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
                                    Text(ch.name, color = FgText, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                    val sub = buildString {
                                        if (ch.handle.isNotBlank()) append(ch.handle)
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
                                    .map { it.name.ifBlank { it.handle } }
                                    .filter { it.isNotBlank() }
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
    ch.id.ifBlank { ch.handle.ifBlank { ch.name } }.lowercase()
