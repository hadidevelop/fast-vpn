package com.fastvpn.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

// Connects when the phone starts, if the user asked for it.
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        AppSettings.init(context)
        val s = AppSettings.value
        if (s.connectOnBoot && s.onboarded) VpnControl.connect(context)
    }
}
