package sk.polaris.addon

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val Ok = Color(0xFF1DB954)
private val Dim = Color(0xFF9AA4B2)

/** Karta „Upozornenia“: hlavný prepínač, párovanie s rádiom, výber aplikácií. */
@Composable
fun NotifCard(prefs: AddonPrefs, access: Boolean, onPickApps: () -> Unit) {
    val pair by NotifHub.pair.collectAsState()
    var on by remember { mutableStateOf(prefs.notif) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("3. Upozornenia", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(
                when {
                    !access -> "Čaká na povolenie prístupu (krok 1)"
                    !on -> "Posielanie upozornení je vypnuté"
                    pair.radio == null -> "Rádio nie je spárované – nič sa neposiela"
                    else -> "Spárované: ${pair.radio} ✓"
                },
                color = if (access && on && pair.radio != null) Ok else Dim, fontSize = 15.sp,
            )
        }
        Switch(checked = on, onCheckedChange = {
            on = it
            prefs.notif = it
            AddonListenerService.settingsChanged()
        })
    }
    if (!on) return
    Spacer(Modifier.height(8.dp))
    val code = pair.code
    if (code != null) {
        var left by remember { mutableLongStateOf(0L) }
        LaunchedEffect(code) {
            while (true) {
                left = pair.codeUntil - SystemClock.elapsedRealtime()
                if (left <= 0) {
                    NotifHub.cancelPairing()
                    break
                }
                delay(500)
            }
        }
        Text("Opíš tento kód do rádia:", color = Color.White, fontSize = 15.sp)
        Text(code.chunked(3).joinToString(" "), color = Color.White, fontSize = 44.sp, fontWeight = FontWeight.Bold, letterSpacing = 4.sp)
        Text(
            "V rádiu: zvonček → „Spárovať s mobilom“ (alebo Nastavenia → Upozornenia z mobilu). " +
                "Kód platí ešte ${(left / 1000).coerceAtLeast(0)} s.",
            color = Dim, fontSize = 13.sp,
        )
        OutlinedButton(onClick = { NotifHub.cancelPairing() }) { Text("Zrušiť") }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (pair.radio == null) {
                Button(onClick = { NotifHub.startPairing() }, enabled = access) { Text("Spárovať rádio") }
            } else {
                OutlinedButton(onClick = { NotifHub.unpair() }) { Text("Zrušiť párovanie") }
            }
            OutlinedButton(onClick = onPickApps) { Text("Vybrať aplikácie") }
        }
    }
    Spacer(Modifier.height(6.dp))
    Text(
        "Upozornenia idú zašifrované iba do spárovaného rádia a nikam sa nezapisujú. Trvalé upozornenia, prehrávače " +
            "a sťahovanie sa neposielajú. Vymazanie v rádiu ich v mobile nechá.",
        color = Dim, fontSize = 13.sp,
    )
}

private class AppRow(val pkg: String, val label: String, val icon: ImageBitmap?)

/** Výber aplikácií, ktorých upozornenia idú do rádia (predvolene všetky). */
@Composable
fun NotifAppsScreen(prefs: AddonPrefs, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val apps by produceState<List<AppRow>?>(null) { value = withContext(Dispatchers.IO) { loadApps(context) } }
    var off by remember { mutableStateOf(prefs.notifOff) }
    fun change(v: Set<String>) {
        off = v
        prefs.notifOff = v
        AddonListenerService.settingsChanged()
    }
    Column(Modifier.fillMaxSize().background(Color(0xFF07090D)).safeDrawingPadding().padding(horizontal = 18.dp)) {
        Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Späť", tint = Color.White) }
            Text("Aplikácie pre rádio", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        val list = apps
        if (list == null) {
            Text("Načítavam…", color = Dim)
            return@Column
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { change(emptySet()) }) { Text("Všetky") }
            OutlinedButton(onClick = { change(list.map { it.pkg }.toSet()) }) { Text("Žiadne") }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(list, key = { it.pkg }) { a ->
                val on = a.pkg !in off
                Row(
                    Modifier.fillMaxWidth().clickable { change(if (on) off + a.pkg else off - a.pkg) }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (a.icon != null) Image(a.icon, null, Modifier.size(40.dp)) else Spacer(Modifier.size(40.dp))
                    Spacer(Modifier.width(14.dp))
                    Text(a.label, color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    Switch(checked = on, onCheckedChange = { v -> change(if (v) off - a.pkg else off + a.pkg) })
                }
            }
        }
    }
}

private fun loadApps(context: Context): List<AppRow> {
    val pm = context.packageManager
    return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .map { it.activityInfo.applicationInfo }
        .distinctBy { it.packageName }
        .filter { it.packageName != context.packageName }
        .map { i ->
            AppRow(
                i.packageName, pm.getApplicationLabel(i).toString(),
                runCatching { pm.getApplicationIcon(i).toBitmap(96, 96).asImageBitmap() }.getOrNull(),
            )
        }
        .sortedBy { it.label.lowercase() }
}
