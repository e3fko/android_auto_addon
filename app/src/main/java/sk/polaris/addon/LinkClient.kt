package sk.polaris.addon

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Spojenie s rádiom (launcher Polaris) cez Wi-Fi.
 *
 * Hľadanie rádia (v tomto poradí): ručná IP z nastavení → maják z rádia (UDP 47802) → odpoveď na
 * `discover` (UDP broadcast 47801) → brána Wi-Fi siete (mobil pripojený na hotspot rádia, bezdrôtové
 * Android Auto) → 192.168.49.1 (Wi-Fi Direct). Pri Wi-Fi bez internetu Android posiela dáta mobilnými
 * dátami, preto sa socket viaže priamo na Wi-Fi sieť ([Network.bindSocket]).
 */
class LinkClient(
    context: Context,
    private val prefs: AddonPrefs,
    private val onCommand: (String) -> Unit,
) {
    private val ctx = context.applicationContext
    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifi = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    @Volatile private var running = false
    @Volatile private var current: NowPlaying? = null
    private val wake = Object()
    @Volatile private var socket: Socket? = null
    /** Fronta aktuálneho spojenia: riadky z rádia, TICK = zmena skladby, END = koniec. */
    @Volatile private var sessionQueue: LinkedBlockingQueue<String>? = null
    private var beaconSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** Wi-Fi siete (aj bez internetu) a ich vlastnosti. */
    private val wifiNets = ConcurrentHashMap<Network, LinkProperties>()
    /** Rádiá, ktoré sa ozvali majákom: adresa -> (port, čas). */
    private val beacons = ConcurrentHashMap<String, Pair<Int, Long>>()
    private var lastGood: String? = null

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
            wifiNets[network] = lp
        }

        override fun onLost(network: Network) {
            wifiNets.remove(network)
        }
    }

    fun start() {
        if (running) return
        running = true
        runCatching {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(req, netCallback)
        }.onFailure { AddonState.log("Sledovanie Wi-Fi: $it") }
        runCatching {
            multicastLock = wifi?.createMulticastLock("polaris-addon")?.apply { setReferenceCounted(false); acquire() }
        }
        Thread(::beaconLoop, "Polaris-beacon").apply { isDaemon = true }.start()
        Thread(::mainLoop, "Polaris-link").apply { isDaemon = true }.start()
    }

    fun stop() {
        running = false
        runCatching { cm.unregisterNetworkCallback(netCallback) }
        runCatching { socket?.close() }
        runCatching { beaconSocket?.close() }
        runCatching { multicastLock?.release() }
        releaseWifiLock()
        wakeUp()
        AddonState.setLink(LinkStatus(LinkPhase.OFF))
    }

    /** Nová skladba / stav – odošle sa hneď. */
    fun update(np: NowPlaying?) {
        current = np
        sessionQueue?.offer(TICK)
        wakeUp()
    }

    /** Zmena nastavení (zapnuté, IP) – preruší pokus o spojenie a začne nanovo. */
    fun reconnect() {
        runCatching { socket?.close() }
        wakeUp()
    }

    private fun wakeUp() = synchronized(wake) { wake.notifyAll() }

    private fun sleep(ms: Long) = synchronized(wake) { if (running) wake.wait(ms) }

    // ------------------------------------------------------------ hlavná slučka

    private fun mainLoop() {
        var round = 0
        while (running) {
            if (!prefs.enabled) {
                AddonState.setLink(LinkStatus(LinkPhase.OFF, detail = "Posielanie je vypnuté"))
                sleep(5000)
                continue
            }
            val cands = candidates(discover = true)
            AddonState.setLink(
                LinkStatus(LinkPhase.SEARCHING, detail = if (cands.isEmpty()) "Rádio sa zatiaľ neozvalo" else "Skúšam ${cands.joinToString()}")
            )
            if (round++ % 10 == 0) AddonState.log("Hľadám rádio: ${cands.joinToString().ifEmpty { "nič" }} · Wi-Fi sietí: ${wifiNets.size}")
            var connected = false
            for (host in cands) {
                if (!running || !prefs.enabled) break
                val s = connect(host) ?: continue
                connected = true
                lastGood = host
                session(s, host)
                break
            }
            if (!connected) sleep(3000) else sleep(500)
        }
    }

    /** Zoznam IP adries na vyskúšanie. */
    private fun candidates(discover: Boolean): List<String> {
        val out = LinkedHashSet<String>()
        prefs.manualHost.takeIf { it.isNotBlank() }?.let { out += it.substringBefore(':') }
        lastGood?.let { out += it }
        if (discover) discover()
        val now = SystemClock.elapsedRealtime()
        beacons.entries.filter { now - it.value.second < 15_000 }.sortedByDescending { it.value.second }.forEach { out += it.key }
        for (lp in wifiNets.values) {
            for (r in lp.routes) {
                val gw = r.gateway
                if (gw is Inet4Address && !gw.isAnyLocalAddress) out += gw.hostAddress!!
            }
        }
        // mobil je klient Wi-Fi Direct skupiny rádia
        if (hasP2p()) out += "192.168.49.1"
        return out.toList()
    }

    private fun hasP2p(): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().any { it.isUp && it.name.startsWith("p2p") && it.inetAddresses.hasMoreElements() }
    }.getOrDefault(false)

    /** TCP spojenie – najprv cez Wi-Fi siete (aj bez internetu), potom bez viazania (hotspot, Wi-Fi Direct). */
    private fun connect(host: String): Socket? {
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return null
        val nets: List<Network?> = wifiNets.keys.toList() + listOf(null)
        for (net in nets) {
            if (!running) return null
            val s = Socket()
            try {
                net?.bindSocket(s)
                s.connect(InetSocketAddress(addr, Protocol.TCP_PORT), 1500)
                return s
            } catch (_: Exception) {
                runCatching { s.close() }
            }
        }
        return null
    }

    private fun session(s: Socket, host: String) {
        socket = s
        val out = s.getOutputStream()
        val queue = LinkedBlockingQueue<String>()
        sessionQueue = queue
        var radioName = host
        fun send(j: JSONObject) {
            out.write((j.toString() + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
        }
        acquireWifiLock()
        try {
            s.soTimeout = 15_000
            s.tcpNoDelay = true
            send(
                JSONObject().put("t", "hello").put("v", Protocol.VERSION)
                    .put("device", deviceName()).put("app", "Polaris Addon")
            )
            // čítanie príkazov z rádia
            val reader = Thread({
                try {
                    val input = s.getInputStream()
                    while (running) {
                        val line = readLine(input) ?: break
                        queue.put(line)
                    }
                } catch (_: Exception) {
                }
                queue.put(END)
                wakeUp()
            }, "Polaris-read").apply { isDaemon = true }
            reader.start()

            AddonState.log("Pripojené k rádiu $host")
            AddonState.setLink(LinkStatus(LinkPhase.CONNECTED, host))
            var sentArt = ""
            var sentState = ""
            var lastSend = 0L
            var lastPing = SystemClock.elapsedRealtime()
            while (running && prefs.enabled && !s.isClosed) {
                // prichádzajúce správy
                while (true) {
                    val line = queue.poll() ?: break
                    if (line == TICK) continue
                    if (line == END) throw java.io.EOFException("rádio ukončilo spojenie")
                    val j = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    when (j.optString("t")) {
                        "cmd" -> j.optString("c").takeIf { it.isNotEmpty() }?.let(onCommand)
                        "hello" -> {
                            radioName = j.optString("name").ifBlank { host }
                            AddonState.setLink(LinkStatus(LinkPhase.CONNECTED, "$radioName · $host"))
                        }
                    }
                }
                val np = current
                val now = SystemClock.elapsedRealtime()
                // obrázok len keď sa zmení
                if (np != null && np.artJpeg != null && np.artId != sentArt) {
                    send(JSONObject().put("t", "art").put("id", np.artId).put("jpg", Base64.encodeToString(np.artJpeg, Base64.NO_WRAP)))
                    sentArt = np.artId
                }
                val st = stateJson(np, now)
                val key = st.toString().replace(Regex("\"pos\":\\d+,?"), "")
                if (key != sentState || now - lastSend >= 2000) {
                    send(st)
                    sentState = key
                    lastSend = now
                }
                // rádio odpovedá „pong“ – inak by čítanie po 15 s ticha skončilo
                if (now - lastPing >= 5000) {
                    send(JSONObject().put("t", "ping"))
                    lastPing = now
                }
                // čakaj na zmenu (update / príkaz) najviac 2 s
                val next = queue.poll(2000 - (SystemClock.elapsedRealtime() - lastSend).coerceIn(0, 2000), TimeUnit.MILLISECONDS)
                if (next != null && next != TICK) queue.put(next)
            }
        } catch (e: Exception) {
            if (running) AddonState.log("Spojenie s rádiom prerušené: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { s.close() }
            socket = null
            sessionQueue = null
            releaseWifiLock()
        }
    }

    private companion object {
        const val TICK = "\u0001"
        const val END = "\u0000"
    }

    private fun stateJson(np: NowPlaying?, now: Long): JSONObject {
        val j = JSONObject().put("t", "state")
        if (np == null) return j.put("title", "").put("playing", false)
        return j.put("pkg", np.pkg).put("app", np.app)
            .put("title", np.title).put("artist", np.artist).put("album", np.album)
            .put("dur", np.durationMs).put("pos", np.positionAt(now))
            .put("playing", np.playing).put("speed", np.speed.toDouble())
            .put("artId", np.artId)
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8")
            buf.write(b)
            if (buf.size() > 64 * 1024) throw IllegalStateException("príliš dlhá správa")
        }
    }

    // ------------------------------------------------------------ UDP

    /** Počúva majáky rádia (broadcast každé 2 s). */
    private fun beaconLoop() {
        while (running) {
            try {
                DatagramSocket(null).use { ds ->
                    ds.reuseAddress = true
                    ds.bind(InetSocketAddress(Protocol.BEACON_PORT))
                    beaconSocket = ds
                    val buf = ByteArray(1024)
                    while (running) {
                        val p = DatagramPacket(buf, buf.size)
                        ds.receive(p)
                        onBeacon(p)
                    }
                }
            } catch (e: Exception) {
                if (!running) break
                SystemClock.sleep(3000)
            }
        }
    }

    private fun onBeacon(p: DatagramPacket) {
        val j = runCatching { JSONObject(String(p.data, p.offset, p.length, Charsets.UTF_8)) }.getOrNull() ?: return
        if (j.optString("t") != "polaris") return
        val host = p.address?.hostAddress ?: return
        val isNew = !beacons.containsKey(host)
        beacons[host] = j.optInt("port", Protocol.TCP_PORT) to SystemClock.elapsedRealtime()
        if (isNew) {
            AddonState.log("Rádio sa ozvalo: ${j.optString("name")} ($host)")
            if (socket == null) wakeUp()
        }
    }

    /** Pošle `discover` na všetky broadcast adresy a chvíľu čaká na odpovede. */
    private fun discover() {
        val msg = JSONObject().put("t", "discover").put("v", Protocol.VERSION).toString().toByteArray(Charsets.UTF_8)
        val sockets = ArrayList<DatagramSocket>()
        try {
            // nenaviazaný socket – hotspot mobilu, Wi-Fi Direct, predvolená sieť
            sockets += DatagramSocket().apply { broadcast = true }
            for (net in wifiNets.keys) {
                runCatching { sockets += DatagramSocket().apply { broadcast = true; net.bindSocket(this) } }
            }
            val targets = LinkedHashSet<InetAddress>()
            runCatching {
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (ia in ni.interfaceAddresses) ia.broadcast?.let { targets += it }
                }
            }
            for (lp in wifiNets.values) {
                for (la in lp.linkAddresses) {
                    val a = la.address as? Inet4Address ?: continue
                    targets += subnetBroadcast(a, la.prefixLength)
                }
            }
            targets += InetAddress.getByName("255.255.255.255")
            for (s in sockets) for (t in targets) {
                runCatching { s.send(DatagramPacket(msg, msg.size, t, Protocol.DISCOVERY_PORT)) }
            }
            // odpovede
            val until = SystemClock.elapsedRealtime() + 700
            val buf = ByteArray(1024)
            for (s in sockets) {
                val left = until - SystemClock.elapsedRealtime()
                s.soTimeout = left.coerceAtLeast(50).toInt()
                try {
                    while (true) {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        onBeacon(p)
                        s.soTimeout = 50
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            AddonState.log("Hľadanie: $e")
        } finally {
            sockets.forEach { it.close() }
        }
    }

    private fun subnetBroadcast(a: Inet4Address, prefix: Int): InetAddress {
        val ip = a.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xff) }
        val mask = if (prefix <= 0) 0 else -1 shl (32 - prefix)
        val bc = ip or mask.inv()
        return InetAddress.getByAddress(byteArrayOf((bc ushr 24).toByte(), (bc ushr 16).toByte(), (bc ushr 8).toByte(), bc.toByte()))
    }

    // ------------------------------------------------------------ pomocné

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        runCatching {
            if (wifiLock == null) wifiLock = wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "polaris-addon")
                ?.apply { setReferenceCounted(false) }
            wifiLock?.acquire()
        }
    }

    private fun releaseWifiLock() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    private fun deviceName(): String {
        val m = Build.MODEL ?: "Mobil"
        val b = Build.MANUFACTURER ?: ""
        return if (m.startsWith(b, ignoreCase = true)) m else "$b $m".trim()
    }

    /** Text na kopírovanie – siete a kandidáti (pomôže, keď sa mobil s rádiom nespojí). */
    fun diagnostics(): String = buildString {
        appendLine("Wi-Fi siete (${wifiNets.size}):")
        for ((n, lp) in wifiNets) {
            appendLine("• $n ${lp.interfaceName} ${lp.linkAddresses.joinToString()} brány: ${lp.routes.mapNotNull { it.gateway?.hostAddress }.distinct().joinToString()}")
        }
        appendLine("Rozhrania:")
        runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                val a = ni.interfaceAddresses.filter { it.address is Inet4Address }
                if (a.isNotEmpty()) appendLine("• ${ni.name}: ${a.joinToString { "${it.address.hostAddress}/${it.networkPrefixLength}" }}")
            }
        }
        val now = SystemClock.elapsedRealtime()
        appendLine("Majáky rádia: ${beacons.entries.joinToString { "${it.key} pred ${(now - it.value.second) / 1000} s" }.ifEmpty { "žiadne" }}")
        appendLine("Kandidáti: ${candidates(discover = false).joinToString().ifEmpty { "žiadni" }}")
    }
}
