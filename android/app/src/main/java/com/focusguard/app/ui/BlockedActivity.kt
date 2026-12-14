package com.focusguard.app.ui

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.focusguard.app.core.AppCatalog
import com.focusguard.app.core.SchedulerEngine
import com.focusguard.app.ui.theme.FgBg
import com.focusguard.app.ui.theme.FgMuted
import com.focusguard.app.ui.theme.FgSurface
import com.focusguard.app.ui.theme.FgTeal
import com.focusguard.app.ui.theme.FgText
import com.focusguard.app.ui.theme.FocusGuardTheme

class BlockedActivity : ComponentActivity() {

    companion object {
        const val EXTRA_TARGET = "extra_target"
        const val EXTRA_REASON = "extra_reason"
        const val EXTRA_ENDS_AT_MS = "extra_ends_at_ms"
    }

    private var audioFocusRequest: AudioFocusRequest? = null
    private val targetState = mutableStateOf("Distraction")
    private val reasonState = mutableStateOf("Focus Mode Active")
    private val endsAtState = mutableLongStateOf(0L)

    override fun onResume() {
        super.onResume()
        silencingAudioFocusAndPause()
    }

    override fun onDestroy() {
        abandonAudioFocus()
        super.onDestroy()
    }

    private fun silencingAudioFocusAndPause() {
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val t = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener {}
                .build()
            am.requestAudioFocus(req)
            audioFocusRequest = req
        }
    }

    private fun abandonAudioFocus() {
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyBlockIntent(intent)

        // Stay on BlockedActivity until the user explicitly taps Return to Home
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })

        setContent {
            val target = targetState.value
            val reason = reasonState.value
            val endsAtMs = endsAtState.longValue
            val endLabel = if (endsAtMs > 0L) SchedulerEngine.formatTimestamp12h(endsAtMs) else ""

            FocusGuardTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(FgBg)
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = FgSurface),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = "FocusGuard Shield",
                                tint = FgTeal,
                                modifier = Modifier.size(56.dp)
                            )
                            Spacer(Modifier.height(16.dp))
                            Text(
                                text = "Stay Focused",
                                color = FgText,
                                fontSize = 24.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "Blocked: $target",
                                color = FgTeal,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = if (endLabel.isNotEmpty()) "$reason • Until $endLabel" else reason,
                                color = FgMuted,
                                fontSize = 14.sp,
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(24.dp))
                            Button(
                                onClick = {
                                    val home = Intent(Intent.ACTION_MAIN).apply {
                                        addCategory(Intent.CATEGORY_HOME)
                                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                    }
                                    startActivity(home)
                                    finishAndRemoveTask()
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = FgTeal, contentColor = FgBg),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Return to Home", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyBlockIntent(intent)
    }

    private fun applyBlockIntent(intent: Intent?) {
        val rawTarget = intent?.getStringExtra(EXTRA_TARGET) ?: "Distraction"
        targetState.value = resolveDisplayTarget(rawTarget)
        reasonState.value = intent?.getStringExtra(EXTRA_REASON)?.ifBlank { "Focus Mode Active" } ?: "Focus Mode Active"
        endsAtState.longValue = intent?.getLongExtra(EXTRA_ENDS_AT_MS, 0L) ?: 0L
    }

    private fun resolveDisplayTarget(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return "Distraction"
        if (clean.contains('.') && !clean.contains(' ')) {
            val resolved = AppCatalog.resolveAppDisplayName(this, clean)
            if (resolved != clean) return resolved
        }
        return clean
    }
}
