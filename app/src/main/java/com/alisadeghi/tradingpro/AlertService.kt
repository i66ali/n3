package com.alisadeghi.tradingpro

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Foreground service: scanning is controlled by serviceEnabled; notifications by alertsEnabled. */
class AlertService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(applicationContext)
        SignalNotifications.ensureChannels(this)
        val builder = if (android.os.Build.VERSION.SDK_INT >= 26)
            androidx.core.app.NotificationCompat.Builder(this, "signals")
        else androidx.core.app.NotificationCompat.Builder(this, "legacy")
        val notification = builder.setSmallIcon(R.drawable.ic_stat_signal)
            .setContentTitle("پایش سیگنال فعال است")
            .setContentText(if (Prefs.signalScanSource == "NOBITEX") "اسکن بازارهای برتر نوبیتکس" else "اسکن نمادهای فعال Biquote")
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
        startForeground(1001, notification)

        scope.launch {
            while (isActive) {
                // Recording/scanning must not depend on notification permission.
                if (Prefs.serviceEnabled || Prefs.autoTradingEnabled) {
                    runCatching {
                        AlertsEngine.scanTopMarkets(
                            context = applicationContext,
                            quoteCurrency = Prefs.scannerQuoteCurrency,
                            tfs = Prefs.selectedSignalTimeframes(),
                            settings = Prefs.indicator,
                            source = Prefs.signalScanSource
                        )
                    }.onFailure { error ->
                        Prefs.lastScanSummary = "خطای اسکن پس‌زمینه: ${error.message ?: error.javaClass.simpleName}"
                        Prefs.lastScanAt = System.currentTimeMillis()
                    }
                }
                delay(Prefs.pollSeconds * 1000L)
            }
        }
        // Monitor stop orders and the local trailing trigger even between scanner cycles.
        scope.launch {
            while (isActive) {
                val hasManagedPositions = Prefs.autoPositions().isNotEmpty()
                if (Prefs.autoTradingEnabled || hasManagedPositions) {
                    runCatching { AutoTradeEngine.monitorPositions(applicationContext) }
                        .onFailure { Prefs.autoTradeStatus = "خطای پایش پوزیشن: ${it.message ?: it.javaClass.simpleName}" }
                }
                // Once entries/scanning are disabled and every managed position has closed, release the service.
                if (!Prefs.autoTradingEnabled && !Prefs.serviceEnabled && Prefs.autoPositions().isEmpty()) {
                    stopSelf()
                    break
                }
                delay(5_000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    /** Android 15+ limits dataSync foreground services to 6h per 24h.
     * Stop cleanly; exchange-side hard stop orders remain in place, but local trailing pauses.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Prefs.autoTradeStatus = if (Prefs.autoPositions().isNotEmpty()) {
            "محدودیت زمانی سرویس پس‌زمینه اندروید فعال شد؛ پایش تریلینگ محلی متوقف شد. حدضرر ثبت‌شده در نوبیتکس باقی است. برای ادامه پایش، برنامه را باز کنید و سرویس را دوباره فعال کنید."
        } else {
            "سرویس پس‌زمینه به محدودیت زمانی اندروید رسید و متوقف شد. برای ادامه اسکن، برنامه را باز و سرویس را دوباره فعال کنید."
        }
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        fun start(context: Context) {
            val intent = Intent(context, AlertService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) ContextCompat.startForegroundService(context, intent)
            else context.startService(intent)
        }
        fun stop(context: Context) {
            Prefs.init(context.applicationContext)
            Prefs.serviceEnabled = false
            Prefs.autoTradingEnabled = false
            if (Prefs.autoPositions().isNotEmpty()) {
                Prefs.autoTradeStatus = "ورودهای خودکار و اسکن خاموش شدند؛ چون پوزیشن مدیریت‌شده باز است، سرویس فقط برای پایش تریلینگ و حدضرر تا بسته‌شدن آخرین پوزیشن فعال می‌ماند."
                start(context.applicationContext)
                return
            }
            context.stopService(Intent(context, AlertService::class.java))
        }
    }
}
