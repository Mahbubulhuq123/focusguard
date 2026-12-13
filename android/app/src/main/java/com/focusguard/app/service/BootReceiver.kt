package com.focusguard.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.focusguard.app.data.ConfigRepository

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            val cfg = ConfigRepository.getInstance(context).config.value
            if (cfg.setupCompleted) {
                runCatching { UsageMonitorService.start(context) }
            }
        }
    }
}
