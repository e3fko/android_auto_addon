package sk.polaris.addon

/** Upozornenie pripravené pre rádio. */
data class OutNotif(
    val id: String,
    val pkg: String,
    val app: String,
    val iconId: String,
    val title: String,
    val text: String,
    /** Čas zverejnenia (epoch ms) a posun časového pásma mobilu. */
    val ts: Long,
    val tz: Int,
    /** Má rádio upozorniť (okienko)? Tiché upozornenia a tiché zmeny iba do zoznamu. */
    val alert: Boolean,
)

/**
 * Zmeny upozornení pre prírastkovú synchronizáciu – čistá logika bez Androidu (testuje ju NotifBufferTest).
 *
 * - Obsah je iba v pamäti; na disk ide iba [revs] (hash kľúča → hash obsahu + čas), aby to isté upozornenie malo po
 *   reštarte mobilu rovnakú verziu a rádio ho nebralo ako nové.
 * - [epoch] = jeden beh služby, `q` = poradie zmeny. Rádio s iným [epoch] dostane všetko, čo je práve zobrazené.
 * - Zrušené v mobile ostáva v zásobníku ešte [KEEP_REMOVED_MS], aby rádio nezmeškalo ani krátko zobrazené.
 */
class NotifBuffer(
    val epoch: String,
    private val revs: LinkedHashMap<String, String> = LinkedHashMap(),
    /** Monotónny čas (elapsedRealtime). */
    private val clock: () -> Long,
) {
    class Entry(val q: Long, val rev: String, val n: OutNotif, val at: Long) {
        var removedAt: Long? = null
    }

    class Batch(val head: Long, val next: Long, val more: Boolean, val items: List<Entry>)

    private val entries = LinkedHashMap<String, Entry>() // poradie = q
    private var head = 0L

    /** @param contentKey čo určuje „nový obsah“ (text, pri správach aj čas poslednej správy). @return true = zmena */
    @Synchronized
    fun post(n: OutNotif, contentKey: String): Boolean {
        purge()
        val old = entries[n.id]
        val hash = PairCrypto.sha256Hex(contentKey).take(16)
        val known = revs[n.id]
        val rev = if (known != null && known.substringBefore('-') == hash) known else "$hash-${n.ts}"
        if (old != null && old.rev == rev) {
            old.removedAt = null // zrušené a hneď vrátené s tým istým obsahom
            return false
        }
        entries.remove(n.id)
        entries[n.id] = Entry(++head, rev, n, clock())
        revs.remove(n.id)
        revs[n.id] = rev
        while (revs.size > MAX_REVS) revs.remove(revs.keys.first())
        while (entries.size > MAX) entries.remove(entries.keys.first())
        return true
    }

    fun isKnown(id: String): Boolean = synchronized(this) { entries[id]?.let { it.removedAt == null } == true }

    @Synchronized
    fun remove(id: String) {
        entries[id]?.let { if (it.removedAt == null) it.removedAt = clock() }
        purge()
    }

    /** Vypnuté posielanie alebo aplikácia – obsah hneď preč. */
    @Synchronized
    fun drop(predicate: (OutNotif) -> Boolean) {
        entries.values.removeAll { predicate(it.n) }
    }

    @Synchronized
    fun activeIds(): Set<String> = entries.filterValues { it.removedAt == null }.keys.toSet()

    private fun purge() {
        val now = clock()
        val it = entries.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val gone = e.removedAt ?: continue
            // krátko po zrušení sa verzia ešte pamätá (aplikácie upozornenie často zrušia a hneď vrátia)
            if (now - gone > KEEP_REMOVED_MS) {
                it.remove()
                revs.remove(e.n.id)
            }
        }
    }

    @Synchronized
    fun since(radioEpoch: String, q: Long): Batch {
        purge()
        val all = if (radioEpoch != epoch) entries.values.filter { it.removedAt == null } else entries.values.filter { it.q > q }
        val items = all.take(BATCH)
        val more = all.size > items.size
        return Batch(head, if (more) items.last().q else head, more, items)
    }

    @Synchronized
    fun savedRevs(): Map<String, String> = LinkedHashMap(revs)

    companion object {
        const val MAX = 100
        const val BATCH = 20
        const val MAX_REVS = 500
        const val KEEP_REMOVED_MS = 60_000L
    }
}

/** Rozhodnutie, či upozornenie poslať – bez Androidu, aby sa dalo testovať. */
object NotifFilter {
    class Info(
        val pkg: String,
        val ongoing: Boolean = false,
        val foregroundService: Boolean = false,
        val groupSummary: Boolean = false,
        val media: Boolean = false,
        val progress: Boolean = false,
        val title: String = "",
        val text: String = "",
    )

    fun accept(i: Info, ownPkg: String, off: Set<String>): Boolean =
        !i.ongoing && !i.foregroundService && !i.groupSummary && !i.media && !i.progress &&
            i.pkg != ownPkg && i.pkg !in off && (i.title.isNotBlank() || i.text.isNotBlank())
}
