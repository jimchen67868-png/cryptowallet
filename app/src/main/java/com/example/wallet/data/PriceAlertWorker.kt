package com.example.wallet.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.*
import com.example.wallet.MainActivity
import java.util.concurrent.TimeUnit

/** Checks prices about every 15 minutes (Android may delay it) and notifies once per alert. */
class PriceAlertWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val c = applicationContext
        if (PriceAlerts.load(c).none { !it.triggered }) return Result.success()
        val prices = runCatching { PriceService().fetchUsd() }.getOrNull() ?: return Result.success()
        // reloaded after the network call, so alerts added or removed meanwhile are kept
        val updated = PriceAlerts.load(c).map { a ->
            val price = prices[a.coinId]
            // with a fee ceiling, stay quiet while the fee is above it or cannot be read; it is tried again next time
            val feeOk = a.maxFeeUsd <= 0 || runCatching { FeeCheck.swapFeeUsd(com.example.wallet.chain.Chain.valueOf(a.chain), prices) }
                .fold({ fee -> fee == null || fee <= a.maxFeeUsd }, { false })
            if (!a.triggered && price != null && a.type.hit(price, a.target) && feeOk) {
                notify(c, a, price)
                a.copy(triggered = true)
            } else a
        }
        PriceAlerts.save(c, updated)
        return Result.success()
    }

    private fun notify(c: Context, a: PriceAlert, price: Double) {
        val manager = c.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("alerts", "Price alerts", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = android.app.Notification.Builder(c, "alerts")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("${a.type.label}: ${a.symbol}")
            .setContentText("Price is $price USD (target ${a.target}). Nothing was traded. Open the wallet to swap.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(a.id.toInt(), notification) } // refused without the notification permission
    }

    companion object {
        fun schedule(c: Context) {
            val request = PeriodicWorkRequestBuilder<PriceAlertWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(c).enqueueUniquePeriodicWork("price_alerts", ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
