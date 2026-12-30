package com.example.wallet.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.example.wallet.MainActivity
import java.util.concurrent.TimeUnit

/** Checks prices about every 15 minutes (Android may delay it) and notifies once per alert. */
class PriceAlertWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        check(applicationContext)
        return Result.success()
    }

    companion object {
        private val lock = kotlinx.coroutines.sync.Mutex() // the worker and the service must not notify twice

        /** [live] are one-second prices; without them the usual price service is asked. */
        suspend fun check(c: Context, live: Map<String, Double>? = null) = lock.withLock {
            if (PriceAlerts.load(c).none { !it.triggered }) return@withLock
            val prices = live ?: withContext(Dispatchers.IO) { runCatching { PriceService().fetchUsd() }.getOrNull() } ?: return@withLock
            withContext(Dispatchers.IO) {
                // reloaded after the network call, so alerts added or removed meanwhile are kept
                val before = PriceAlerts.load(c)
                val updated = before.map { a ->
                    val price = a.pairPrice(prices)
                    // the fee is looked up only once the price is reached. With a ceiling, stay quiet while the fee is above it
                    // or cannot be read; live prices do not include what is needed for that, so those wait for the usual check
                    val hit = !a.triggered && price != null && a.type.hit(price, a.target)
                    val feeOk = !hit || a.maxFeeUsd <= 0 || (live == null &&
                        runCatching { FeeCheck.swapFeeUsd(com.example.wallet.chain.Chain.valueOf(a.chain), prices) }
                            .fold({ fee -> fee == null || fee <= a.maxFeeUsd }, { false }))
                    if (hit && feeOk) {
                        notify(c, a, price!!)
                        PriceAlerts.requestOpen(c, a.id)
                        a.copy(triggered = true)
                    } else a
                }
                if (updated != before) PriceAlerts.save(c, updated) // not rewritten every second
            }
        }

        private fun notify(c: Context, a: PriceAlert, price: Double) {
            val manager = c.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("alerts", "Price alerts", NotificationManager.IMPORTANCE_HIGH))
            val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val notification = android.app.Notification.Builder(c, "alerts")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("${a.type.label}: ${a.symbol}/${a.quoteSymbol}")
                .setContentText("1 ${a.symbol} = $price ${a.quoteSymbol} (target ${a.target}). Nothing was traded. Open the wallet to swap.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            runCatching { manager.notify(a.id.toInt(), notification) } // refused without the notification permission
        }

        fun schedule(c: Context) {
            val request = PeriodicWorkRequestBuilder<PriceAlertWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(c).enqueueUniquePeriodicWork("price_alerts", ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
