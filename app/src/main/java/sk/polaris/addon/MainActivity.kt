package sk.polaris.addon

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

private val Green = Color(0xFF1DB954)
private val Blue = Color(0xFF4FC3F7)
private val CardBg = Color(0xFF141A24)
private val Secondary = Color(0xFF9AA4B2)

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = AddonPrefs(this)
        NotifHub.init(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Green, onPrimary = Color.White, background = Color(0xFF07090D))) {
                var pickApps by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
                if (pickApps) NotifAppsScreen(prefs) { pickApps = false } else Screen(prefs) { pickApps = true }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // po povolení prístupu / aktualizácii sa služba niekedy nepripojí sama
        if (AddonListenerService.hasAccess(this) && !AddonState.listener.value) AddonListenerService.rebind(this)
        // 1.4: služba na popredí – z aktivity ju Android spustiť dovolí vždy (z pozadia iba s výnimkou z úspory batérie)
        if (AddonListenerService.hasAccess(this) && AddonPrefs(this).enabled) KeepAliveService.start(this)
        if (android.os.Build.VERSION.SDK_INT >= 33 && !askedNotif &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            askedNotif = true
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private var askedNotif = false

    @Composable
    private fun Screen(prefs: AddonPrefs, onPickApps: () -> Unit) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        var access by remember { mutableStateOf(AddonListenerService.hasAccess(this)) }
        var batteryOk by remember { mutableStateOf(batteryExempt()) }
        var powerSave by remember { mutableStateOf(AddonListenerService.powerSave(this)) }
        LaunchedEffect(Unit) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                access = AddonListenerService.hasAccess(this@MainActivity)
                batteryOk = batteryExempt()
                powerSave = AddonListenerService.powerSave(this@MainActivity)
            }
        }
        val link by AddonState.link.collectAsState()
        val server by AddonState.server.collectAsState()
        // čas poslednej požiadavky z rádia + zoznam rozhraní (obnovuje sa každé 2 s)
        var lastSeen by remember { mutableLongStateOf(0L) }
        LaunchedEffect(server.requests) { if (server.requests > 0) lastSeen = SystemClock.elapsedRealtime() }
        var ifaces by remember { mutableStateOf(RadioServer.interfaces()) }
        var tick by remember { mutableLongStateOf(0L) }
        LaunchedEffect(Unit) {
            while (true) {
                delay(2000)
                ifaces = RadioServer.interfaces()
                powerSave = AddonListenerService.powerSave(this@MainActivity)
                tick++
            }
        }
        val radioAsking = remember(tick, lastSeen) { lastSeen > 0 && SystemClock.elapsedRealtime() - lastSeen < 5000 }
        val track by AddonState.track.collectAsState()
        val log by AddonState.log.collectAsState()
        var enabled by remember { mutableStateOf(prefs.enabled) }
        var spotifyOnly by remember { mutableStateOf(prefs.spotifyOnly) }
        var host by remember { mutableStateOf(prefs.manualHost) }
        var fallback by remember { mutableStateOf(prefs.fallback) }

        Column(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF07090D))
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(
                    painter = androidx.compose.ui.res.painterResource(R.drawable.ic_launcher), contentDescription = null,
                    modifier = Modifier.size(52.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("Polaris Addon", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text("Skladba zo Spotify a upozornenia v rádiu Polaris", fontSize = 14.sp, color = Secondary)
                }
            }

            if (powerSave) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color(0xFF4A3200)).padding(16.dp),
                ) {
                    Text("⚠ Úsporný režim obmedzuje posielanie skladby", color = Color(0xFFFFC107), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Android v úspornom režime brzdí sieť a prácu na pozadí – rádio môže dostávať skladbu s výpadkami. " +
                            "Vypni úsporný režim batérie (rýchle nastavenia / Nastavenia → Batéria).",
                        color = Color.White, fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = {
                        runCatching { startActivity(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)) }
                    }) { Text("Nastavenia batérie") }
                }
            }

            // 1.4: bez výnimky Android pri zhasnutom mobile odstrihne addonu sieť → rádio skladbu stratí až na minútu
            if (access && !batteryOk) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color(0xFF4A3200)).padding(16.dp),
                ) {
                    Text("⚠ Povoľ beh na pozadí", color = Color(0xFFFFC107), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Keď mobil zhasne, Android addonu občas vypne sieť a skladba v rádiu na pár sekúnd až minútu zmizne. " +
                            "Ťukni a potvrď „Povoliť“ (neoptimalizovať batériu).",
                        color = Color.White, fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = { openBatterySettings() }) { Text("Povoliť beh na pozadí") }
                }
            }

            // 1. prístup
            Card {
                Title("1. Prístup k upozorneniam")
                if (access) {
                    Text("Povolené ✓", color = Green, fontSize = 16.sp)
                } else {
                    Text(
                        "Aplikácia potrebuje „prístup k upozorneniam“ – iba tak Android dovolí zistiť, čo hrá Spotify, " +
                            "a poslať upozornenia do rádia. Upozornenia dostane iba rádio, ktoré sám spáruješ.",
                        color = Secondary, fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = { runCatching { startActivity(AddonListenerService.accessIntent()) } }) {
                        Text("Povoliť prístup")
                    }
                }
            }

            // 2. rádio
            Card {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Title("2. Rádio")
                        val (txt, col) = when {
                            !access -> "Čaká na povolenie prístupu" to Secondary
                            !enabled -> "Posielanie je vypnuté" to Secondary
                            radioAsking ->
                                "Rádio sa pýta (${server.lastIp})" to Green
                            server.running -> "Server beží na :${Protocol.HTTP_PORT} · čakám na rádio" to Blue
                            else -> ("Server nebeží" + (server.error?.let { ": $it" } ?: "")) to Secondary
                        }
                        Text(txt, color = col, fontSize = 16.sp)
                        if (server.lastIp.isNotEmpty()) {
                            Text(
                                "Rádio sa pýtalo z ${server.lastIp} (${server.lastTime}) · ${server.requests}×",
                                color = Secondary, fontSize = 12.sp,
                            )
                        }
                    }
                    Switch(checked = enabled, onCheckedChange = {
                        enabled = it
                        prefs.enabled = it
                        AddonListenerService.settingsChanged()
                    })
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "Rozhrania: " + ifaces.joinToString(" · ").ifEmpty { "žiadne" },
                    color = Secondary, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                )
                if (fallback) {
                    Spacer(Modifier.height(6.dp))
                    val (ltxt, lcol) = when (link.phase) {
                        LinkPhase.CONNECTED -> "Záloha: pripojené k ${link.radio}" to Green
                        LinkPhase.SEARCHING -> "Záloha (hotspot): hľadám rádio…" to Secondary
                        LinkPhase.OFF -> "Záloha: ${link.detail.ifBlank { "nebeží" }}" to Secondary
                    }
                    Text(ltxt, color = lcol, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "Rádio (launcher Polaris) si skladbu pýta samo, keď je mobil pripojený na jeho Wi-Fi " +
                        "(bezdrôtové Android Auto / ZLink) – aplikáciu netreba mať otvorenú. " +
                        "V rádiu: Nastavenia → Hudba → Skladba z mobilu.",
                    color = Secondary, fontSize = 13.sp,
                )
            }

            // 3. upozornenia
            Card { NotifCard(prefs, access, onPickApps) }

            // čo hrá
            Card {
                Title("Práve hrá")
                NowPlayingRow(track)
            }

            // nastavenia
            Card {
                Title("Nastavenia")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Iba Spotify", color = Color.White, fontSize = 16.sp)
                        Text("Vypnuté = aj iné prehrávače (YouTube Music…)", color = Secondary, fontSize = 13.sp)
                    }
                    Switch(checked = spotifyOnly, onCheckedChange = {
                        spotifyOnly = it
                        prefs.spotifyOnly = it
                        AddonListenerService.settingsChanged()
                    })
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Záloha (UDP / TCP)", color = Color.White, fontSize = 16.sp)
                        Text(
                            "Mobil sa sám pripája k rádiu – iba ak je rádio na hotspote mobilu. Pri ZLinku / Android Auto " +
                                "netreba (rádio sa pýta samo), preto predvolene vypnuté.",
                            color = Secondary, fontSize = 13.sp,
                        )
                    }
                    Switch(checked = fallback, onCheckedChange = {
                        fallback = it
                        prefs.fallback = it
                        AddonListenerService.settingsChanged()
                    })
                }
                if (fallback) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("IP adresa rádia – záloha (nepovinné)") },
                        supportingText = { Text("Nájdeš ju v rádiu: Polaris → Nastavenia → Hudba. Prázdne = hľadať automaticky.") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (host.trim() != prefs.manualHost) {
                        Button(onClick = {
                            prefs.manualHost = host
                            AddonListenerService.settingsChanged()
                            toast("Uložené")
                        }) { Text("Uložiť IP") }
                    }
                }
                Spacer(Modifier.height(10.dp))
                if (batteryOk) {
                    Text("Úspora batérie: aplikácia má výnimku ✓", color = Green, fontSize = 14.sp)
                } else {
                    Text(
                        "Odporúčané: vypni pre aplikáciu úsporu batérie, aby ju Android pri jazde neuspal.",
                        color = Secondary, fontSize = 13.sp,
                    )
                    OutlinedButton(onClick = { openBatterySettings() }) { Text("Úspora batérie") }
                }
            }

            // diagnostika
            Card {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Title("Diagnostika", Modifier.weight(1f))
                    OutlinedButton(onClick = {
                        val text = "Polaris Addon ${packageManager.getPackageInfo(packageName, 0).versionName}\n" +
                            AddonListenerService.diagnostics() + "\nZáznam:\n" + log.joinToString("\n")
                        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                            .setPrimaryClip(ClipData.newPlainText("Polaris Addon", text))
                        toast("Skopírované")
                    }) { Text("Kopírovať") }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    log.takeLast(12).joinToString("\n").ifEmpty { "(prázdne)" },
                    color = Secondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                )
            }
        }
    }

    @Composable
    private fun NowPlayingRow(t: NowPlaying?) {
        if (t == null || (t.title.isBlank() && !t.playing)) {
            Text("Nič nehrá", color = Secondary, fontSize = 15.sp)
            return
        }
        val art = remember(t.artId) { t.artJpeg?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(t) {
            while (true) {
                now = SystemClock.elapsedRealtime()
                delay(500)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(72.dp).clip(RoundedCornerShape(12.dp)).background(Color.White.copy(alpha = 0.06f)),
                contentAlignment = Alignment.Center,
            ) {
                if (art != null) Image(art, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                else Icon(Icons.Rounded.MusicNote, null, tint = Green)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(t.title.ifBlank { "—" }, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${t.artist} · ${t.app}", color = Secondary, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
                val pos = t.positionAt(now)
                if (t.durationMs > 0) {
                    Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.12f))) {
                        Box(Modifier.fillMaxWidth((pos.toFloat() / t.durationMs).coerceIn(0f, 1f)).fillMaxHeight().background(Green))
                    }
                }
                Text(
                    (if (t.playing) "▶ " else "⏸ ") + fmt(pos) + if (t.durationMs > 0) " / " + fmt(t.durationMs) else "",
                    color = Secondary, fontSize = 12.sp,
                )
            }
        }
    }

    @Composable
    private fun Card(content: @Composable () -> Unit) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(CardBg).padding(16.dp),
        ) { content() }
    }

    @Composable
    private fun Title(text: String, modifier: Modifier = Modifier) {
        Text(text, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = modifier.padding(bottom = 4.dp))
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun batteryExempt(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    private fun openBatterySettings() {
        // 1.4: priamy dialóg „Povoliť“ (REQUEST_IGNORE_BATTERY_OPTIMIZATIONS), záloha = zoznam aplikácií
        val intents = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        for (i in intents) if (runCatching { startActivity(i) }.isSuccess) return
    }
}
