package sk.polaris.addon

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Služba „prístup k upozorneniam“ – systém ju drží pri živote, preto v nej beží sledovanie
 * Spotify ([PlayerWatcher]) aj spojenie s rádiom ([RadioServer], [LinkClient]).
 * Od 3.0 odovzdáva aj upozornenia do [NotifHub] (iba pre spárované rádio).
 */
class AddonListenerService : NotificationListenerService() {

    private val main = Handler(Looper.getMainLooper())
    private var watcher: PlayerWatcher? = null
    private var link: LinkClient? = null
    private var server: RadioServer? = null
    private var prefs: AddonPrefs? = null
    /** Posledná skladba – pre zálohu zapnutú za behu. */
    @Volatile private var lastNp: NowPlaying? = null

    override fun onListenerConnected() {
        AddonState.setListener(true)
        AddonState.log("Služba spustená")
        val prefs = AddonPrefs(this)
        this.prefs = prefs
        NotifHub.init(this)
        NotifHub.rescan(this)
        // hlavná cesta: rádio sa pýta HTTP serveru v mobile; LinkClient (mobil sa pripája k rádiu, UDP/TCP) je
        // záloha – od 1.3 beží iba ak je zapnutá v Nastaveniach
        val srv = RadioServer(deviceName(), { prefs.enabled }) { c -> main.post { watcher?.command(c) } }
        val w = PlayerWatcher(this, ComponentName(this, AddonListenerService::class.java), prefs) { np ->
            lastNp = np
            AddonState.setTrack(np)
            srv.update(np)
            link?.update(np)
        }
        server = srv
        watcher = w
        instance = this
        srv.start()
        syncFallback()
        w.start()
        syncKeepAlive()
    }

    /** 1.4: služba na popredí beží, kým je zapnuté posielanie do rádia (inak Doze odstrihne sieť). */
    private fun syncKeepAlive() {
        val p = prefs ?: return
        if (p.enabled) KeepAliveService.start(this) else KeepAliveService.stop(this)
    }

    /** Spustí / zastaví zálohu (LinkClient) podľa nastavenia. Volá sa na hlavnom vlákne. */
    private fun syncFallback() {
        val p = prefs ?: return
        val l = link
        if (p.fallback && l == null) {
            val n = LinkClient(this, p) { c -> main.post { watcher?.command(c) } }
            link = n
            n.start()
            n.update(lastNp)
            AddonState.log("Záloha (UDP/TCP) zapnutá")
        } else if (!p.fallback) {
            if (l != null) {
                l.stop()
                link = null
                AddonState.log("Záloha (UDP/TCP) vypnutá")
            }
            AddonState.setLink(LinkStatus(LinkPhase.OFF, detail = "vypnutá"))
        }
    }

    override fun onListenerDisconnected() {
        AddonState.log("Služba zastavená")
        AddonState.setListener(false)
        shutdown()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        watcher?.stop()
        watcher = null
        link?.stop()
        link = null
        server?.stop()
        server = null
        if (instance === this) instance = null
    }

    private fun deviceName(): String {
        val m = android.os.Build.MODEL ?: "Mobil"
        val b = android.os.Build.MANUFACTURER ?: ""
        return if (m.startsWith(b, ignoreCase = true)) m else "$b $m".trim()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null && prefs != null) NotifHub.onPosted(this, sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null && prefs != null) NotifHub.onRemoved(sbn)
    }

    companion object {
        @Volatile private var instance: AddonListenerService? = null

        /** Nastavenia sa zmenili (aktivita) – nanovo vyber prehrávač a pripoj sa. */
        fun settingsChanged() {
            val s = instance ?: return
            s.main.post {
                s.watcher?.refresh()
                NotifHub.rescan(s)
                s.syncFallback()
                s.syncKeepAlive()
                s.link?.reconnect()
            }
        }

        fun diagnostics(): String {
            val s = instance ?: return "Služba nebeží (chýba prístup k upozorneniam?)\n"
            return buildString {
                val st = AddonState.server.value
                appendLine(if (st.running) "Server beží na :${Protocol.HTTP_PORT}" else "Server nebeží ${st.error ?: ""}")
                appendLine(
                    if (st.lastIp.isEmpty()) "Rádio sa ešte nepýtalo"
                    else "Rádio sa pýtalo z ${st.lastIp} (${st.lastTime}) ${st.lastPath}, spolu ${st.requests}×"
                )
                appendLine("Rozhrania: ${RadioServer.interfaces().joinToString().ifEmpty { "žiadne" }}")
                appendLine()
                appendLine("Úsporný režim: " + if (powerSave(s)) "ZAPNUTÝ – obmedzuje posielanie skladby" else "vypnutý")
                val pm = s.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                appendLine("Výnimka z úspory batérie: " + if (pm.isIgnoringBatteryOptimizations(s.packageName)) "áno" else "NIE")
                appendLine("Doze (nečinnosť): " + if (pm.isDeviceIdleMode) "áno" else "nie")
                append(KeepAliveService.diagnostics())
                append(NotifHub.diagnostics())
                appendLine()
                appendLine("Záloha (mobil → rádio, TCP 47800 / UDP):")
                append(s.link?.diagnostics() ?: "vypnutá (Nastavenia → Záloha)\n")
            }
        }

        /** Systém niekedy službu po aktualizácii nepripojí – požiadaj o opätovné pripojenie. */
        fun rebind(context: Context) {
            runCatching { requestRebind(ComponentName(context, AddonListenerService::class.java)) }
        }

        /** Úsporný režim batérie (Android obmedzuje sieť a prácu na pozadí). */
        fun powerSave(context: Context): Boolean =
            (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isPowerSaveMode

        fun hasAccess(context: Context): Boolean =
            androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

        fun accessIntent(): Intent = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
    }
}
