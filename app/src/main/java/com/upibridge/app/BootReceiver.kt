package com.upibridge.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the bridge after a phone reboot, if it was running before. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val want = context.getSharedPreferences("bridge", Context.MODE_PRIVATE).getBoolean("want", false)
        if (want) {
            try {
                BridgeService.start(context)
            } catch (e: Exception) {
                // Some phones block this; open the app once and press START.
            }
        }
    }
}
