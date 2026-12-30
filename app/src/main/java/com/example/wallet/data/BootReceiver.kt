package com.example.wallet.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts fast alerts after a phone restart or an app update. The alerts themselves are already saved. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            FastAlertService.resume(context)
        }
    }
}
