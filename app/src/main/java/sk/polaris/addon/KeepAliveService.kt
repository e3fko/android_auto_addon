package sk.polaris.addon

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

/**
 * Služba na popredí (od 1.4) – drží addon „v popredí“ pre sieť.
 *
 * Príčina výpadkov v aute: mobil so zhasnutou obrazovkou prejde do Doze (aj počas jazdy – „light doze“) a aplikáciám
 * na pozadí systém odstrihne sieť, pustí ju iba v krátkych oknách údržby. Rádio sa potom pýta /now do prázdna
 * sekundy až minútu. Služba počúvajúca upozornenia na to nestačí; služba na popredí (a výnimka z úspory batérie) áno.
 *
 * Kým sa rádio pýtalo za posledných [ACTIVE_MS], drží aj WifiLock (Wi-Fi bez úsporného režimu → bez oneskorení)
 * a čiastočný WakeLock (procesor nezaspí medzi požiadavkami). Mimo auta zámky pustí, beží iba služba.
 */
class KeepAliveService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var shownActive: Boolean? = null

    private val tick = object : Runnable {
        override fun run() {
            updateLocks()
            handler.postDelayed(this, CHECK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val n = notification(radioActive())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Exception) {
            AddonState.log("Služba na popredí: ${e.javaClass.simpleName} ${e.message ?: ""}")
            stopSelf()
            return START_NOT_STICKY
        }
        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        releaseLocks()
        running = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun updateLocks() {
        val active = radioActive()
        if (active) acquireLocks() else releaseLocks()
        if (shownActive != active) {
            shownActive = active
            runCatching { nm().notify(NOTIF_ID, notification(active)) }
        }
    }

    private fun acquireLocks() {
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "polaris-addon:radio").apply {
                    setReferenceCounted(false)
                    acquire()
                }
                if (wakeLock == null) {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "polaris-addon:radio").apply {
                        setReferenceCounted(false)
                        acquire(LOCK_TIMEOUT_MS)
                    }
                }
                AddonState.log("Rádio aktívne – Wi-Fi a procesor nezaspia")
            } else {
                // obnov časový limit (poistka, keby sa zámok nepustil)
                wakeLock?.acquire(LOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            AddonState.log("Zámky: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun releaseLocks() {
        val had = wifiLock != null || wakeLock != null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wifiLock = null
        wakeLock = null
        if (had) AddonState.log("Rádio sa nepýta – zámky Wi-Fi/procesora pustené")
    }

    private fun nm() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun notification(active: Boolean): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm().createNotificationChannel(
                NotificationChannel(CHANNEL, "Spojenie s rádiom", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "Addon beží, aby mu Android pri jazde nevypínal sieť"
                    setShowBadge(false)
                }
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Android Addon")
            .setContentText(if (active) "Posiela skladbu do rádia" else "Čaká na rádio")
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val CHANNEL = "polaris_link"
        private const val NOTIF_ID = 47802
        /** Rádio sa pýtalo za posledných toľko = „v aute“ → držať zámky. */
        const val ACTIVE_MS = 120_000L
        private const val CHECK_MS = 5_000L
        private const val LOCK_TIMEOUT_MS = 10 * 60_000L

        @Volatile var running = false
            private set
        @Volatile private var instance: KeepAliveService? = null

        /** elapsedRealtime poslednej požiadavky z rádia (volá [RadioServer]). */
        @Volatile private var lastRadioAt = 0L

        fun radioActive() = lastRadioAt > 0 && SystemClock.elapsedRealtime() - lastRadioAt < ACTIVE_MS

        /** Požiadavka z rádia – pri prvej po pauze hneď vezmi zámky (nečakaj na ďalšiu kontrolu). */
        fun radioSeen() {
            val wasActive = radioActive()
            lastRadioAt = SystemClock.elapsedRealtime()
            if (!wasActive) instance?.let { s -> s.handler.post { s.updateLocks() } }
        }

        /** Spustí službu (ak ide – Android 12+ ju z pozadia nemusí dovoliť bez výnimky z úspory batérie). */
        fun start(context: Context): Boolean {
            if (running) return true
            return try {
                val i = Intent(context, KeepAliveService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i) else context.startService(i)
                true
            } catch (e: Exception) {
                AddonState.log("Službu na popredí nejde spustiť z pozadia (${e.javaClass.simpleName}) – otvor addon")
                false
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, KeepAliveService::class.java)) }
        }

        fun diagnostics(): String = buildString {
            append("Služba na popredí: ").appendLine(if (running) "beží" else "NEBEŽÍ")
            val s = instance
            append("Zámky Wi-Fi/procesora: ").appendLine(if (s?.wifiLock?.isHeld == true) "držané (rádio aktívne)" else "pustené")
        }
    }
}
