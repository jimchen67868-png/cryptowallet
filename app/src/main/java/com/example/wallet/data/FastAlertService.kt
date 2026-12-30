package com.example.wallet.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import kotlinx.coroutines.*

/** Checks alerts every second while an ongoing notification is shown. Ends when nothing is left to watch. */
class FastAlertService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("fast", "Fast price checks", NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, "fast")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle("Fast price alerts are on")
            .setContentText("Checking every second")
            .setOngoing(true)
            .build()
        // Android may refuse, for example when restarting the service from the background
        val started = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 34) startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(1, note)
        }.isSuccess
        if (!started) { stopSelf(); return START_NOT_STICKY }
        running = true
        if (job?.isActive != true) job = scope.launch {
            var seconds = 0
            while (isActive) {
                val waiting = PriceAlerts.load(applicationContext).filter { !it.triggered }
                if (waiting.isEmpty()) break
                var pause = 1_000L
                runCatching {
                    val live = withContext(Dispatchers.IO) { BinancePrices.fetch(waiting.flatMap { listOf(it.coinId, it.quoteCoinId) }.toSet()) }
                    if (live.isNotEmpty()) PriceAlertWorker.check(applicationContext, live)
                }.onFailure { pause = 60_000L } // rate limited or offline: back off rather than get blocked
                // once a minute the usual source, for coins Binance does not cover and alerts with a fee ceiling
                if (seconds % 60 == 0) runCatching { PriceAlertWorker.check(applicationContext) }
                seconds++
                delay(pause)
            }
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
    }

    companion object {
        @Volatile var running = false
            private set

        private fun prefs(c: Context) = c.getSharedPreferences("fast_alerts", Context.MODE_PRIVATE)

        /** What the person chose; kept across restarts. */
        fun enabled(c: Context) = prefs(c).getBoolean("on", false)

        /** Starts the service again if the switch is on and an alert is still waiting. */
        fun resume(c: Context) {
            if (enabled(c) && PriceAlerts.load(c).any { !it.triggered }) runCatching { set(c, true) }
        }

        fun set(c: Context, on: Boolean) {
            prefs(c).edit().putBoolean("on", on).apply()
            val intent = Intent(c, FastAlertService::class.java)
            if (on) c.startForegroundService(intent) else c.stopService(intent)
        }
    }
}
