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
 * Spotify ([PlayerWatcher]) aj spojenie s rádiom ([LinkClient]). Samotné upozornenia nečíta.
 */
class AddonListenerService : NotificationListenerService() {

    private val main = Handler(Looper.getMainLooper())
    private var watcher: PlayerWatcher? = null
    private var link: LinkClient? = null

    override fun onListenerConnected() {
        AddonState.setListener(true)
        AddonState.log("Služba spustená")
        val prefs = AddonPrefs(this)
        val l = LinkClient(this, prefs) { c -> main.post { watcher?.command(c) } }
        val w = PlayerWatcher(this, ComponentName(this, AddonListenerService::class.java), prefs) { np ->
            AddonState.setTrack(np)
            l.update(np)
        }
        link = l
        watcher = w
        instance = this
        l.start()
        w.start()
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
        if (instance === this) instance = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {}
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {}

    companion object {
        @Volatile private var instance: AddonListenerService? = null

        /** Nastavenia sa zmenili (aktivita) – nanovo vyber prehrávač a pripoj sa. */
        fun settingsChanged() {
            val s = instance ?: return
            s.main.post {
                s.watcher?.refresh()
                s.link?.reconnect()
            }
        }

        fun diagnostics(): String = instance?.link?.diagnostics() ?: "Služba nebeží (chýba prístup k upozorneniam?)\n"

        /** Systém niekedy službu po aktualizácii nepripojí – požiadaj o opätovné pripojenie. */
        fun rebind(context: Context) {
            runCatching { requestRebind(ComponentName(context, AddonListenerService::class.java)) }
        }

        fun hasAccess(context: Context): Boolean =
            androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

        fun accessIntent(): Intent = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
    }
}
