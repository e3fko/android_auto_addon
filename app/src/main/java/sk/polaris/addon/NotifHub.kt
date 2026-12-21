package sk.polaris.addon

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.zip.CRC32

/** Stav párovania pre obrazovku. */
data class PairState(
    /** Názov spárovaného rádia, null = nespárované. */
    val radio: String? = null,
    /** Práve zobrazený kód a dokedy platí (elapsedRealtime). */
    val code: String? = null,
    val codeUntil: Long = 0,
)

/**
 * Upozornenia pre rádio (od 3.0): výber a príprava upozornení, párovanie a odpovede na `/pair`, `/notif`, `/nicon`.
 * Protokol je opísaný v [Protocol], šifrovanie v [PairCrypto].
 *
 * SÚKROMIE: obsah upozornení sa nikdy nezapisuje do logu, záznamu ani na disk a z mobilu odíde iba zašifrovaný
 * pre spárované rádio.
 */
object NotifHub {
    private const val CODE_VALID_MS = 3 * 60_000L
    private const val MAX_ATTEMPTS = 5
    private const val MAX_TEXT = 4000
    private const val ICON_PX = 96

    private lateinit var app: Context
    private lateinit var prefs: AddonPrefs
    private var ready = false
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "Polaris-notif").apply { isDaemon = true } }

    private class Pairing(val id: String, val key: ByteArray, val radio: String)
    @Volatile private var pairing: Pairing? = null
    private var attempts = 0

    private val _pair = MutableStateFlow(PairState())
    val pair: StateFlow<PairState> = _pair.asStateFlow()

    @Volatile private var buffer: NotifBuffer? = null

    /** Ikony aplikácií: balík → (id obsahu, PNG). */
    private val icons = object : LinkedHashMap<String, Pair<String, ByteArray>>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<String, ByteArray>>) = size > 60
    }

    private val pairFile get() = File(app.noBackupFilesDir, "radio_pair.json")
    private val revFile get() = File(app.noBackupFilesDir, "notif_revs.json")

    @Synchronized
    fun init(context: Context) {
        if (ready) return
        app = context.applicationContext
        prefs = AddonPrefs(app)
        runCatching {
            if (pairFile.exists()) {
                val j = JSONObject(pairFile.readText())
                pairing = Pairing(j.getString("id"), PairCrypto.unhex(j.getString("key")), j.getString("radio"))
                _pair.value = PairState(radio = pairing?.radio)
            }
        }.onFailure { AddonState.log("Párovanie sa nedá načítať: ${it.javaClass.simpleName}") }
        val revs = LinkedHashMap<String, String>()
        runCatching {
            if (revFile.exists()) JSONObject(revFile.readText()).let { j -> j.keys().forEach { revs[it] = j.getString(it) } }
        }
        buffer = NotifBuffer(PairCrypto.randomHex(6), revs, SystemClock::elapsedRealtime)
        ready = true
    }

    /** Upozornenia sa vôbec posielajú (hlavný prepínač aj prepínač upozornení). */
    private fun active() = prefs.enabled && prefs.notif

    // ---------------------------------------------------------------- príjem zo systému

    fun onPosted(service: NotificationListenerService, sbn: StatusBarNotification) {
        val silent = isSilent(service, sbn)
        run { add(sbn, silent) }
    }

    fun onRemoved(sbn: StatusBarNotification) = run { buffer?.remove(idOf(sbn)) }

    /** Zosúladí zásobník so skutočne zobrazenými (štart služby, zmena nastavení). */
    fun rescan(service: NotificationListenerService) {
        val list = runCatching { service.activeNotifications }.getOrNull()?.toList().orEmpty()
            .sortedBy { it.postTime }.map { it to isSilent(service, it) }
        run {
            val b = buffer ?: return@run
            val off = prefs.notifOff
            b.drop { !active() || it.pkg in off }
            val shown = list.map { idOf(it.first) }.toSet()
            b.activeIds().filter { it !in shown }.forEach(b::remove)
            list.forEach { (sbn, silent) -> add(sbn, silent) }
        }
    }

    private fun run(f: () -> Unit) = worker.execute {
        try {
            f()
        } catch (e: Throwable) {
            AddonState.log("Upozornenie sa nedá spracovať: ${e.javaClass.simpleName}") // bez textu výnimky (súkromie)
        }
    }

    private fun isSilent(service: NotificationListenerService, sbn: StatusBarNotification): Boolean = runCatching {
        val r = NotificationListenerService.Ranking()
        service.currentRanking.getRanking(sbn.key, r) && r.importance < NotificationManager.IMPORTANCE_DEFAULT
    }.getOrDefault(false)

    /** Stály identifikátor – kľúč upozornenia obsahuje značku od aplikácie (napr. číslo), preto ide iba jeho hash. */
    private fun idOf(sbn: StatusBarNotification) = PairCrypto.sha256Hex(sbn.key).take(24)

    private fun add(sbn: StatusBarNotification, silent: Boolean) {
        val b = buffer ?: return
        val n = sbn.notification ?: return
        val ex = n.extras ?: return
        val id = idOf(sbn)
        fun s(k: String) = ex.getCharSequence(k)?.toString()?.trim().orEmpty()

        var title = s(Notification.EXTRA_TITLE).ifEmpty { s(Notification.EXTRA_TITLE_BIG) }
        var text = s(Notification.EXTRA_BIG_TEXT).ifEmpty {
            ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n") { it.toString().trim() }.orEmpty()
        }.ifEmpty { s(Notification.EXTRA_TEXT) }
        var key = "$title\n$text"
        // tichá zmena už zobrazeného upozornenia (setOnlyAlertOnce) nemá znova vyskočiť
        var alert = !silent && !(n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0 && b.isKnown(id))

        // správy (WhatsApp, Messenger, SMS…): celý rozhovor z upozornenia, nový obsah = novšia posledná správa
        val chat = runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n) }.getOrNull()
        val last = chat?.messages?.lastOrNull()
        if (chat != null && last != null) {
            chat.conversationTitle?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { title = it }
            val group = chat.isGroupConversation || chat.messages.map { it.person?.name?.toString() }.distinct().size > 1
            text = chat.messages.takeLast(10).mapNotNull { m ->
                val t = m.text?.toString()?.trim().orEmpty().ifEmpty { return@mapNotNull null }
                val who = if (m.person == null) "Ja" else m.person?.name?.toString().orEmpty()
                if (group && who.isNotEmpty()) "$who: $t" else t
            }.joinToString("\n").ifEmpty { text }
            key = "$title\n${last.timestamp}\n${last.text}"
            alert = !silent && last.person != null // vlastná odpoveď z mobilu neupozorňuje
        }

        val info = NotifFilter.Info(
            pkg = sbn.packageName,
            ongoing = sbn.isOngoing,
            foregroundService = n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0,
            groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            media = ex.containsKey(Notification.EXTRA_MEDIA_SESSION) || n.category == Notification.CATEGORY_TRANSPORT ||
                ex.getString(Notification.EXTRA_TEMPLATE).orEmpty().contains("MediaStyle"),
            progress = ex.getInt(Notification.EXTRA_PROGRESS_MAX, 0) > 0 || ex.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE),
            title = title, text = text,
        )
        if (!active() || !NotifFilter.accept(info, app.packageName, prefs.notifOff)) {
            b.remove(id) // napr. zmenené na trvalé
            return
        }
        val (label, icon) = appOf(sbn)
        val out = OutNotif(
            id = id, pkg = sbn.packageName, app = label, iconId = icon,
            title = title.take(200), text = if (text.length > MAX_TEXT) text.take(MAX_TEXT) + "…" else text,
            ts = sbn.postTime, tz = TimeZone.getDefault().getOffset(sbn.postTime), alert = alert,
        )
        if (b.post(out, key)) saveRevs(b)
    }

    private fun saveRevs(b: NotifBuffer) {
        runCatching {
            val tmp = File(revFile.path + ".tmp")
            tmp.writeText(JSONObject(b.savedRevs()).toString())
            tmp.renameTo(revFile)
        }
    }

    // ---------------------------------------------------------------- názov a ikona aplikácie

    private fun appOf(sbn: StatusBarNotification): Pair<String, String> {
        val pm = app.packageManager
        // Android 11+ skrýva balíky, ktoré nemajú ikonu v menu – údaje o aplikácii potom nesie samo upozornenie
        @Suppress("DEPRECATION")
        val info = runCatching { pm.getApplicationInfo(sbn.packageName, 0) }.getOrNull()
            ?: runCatching { sbn.notification.extras.getParcelable<ApplicationInfo>("android.appInfo") }.getOrNull()
        val label = info?.let { runCatching { pm.getApplicationLabel(it).toString() }.getOrNull() } ?: sbn.packageName
        synchronized(icons) { icons[sbn.packageName]?.let { return label to it.first } }
        val png = runCatching {
            val d = info?.let { pm.getApplicationIcon(it) } ?: sbn.notification.smallIcon?.loadDrawable(app)
            d?.let(::toPng)
        }.getOrNull() ?: return label to ""
        val id = "%08x".format(CRC32().apply { update(png) }.value)
        synchronized(icons) { icons[sbn.packageName] = id to png }
        return label to id
    }

    private fun toPng(d: Drawable): ByteArray {
        val b = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, ICON_PX, ICON_PX)
        d.draw(Canvas(b))
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    // ---------------------------------------------------------------- párovanie

    /** Ukáže nový kód; platí [CODE_VALID_MS] alebo [MAX_ATTEMPTS] zlých pokusov. */
    @Synchronized
    fun startPairing() {
        attempts = 0
        _pair.value = _pair.value.copy(code = PairCrypto.newCode(), codeUntil = SystemClock.elapsedRealtime() + CODE_VALID_MS)
    }

    @Synchronized
    fun cancelPairing() {
        _pair.value = _pair.value.copy(code = null)
    }

    @Synchronized
    fun unpair() {
        pairFile.delete()
        pairing = null
        _pair.value = PairState()
        AddonState.log("Párovanie s rádiom zrušené")
    }

    // ---------------------------------------------------------------- odpovede pre rádio

    class Reply(val code: Int, val type: String, val body: ByteArray)

    private fun text(code: Int, s: String) = Reply(code, "text/plain", s.toByteArray())

    /** Odpoveď na `/pair`, `/notif` a `/nicon`; null = cesta patrí niekomu inému. */
    fun handle(target: String): Reply? = when (target.substringBefore('?')) {
        "/pair" -> pairReply(target)
        "/notif" -> secured(target) { notifJson(it) }
        "/nicon" -> secured(target) { q -> synchronized(icons) { icons[q["p"]]?.second } }
        else -> null
    }

    private fun query(target: String): Map<String, String> = target.substringAfter('?', "").split('&')
        .associate { it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }

    @Synchronized
    private fun pairReply(target: String): Reply {
        val st = _pair.value
        val code = st.code
        if (code == null || SystemClock.elapsedRealtime() > st.codeUntil) {
            cancelPairing()
            return text(403, "closed")
        }
        val q = query(target)
        val radioPub = q["p"].orEmpty()
        if (!PairCrypto.sameText(PairCrypto.radioMac(code, radioPub), q["m"].orEmpty())) {
            if (++attempts >= MAX_ATTEMPTS) {
                cancelPairing()
                AddonState.log("Párovanie zrušené – priveľa zlých kódov")
            }
            return text(403, "code")
        }
        return try {
            val own = PairCrypto.newKeyPair()
            val pub = PairCrypto.publicHex(own)
            val p = Pairing(PairCrypto.randomHex(8), PairCrypto.sharedKey(own, radioPub, radioPub, pub), q["name"].orEmpty().take(60).ifEmpty { "Rádio" })
            pairFile.writeText(JSONObject().put("id", p.id).put("key", PairCrypto.hex(p.key)).put("radio", p.radio).toString())
            pairing = p
            _pair.value = PairState(radio = p.radio)
            AddonState.log("Rádio spárované")
            val j = JSONObject().put("p", pub).put("m", PairCrypto.phoneMac(code, radioPub, pub)).put("id", p.id)
                .put("device", android.os.Build.MODEL ?: "Mobil")
            Reply(200, "application/json; charset=utf-8", j.toString().toByteArray())
        } catch (e: Exception) {
            text(400, "bad key")
        }
    }

    /** Overí podpis požiadavky a odpoveď zašifruje; bez platného párovania 401 bez akýchkoľvek údajov. */
    private fun secured(signed: String, make: (Map<String, String>) -> ByteArray?): Reply {
        val p = pairing ?: return text(401, "pair")
        val target = PairCrypto.verifyTarget(p.key, signed) ?: return text(401, "pair")
        val q = query(target)
        if (q["id"] != p.id) return text(401, "pair")
        val plain = make(q) ?: return text(410, "gone")
        return Reply(200, "application/octet-stream", PairCrypto.encrypt(p.key, target, plain))
    }

    private fun notifJson(q: Map<String, String>): ByteArray? {
        val b = buffer ?: return null
        val batch = b.since(q["e"].orEmpty(), q["s"]?.toLongOrNull() ?: 0)
        val now = SystemClock.elapsedRealtime()
        val off = !active()
        val items = JSONArray()
        if (!off) batch.items.forEach { e ->
            val n = e.n
            items.put(
                JSONObject().put("q", e.q).put("id", n.id).put("rev", e.rev).put("pkg", n.pkg).put("app", n.app)
                    .put("icon", n.iconId).put("title", n.title).put("text", n.text).put("ts", n.ts).put("tz", n.tz)
                    .put("age", now - e.at).put("alert", n.alert),
            )
        }
        return JSONObject().put("v", 1).put("e", b.epoch).put("head", batch.head).put("next", batch.next)
            .put("more", batch.more && !off).put("off", off).put("items", items).toString().toByteArray()
    }

    fun diagnostics(): String {
        val b = buffer
        return "Upozornenia: " + (if (prefs.notif) "zapnuté" else "vypnuté") +
            " · rádio " + (if (pairing != null) "spárované" else "NESPÁROVANÉ") +
            " · v zásobníku ${b?.activeIds()?.size ?: 0} · vypnutých aplikácií ${prefs.notifOff.size}\n"
    }
}
