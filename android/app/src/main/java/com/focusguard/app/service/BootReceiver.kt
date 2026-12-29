package com.focusguard.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.focusguard.app.data.ConfigRepository
import com.focusguard.app.guard.BankingLockForegroundService
import com.focusguard.app.ui.PermissionHelper

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val repo = ConfigRepository.getInstance(context)
            val cfg = repo.config.value
            if (cfg.setupCompleted) {
                runCatching { UsageMonitorService.start(context) }
            }
            runCatching { PermissionHelper.syncUninstallHardening(context, cfg, unlocked = false) }
            if (repo.isBankingPauseActive(context) &&
                PermissionHelper.isUsageAccessGranted(context) &&
                PermissionHelper.isOverlayPermissionGranted(context)
            ) {
                runCatching {
                    context.startForegroundService(Intent(context, BankingLockForegroundService::class.java))
                }
            } else {
                runCatching {
                    PermissionHelper.ensureAccessibilitySelfHeal(
                        context = context,
                        config = cfg,
                        unlocked = false,
                        bankingPauseActive = false,
                        allowForceRebind = false
                    )
                }
            }
        }
    }
}
