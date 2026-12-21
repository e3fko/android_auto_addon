package sk.polaris.addon

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Malý HTTP server pre rádio (hlavná cesta od verzie 1.1).
 *
 * Pri bezdrôtovom Android Auto si sieť k rádiu (AndroidAP_*, „Pripojené cez Android Auto“) vyžiada Android Auto
 * cez `WifiNetworkSpecifier` – iné aplikácie ju nevidia a ich odchádzajúce spojenia idú mobilnými dátami.
 * Prijímanie z wlan0 však funguje a prijatý socket dostane značku siete, z ktorej prišiel, takže odpoveď
 * odíde späť cez wlan0. Preto sa pýta rádio a mobil iba odpovedá:
 *
 * - `GET /now`  → `{"v":1,"title","artist","album","pkg","app","playing","pos","dur","speed","ts","artId"}`
 * - `GET /art`  → JPEG 200×200 aktuálneho obalu (`image/jpeg`), 404 ak obal nie je
 * - `GET /cmd?c=play_pause|play|pause|next|prev` → `ok`
 * - `GET /ping` → `{"name":"PolarisAddon","ver":1,"device":"…","ips":["192.168.43.54",…]}`
 *
 * - `GET /pair`, `/notif`, `/nicon` → upozornenia iba pre spárované rádio, zašifrované ([NotifHub], opis v [Protocol])
 *
 * Beží v [AddonListenerService], teda aj keď je aplikácia zatvorená.
 */
class RadioServer(
    private val deviceName: String,
    /** Prepínač „posielať do rádia“ – vypnuté = /now hlási, že nič nehrá, príkazy sa ignorujú. */
    private val enabled: () -> Boolean,
    private val onCommand: (String) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var server: ServerSocket? = null
    @Volatile private var current: NowPlaying? = null
    private val pool = ThreadPoolExecutor(1, 6, 30, TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue()) { r ->
        Thread(r, "Polaris-http").apply { isDaemon = true }
    }.apply { rejectedExecutionHandler = ThreadPoolExecutor.DiscardPolicy() }

    /** Obal 200×200 pre [artCacheId]. */
    @Volatile private var artCache: ByteArray? = null
    @Volatile private var artCacheId: String = ""

    private var lastLogIp = ""
    private var lastLogAt = 0L
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    fun start() {
        if (running) return
        running = true
        Thread(::acceptLoop, "Polaris-http-accept").apply { isDaemon = true }.start()
        Thread(::summaryLoop, "Polaris-http-summary").apply { isDaemon = true }.start()
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        pool.shutdown()
        server = null
        AddonState.setServer(ServerStatus())
    }

    fun update(np: NowPlaying?) {
        current = np
    }

    private fun acceptLoop() {
        while (running) {
            try {
                ServerSocket().use { ss ->
                    ss.reuseAddress = true
                    ss.bind(InetSocketAddress(Protocol.HTTP_PORT)) // 0.0.0.0
                    server = ss
                    AddonState.setServer(AddonState.server.value.copy(running = true, error = null))
                    AddonState.log("Server beží na :${Protocol.HTTP_PORT}")
                    while (running) {
                        val s = ss.accept()
                        pool.execute { handle(s) }
                    }
                }
            } catch (e: Exception) {
                if (!running) break
                AddonState.log("Server: ${e.message ?: e.javaClass.simpleName}")
                AddonState.setServer(AddonState.server.value.copy(running = false, error = e.message ?: e.javaClass.simpleName))
                SystemClock.sleep(3000)
            }
        }
    }

    private fun handle(s: Socket) {
        try {
            s.use {
                s.soTimeout = 3000
                s.tcpNoDelay = true
                val line = readRequest(s.getInputStream()) ?: return
                val parts = line.split(' ')
                if (parts.size < 2) return respond(s.getOutputStream(), 400, "text/plain", "bad request".toByteArray())
                val method = parts[0]
                val target = parts[1]
                val path = target.substringBefore('?')
                val query = target.substringAfter('?', "")
                val ip = s.inetAddress?.hostAddress ?: "?"
                noteRequest(ip, path)
                val out = s.getOutputStream()
                if (method != "GET" && method != "HEAD") return respond(out, 405, "text/plain", "GET only".toByteArray())
                when (path) {
                    "/now" -> respond(out, 200, "application/json; charset=utf-8", nowJson().toString().toByteArray(Charsets.UTF_8))
                    "/art" -> {
                        val art = art()
                        if (art == null) respond(out, 404, "text/plain", "no art".toByteArray())
                        else respond(out, 200, "image/jpeg", art)
                    }
                    "/cmd" -> {
                        val c = param(query, "c")
                        val mapped = when (c) {
                            "play_pause", "toggle" -> "toggle"
                            "play", "pause", "next", "prev" -> c
                            else -> null
                        }
                        if (mapped == null || !enabled()) {
                            respond(out, 400, "text/plain", "unknown command".toByteArray())
                        } else {
                            onCommand(mapped)
                            respond(out, 200, "text/plain", "ok".toByteArray())
                        }
                    }
                    "/ping" -> respond(
                        out, 200, "application/json; charset=utf-8",
                        JSONObject().put("name", "PolarisAddon").put("ver", Protocol.HTTP_VERSION).put("device", deviceName)
                            .put("ips", org.json.JSONArray(ipv4()))
                            .toString().toByteArray(Charsets.UTF_8),
                    )
                    else -> NotifHub.handle(target)?.let { respond(out, it.code, it.type, it.body) } ?: respond(out, 404, "text/plain", "not found".toByteArray())
                }
            }
        } catch (_: Exception) {
            // rádio zavrelo spojenie / timeout – nič
        }
    }

    // ---- súhrn /now (od 1.3): rádio sa pýta každú sekundu, preto do záznamu iba raz za minútu + dlhé pauzy hneď
    private var nowCount = 0
    private var nowMaxGap = 0L
    private var prevMinuteCount = 0
    private var lastPingLogAt = 0L

    private fun noteRequest(ip: String, path: String) {
        KeepAliveService.radioSeen()
        val now = System.currentTimeMillis()
        val time = fmt.format(Date(now))
        val st = AddonState.server.value
        AddonState.setServer(st.copy(lastIp = ip, lastTime = time, lastPath = path, requests = st.requests + 1))
        synchronized(this) {
            if (ip != lastLogIp) AddonState.log("Rádio sa pýta z $ip ($time) $path")
            lastLogIp = ip
            lastLogAt = now
            when (path) {
                "/now" -> {
                    if (lastNowAt > 0) {
                        val gap = now - lastNowAt
                        if (gap > nowMaxGap) nowMaxGap = gap
                        if (gap > PAUSE_LOG_MS) {
                            AddonState.log("Pauza ${secs(gap)} (${fmt.format(Date(lastNowAt))}–$time)")
                        }
                    }
                    lastNowAt = now
                    nowCount++
                }
                "/ping" -> if (now - lastPingLogAt > 15_000) {
                    lastPingLogAt = now
                    AddonState.log("Rádio hľadá mobil (/ping z $ip)")
                }
                "/cmd", "/art", "/pair" -> AddonState.log("Rádio: $path z $ip")
            }
        }
    }

    /** Každú minútu: „Rádio: 58× /now za poslednú minútu, najdlhšia pauza 3 s“. */
    private fun summaryLoop() {
        while (running) {
            SystemClock.sleep(60_000)
            if (!running) break
            synchronized(this) {
                val now = System.currentTimeMillis()
                // aj prebiehajúca pauza (od poslednej /now do teraz) sa počíta
                val open = if (lastNowAt > 0) now - lastNowAt else 0L
                val maxGap = maxOf(nowMaxGap, if (nowCount > 0 || prevMinuteCount > 0) minOf(open, 60_000L) else 0L)
                if (nowCount > 0 || prevMinuteCount > 0) {
                    AddonState.log("Rádio: $nowCount× /now za poslednú minútu, najdlhšia pauza ${secs(maxGap)}")
                }
                prevMinuteCount = nowCount
                nowCount = 0
                nowMaxGap = 0
            }
        }
    }

    private fun secs(ms: Long): String {
        val s = ms / 1000.0
        return if (s >= 10 || ms % 1000 < 50) "${Math.round(s)} s" else String.format(Locale.ROOT, "%.1f s", s)
    }

    private fun nowJson(): JSONObject {
        val np = current?.takeIf { enabled() }
        val j = JSONObject().put("v", Protocol.HTTP_VERSION).put("ts", System.currentTimeMillis())
        if (np == null) {
            return j.put("title", "").put("artist", "").put("album", "").put("pkg", "").put("app", "")
                .put("playing", false).put("pos", 0).put("dur", 0).put("artId", "")
        }
        return j.put("title", np.title).put("artist", np.artist).put("album", np.album)
            .put("pkg", np.pkg).put("app", np.app).put("playing", np.playing)
            .put("pos", np.positionAt(SystemClock.elapsedRealtime())).put("dur", np.durationMs)
            .put("speed", np.speed.toDouble())
            .put("artId", if (np.artJpeg != null) np.artId else "")
    }

    /** Obal zmenšený a orezaný na 200×200 (JPEG), v pamäti pre aktuálne artId. */
    private fun art(): ByteArray? {
        val np = current?.takeIf { enabled() } ?: return null
        val src = np.artJpeg ?: return null
        if (artCacheId == np.artId) artCache?.let { return it }
        val bytes = runCatching {
            val b = BitmapFactory.decodeByteArray(src, 0, src.size) ?: return null
            val side = minOf(b.width, b.height)
            val sq = Bitmap.createBitmap(b, (b.width - side) / 2, (b.height - side) / 2, side, side)
            val scaled = Bitmap.createScaledBitmap(sq, 200, 200, true)
            ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        }.getOrNull() ?: return null
        artCache = bytes
        artCacheId = np.artId
        return bytes
    }

    private fun param(query: String, name: String): String? =
        query.split('&').map { it.substringBefore('=') to it.substringAfter('=', "") }
            .firstOrNull { it.first == name }?.second?.let { java.net.URLDecoder.decode(it, "UTF-8") }

    /** Prvý riadok požiadavky; zvyšok hlavičiek prečíta a zahodí (max 8 kB). */
    private fun readRequest(input: InputStream): String? {
        val buf = ByteArrayOutputStream(256)
        var first: String? = null
        var total = 0
        while (true) {
            val b = input.read()
            if (b < 0 || ++total > 8192) return first
            if (b != '\n'.code) {
                buf.write(b)
                continue
            }
            val l = buf.toString("ISO-8859-1").trimEnd('\r')
            buf.reset()
            if (first == null) first = l
            else if (l.isEmpty()) return first // prázdny riadok = koniec hlavičiek
        }
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val reason = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; else -> "Error" }
        val head = "HTTP/1.0 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    /** IPv4 adresy mobilu (bez loopback) – rádio ich skúsi pri ďalšom hľadaní. */
    private fun ipv4(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress } }
    }.getOrElse { emptyList() }

    companion object {
        /** Pauza medzi dvoma /now dlhšia ako toto sa zapíše hneď. */
        const val PAUSE_LOG_MS = 5000L

        /** Čas poslednej /now – v companion, aby pauza prežila reštart služby (nový RadioServer). */
        @Volatile private var lastNowAt = 0L

        /** IPv4 rozhrania mobilu („wlan0 192.168.43.54/24“). */
        fun interfaces(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { ni ->
                    ni.interfaceAddresses.filter { it.address is Inet4Address }
                        .map { "${ni.name} ${it.address.hostAddress}/${it.networkPrefixLength}" }
                }
        }.getOrElse { listOf("chyba: ${it.message}") }
    }
}
