package sk.polaris.addon

import android.content.Context

/** Nastavenia doplnku. */
class AddonPrefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("polaris_addon", Context.MODE_PRIVATE)

    /** Posielať do rádia. */
    var enabled: Boolean
        get() = sp.getBoolean("enabled", true)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    /** Iba Spotify; vypnuté = ktorýkoľvek prehrávač (YouTube Music, Deezer…). */
    var spotifyOnly: Boolean
        get() = sp.getBoolean("spotifyOnly", true)
        set(v) = sp.edit().putBoolean("spotifyOnly", v).apply()

    /** Ručne zadaná IP adresa rádia (ak automatické hľadanie nefunguje), prázdne = automaticky. */
    var manualHost: String
        get() = sp.getString("host", "") ?: ""
        set(v) = sp.edit().putString("host", v.trim()).apply()

    /** Posielať upozornenia do spárovaného rádia. */
    var notif: Boolean
        get() = sp.getBoolean("notif", true)
        set(v) = sp.edit().putBoolean("notif", v).apply()

    /** Aplikácie (balíky), ktorých upozornenia sa neposielajú. */
    var notifOff: Set<String>
        get() = sp.getStringSet("notifOff", null)?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("notifOff", v).apply()

    /**
     * Záloha mobil → rádio (UDP hľadanie + TCP 47800), napr. keď je rádio na hotspote mobilu. Predvolene vypnutá
     * (od 1.3) – pri ZLinku nefunguje (Android Auto si sieť vyžiada samo) a iba zahlcuje záznam.
     */
    var fallback: Boolean
        get() = sp.getBoolean("fallback", false)
        set(v) = sp.edit().putBoolean("fallback", v).apply()
}
