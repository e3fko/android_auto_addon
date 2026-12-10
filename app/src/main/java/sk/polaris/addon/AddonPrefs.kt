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
}
