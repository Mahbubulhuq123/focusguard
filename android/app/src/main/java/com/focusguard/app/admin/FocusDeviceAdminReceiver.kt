package com.focusguard.app.admin

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import com.focusguard.app.data.ConfigRepository
import com.focusguard.app.ui.PermissionHelper

class FocusDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        val repo = ConfigRepository.getInstance(context)
        PermissionHelper.syncUninstallHardening(context, repo.config.value, repo.isUnlockedNow())
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        val repo = ConfigRepository.getInstance(context)
        if (!repo.isUnlockedNow()) {
            repo.sendAlertAsync("uninstall")
            return "FocusGuard Uninstall Protection is active. Your Accountability Partner has been notified. Unlock FocusGuard first before disabling."
        }
        return "Disabling FocusGuard Device Admin allows uninstalling FocusGuard."
    }

    override fun onDisabled(context: Context, intent: Intent) {
        val repo = ConfigRepository.getInstance(context)
        if (!repo.isUnlockedNow()) {
            repo.sendAlertAsync("uninstall")
        }
    }
}
