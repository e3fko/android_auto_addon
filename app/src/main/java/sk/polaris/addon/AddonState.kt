package sk.polaris.addon

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Čo práve hrá v mobile. */
data class NowPlaying(
    val pkg: String,
    val app: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    /** pozícia v čase [atElapsed] (SystemClock.elapsedRealtime) */
    val positionMs: Long,
    val atElapsed: Long,
    val playing: Boolean,
    val speed: Float,
    val artId: String,
    val artJpeg: ByteArray?,
) {
    fun positionAt(now: Long): Long {
        var p = positionMs
        if (playing) p += ((now - atElapsed) * speed).toLong()
        if (durationMs > 0) p = p.coerceAtMost(durationMs)
        return p.coerceAtLeast(0L)
    }
}

enum class LinkPhase { OFF, SEARCHING, CONNECTED }

data class LinkStatus(val phase: LinkPhase = LinkPhase.OFF, val radio: String = "", val detail: String = "")

/** HTTP server pre rádio ([RadioServer]). */
data class ServerStatus(
    val running: Boolean = false,
    val error: String? = null,
    /** IP, z ktorej sa rádio naposledy pýtalo, čas (HH:mm:ss) a cesta. */
    val lastIp: String = "",
    val lastTime: String = "",
    val lastPath: String = "",
    val requests: Long = 0,
)

/** Stav doplnku pre obrazovku (služba ho plní, aktivita ho len zobrazuje). */
object AddonState {
    private val _listener = MutableStateFlow(false)
    /** Služba upozornení je pripojená (prístup povolený). */
    val listener: StateFlow<Boolean> = _listener.asStateFlow()

    private val _link = MutableStateFlow(LinkStatus())
    val link: StateFlow<LinkStatus> = _link.asStateFlow()

    private val _server = MutableStateFlow(ServerStatus())
    val server: StateFlow<ServerStatus> = _server.asStateFlow()
    fun setServer(v: ServerStatus) { _server.value = v }

    private val _track = MutableStateFlow<NowPlaying?>(null)
    val track: StateFlow<NowPlaying?> = _track.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    fun setListener(v: Boolean) { _listener.value = v }
    fun setLink(v: LinkStatus) { _link.value = v }
    fun setTrack(v: NowPlaying?) { _track.value = v }

    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    fun log(msg: String) {
        android.util.Log.i("PolarisAddon", msg)
        val line = "${fmt.format(Date())} $msg"
        synchronized(this) { _log.value = (_log.value + line).takeLast(60) }
    }
}
