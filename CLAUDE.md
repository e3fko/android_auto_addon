# Android Addon (repo android_auto_addon, predtým Polaris Addon) – kontext pre Claude Code

Aplikácia do **mobilu** (nie do rádia): číta, čo hrá na Spotify (MediaSession), a posiela to cez Wi-Fi launcheru
**Polaris** v rádiu Seat Altea. Launcher je samostatný projekt vo vedľajšom priečinku `Polarislauncher`
(GitHub `e3fko/Polaris-launcher`, predtým altealauncher, balík `sk.altea.launcher`, má vlastný CLAUDE.md – prečítaj aj ten).
Vznikla 2026-12-10 (addon 1.0 + launcher v2.15), lebo ZLink (bezdrôtové Android Auto v rádiu) launcheru názov
skladby nedáva ani v MediaSession, ani v upozorneniach.
Majiteľ komunikuje po **slovensky** – odpovedaj po slovensky, UI texty sú po slovensky. Chce kompletné, otestované riešenia.

> **Premenovanie (2026-12-22):** aplikácia sa volá **Android Addon**, verzia **2.0** (versionCode 7) – je NOVŠIA ako
> „Polaris Addon 3.0“ (versionCode 6), číslovanie sa na želanie majiteľa začalo znova; versionCode iba zvyšovať.
> Balík `sk.polaris.addon`, log `PolarisAddon`, `"name":"PolarisAddon"` v `/ping`, `"t":"polaris"` a `polaris-notif|`
> ostávajú – inak by sa rozbila aktualizácia a spojenie s launchermi Polaris a Horizon.

## Technológie / build
- Kotlin 2.0.21, Compose (BOM 2024.10.01), Material 3, AGP 8.7.3, Gradle 8.9, JDK 17 – rovnako ako launcher.
- `minSdk 26`, `targetSdk 35`, balík `sk.polaris.addon`, žiadne knižnice navyše (org.json, java.net).
- Lokálne: `JAVA_HOME=~/.jdks/jdk-17.*` + `./gradlew :app:assembleDebug`; `local.properties` (negitovaný) so `sdk.dir`.
- GitHub: **`e3fko/android_auto_addon`** (verejný, vytvorený 2026-12-11 cez API – `gh` CLI je v
  `%LOCALAPPDATA%\Programs\gh\bin`; vydania = tag `v…` + GitHub Release s APK z CI). Po každej zmene commitni a pushni na `main`
  (rovnako launcher), inak to majiteľ nemá kde stiahnuť.
- CI: `.github/workflows/build.yml` → `:app:assembleRelease`, testy + artefakt `PolarisAddon-<verzia>.apk`.
  Prvý beh na GitHube (2026-12-11) prešiel. Stav behov: `curl -s https://api.github.com/repos/e3fko/android_auto_addon/actions/runs?per_page=1`.

- **Podpis (od 3.0):** stály kľúč, SHA-256 certifikátu `823f4fd9…f19e1484` = `~/.android/debug.keystore` na PC `matej`.
  CI ho berie zo Secrets (`POLARIS_KEYSTORE_BASE64`, `POLARIS_KEYSTORE_PASSWORD`, `POLARIS_KEY_ALIAS`,
  `POLARIS_KEY_PASSWORD`; rovnaké v oboch repozitároch), `build.gradle.kts` číta premenné prostredia a workflow odtlačok
  kontroluje. Keystore ani heslá **nikdy** do repozitára. Do v2.19 / addonu 1.4 mal každý beh CI náhodný kľúč – APK
  stiahnuté vtedy z Actions sa aktualizovať nedá (treba odinštalovať = strata dát, najprv sa spýtať majiteľa!).
- Unit testy: `./gradlew :app:testDebugUnitTest` (`NotifBufferTest`, `PairCryptoTest`)

## Ako to funguje
- `AddonListenerService` (NotificationListenerService) – systém ju drží pri živote, takže v nej beží všetko:
  `PlayerWatcher` (MediaSessionManager.getActiveSessions s komponentom služby; predvolene iba `com.spotify.music`,
  Prefs `spotifyOnly`; skóre hrá +4 / má názov +2 / Spotify +1), `RadioServer` a `LinkClient`. Upozornenia odovzdáva do `NotifHub` (od 3.0).
- **`RadioServer` (hlavná cesta od 1.1, 2026-12-11):** HTTP server `ServerSocket` 0.0.0.0:47802 (TCP; UDP maják
  na rovnakom čísle portu nevadí), vlákno na accept + malý pool. `/now` JSON, `/art` JPEG 200×200 (orez + cache
  podľa artId), `/cmd?c=play_pause|play|pause|next|prev` → `PlayerWatcher.command` na hlavnom vlákne,
  `/ping` (od 1.2 aj `"ips"` – IPv4 mobilu, rádio ich skúša pri ďalšom hľadaní).
- 1.2: `<queries>` (Spotify, MediaBrowserService, MEDIA_BUTTON) – bez toho Android 11+ nedal názov prehrávača a
  posielalo sa „com.spotify.music“; `label()` má zálohu „Spotify“.
  Dôvod: sieť ZLinku (AndroidAP_*) si vyžiada Android Auto cez `WifiNetworkSpecifier` – iné appky ju nevidia
  (ConnectivityManager 0 sietí) a odchádzajúce spojenia idú mobilnými dátami; prijaté spojenie z wlan0 však
  odpovedá cez wlan0. Rešpektuje prepínač `enabled`. Stav `AddonState.server` (posledná IP rádia, čas, počet),
  do záznamu iba pri novej IP alebo po 15 s pauze (rádio sa pýta každú sekundu).
- `PlayerWatcher` → `NowPlaying` (pozícia v čase `atElapsed`, obal JPEG ≤ 320 px, `artId` = CRC32).
- `LinkClient` (**záloha**, napr. hotspot mobilu; vlákna, blokujúce sokety):
  - kandidáti: ručná IP (Prefs `host`) → posledná úspešná → majáky z rádia (UDP 47802, posledných 15 s) →
    odpovede na `discover` (broadcast UDP 47801 cez nenaviazaný socket aj cez každú Wi-Fi `Network`) →
    brány Wi-Fi sietí → 192.168.49.1 ak existuje rozhranie `p2p*`;
  - Wi-Fi siete sleduje `registerNetworkCallback` (TRANSPORT_WIFI, odstránené INTERNET/NOT_RESTRICTED/TRUSTED/NOT_VPN),
    TCP sa skúša najprv `network.bindSocket()` pre každú Wi-Fi, potom nenaviazane (hotspot / Wi-Fi Direct);
  - po spojení: `hello`, potom `art` pri zmene, `state` pri zmene a aspoň každé 2 s, `ping` každých 5 s;
    čítanie s timeoutom 15 s; príkazy `cmd` → `PlayerWatcher.command` na hlavnom vlákne;
  - počas spojenia WifiLock (HIGH_PERF), MulticastLock po celý čas.
- `AddonState` – StateFlow pre UI + záznam (posledných 60 riadkov, log tag `PolarisAddon`).
- Protokol je v `Protocol.kt` a v README; strana rádia je `media/PhoneLink.kt` v launcheri – **meniť obe naraz**
  (zvýšiť `VERSION`/`PROTOCOL`).

## Testovanie
- Emulátor `Altea_Tablet_1280x720` (API 30) – stačí jeden: nainštaluj launcher aj addon, potom
  `adb shell cmd notification allow_listener sk.polaris.addon/sk.polaris.addon.AddonListenerService`,
  v addone vypni „Iba Spotify“ (alebo zapíš `shared_prefs/polaris_addon.xml` cez `run-as`),
  `adb shell am start -n sk.polaris.addon/.DemoPlayerActivity` (debug demo prehrávač, 2 skladby s obalom),
  launcheru vezmi prístup k upozorneniam (`cmd notification disallow_listener sk.altea.launcher/sk.altea.launcher.media.MediaListenerService`),
  inak zobrazí lokálnu demo reláciu namiesto „mobilu“ (po teste prístup vráť `allow_listener`).
  Launcher nájde addon skenom (10.0.2.x, „HTTP: mobil 10.0.2.16“ v logu) a karta hudby ukáže „… · mobil“,
  minútu a tlačidlá; podržanie karty = diagnostika. Ručne: `adb shell "echo -e 'GET /now HTTP/1.0\r\n\r\n' | nc 127.0.0.1 47802"`.
- Logy: `adb logcat -s PolarisAddon PolarisLink PolarisMedia`.

## Addon 1.3 (2026-12-12, s launcherom v2.18)
- `RadioServer`: `/now` sa nezapisuje jednotlivo – raz za minútu „Rádio: 58× /now za poslednú minútu, najdlhšia pauza 3 s“
  (vlákno `summaryLoop`), pauza > `PAUSE_LOG_MS` (5 s) hneď pri ďalšej `/now`: „Pauza 23 s (17:14:02–17:14:25)“
  (`lastNowAt` je v companion, prežije reštart služby). `/ping` max raz za 15 s, `/art` a `/cmd` vždy, nová IP rádia vždy.
- Záloha `LinkClient` (UDP/TCP) beží iba pri Prefs `fallback` (predvolene **vyp.**, prepínač v Nastaveniach;
  `AddonListenerService.syncFallback()` – nová inštancia pri zapnutí, ručná IP rádia sa ukáže iba so zálohou).
- Varovanie `PowerManager.isPowerSaveMode` na vrchu obrazovky („Úsporný režim obmedzuje posielanie skladby“) + v diagnostike.
- Overené v emulátore (súhrn, pauza, prepínač, varovanie). V emulátore úsporný režim odstrihol sieť launchera na pozadí.


## Addon 1.4 (2026-12-16, s launcherom v2.19) – výpadky skladby v aute
- Hlásenie z auta (po 1.3/v2.18): skladba občas zmizne na pár sekúnd až minútu.
- Príčina A (dlhé výpadky): mobil so zhasnutou obrazovkou prejde do Doze (aj počas jazdy – light doze) a aplikácii
  na pozadí systém odstrihne sieť (iba okná údržby). NotificationListener na to nestačí.
  → `KeepAliveService` (služba na popredí, `foregroundServiceType="connectedDevice"`, kanál `polaris_link` IMPORTANCE_MIN):
  beží, kým je `enabled` (`AddonListenerService.syncKeepAlive()`, aj z `MainActivity.onResume` – Android 12+ ju
  z pozadia spustí iba s výnimkou z úspory batérie). Kým sa rádio pýtalo za posledných 120 s (`RadioServer.noteRequest`
  → `KeepAliveService.radioSeen()`), drží WifiLock HIGH_PERF + PARTIAL_WAKE_LOCK (10 min limit, obnovuje sa).
  Oranžová karta „Povoliť beh na pozadí“ → `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. Diagnostika: výnimka, Doze, služba, zámky.
- Príčina B (krátke výpadky) rieši launcher v2.19: prázdny názov z /now zmaže kartu až po 15 s.
- Debug demo: `am start -n sk.polaris.addon/.DemoPlayerActivity --ei blank 6` = relácia bez metadát na 6 s (singleTask).
- Overené v emulátore: služba na popredí + zámky bežia, 6 s bez názvu → karta ostala, 22 s → zmizla po 15,9 s a vrátila sa.
  Doze sa v jednom emulátore NEDÁ overiť (lokálna premávka sa neodstrihne ani bez služby) – treba test v aute.

## Addon 3.0 (2026-12-21, s launcherom v3.0) – upozornenia do rádia
- `NotifHub` (singleton): výber a príprava upozornení, párovanie, odpovede na `/pair`, `/notif`, `/nicon`; `NotifBuffer` +
  `NotifFilter` = čistá logika; `NotifUi.kt` = karta „3. Upozornenia“ a výber aplikácií; `PairCrypto` je zhodný s launcherom.
- Neposiela: trvalé / služby na popredí, médiá, súhrny skupín, priebeh sťahovania, vlastné, prázdne, vypnuté aplikácie
  (Prefs `notifOff`). Hlavný prepínač Prefs `notif`; platí aj spoločný `enabled`.
- `id` = hash `sbn.key`; `rev` = hash obsahu + čas (pri MessagingStyle podľa poslednej správy). Verzie (iba hashe) sú
  v `noBackupFilesDir/notif_revs.json`, aby po reštarte mobilu rádio nebralo staré ako nové. Obsah je iba v pamäti.
- Zrušené v mobile ostáva v zásobníku 60 s, potom zmizne; nepripojené rádio teda dostane iba práve zobrazené.
- `alert=false`: tiché kanály, `setOnlyAlertOnce` pri zmene, vlastná odpoveď v rozhovore.
- **Obsah nikdy nelogovať.** Android 15+ môže jednorazové kódy pred aplikáciami skryť sám.
- Párovanie: kód platí 3 min alebo 5 pokusov, jedno rádio; `/now`, `/art`, `/cmd` fungujú ďalej bez párovania.
- Test: `adb shell cmd notification post -t 'Názov' tag 'Text'` (tag = to isté upozornenie).

## Kde pokračovať (stav 2026-12-11)
- Addon 1.1 + launcher v2.16: otočený smer (rádio sa pýta HTTP). Overené v emulátore (sken, /now, /art, ⏭ z rádia,
  strata mobilu po 3 chybách a opätovné nájdenie cez uloženú IP).
- **Ďalší krok: test v aute** – ak sa nespojí, vypýtaj si „Diagnostika → Kopírovať“ z addonu (server, posledná
  požiadavka rádia, rozhrania) a v rádiu podržanie karty hudby (IP rádia, IP mobilu, chyby).

## Overené / otvorené
- Overené v emulátore (2026-12-10): vyhľadanie majákom, spojenie drží (ping/pong), názov + obal + minúta,
  ďalšia/pauza z rádia, po zabití addonu launcher kartu vyprázdni.
- **Potvrdené v aute (2026-12-11, addon 1.0):** sieť ZLinku si vyžiada Android Auto cez `WifiNetworkSpecifier`,
  addon ju nevidí a jeho UDP/TCP ide mobilnými dátami; prijímanie z wlan0 funguje → preto HTTP server v 1.1.
- Nápady: Bluetooth (RFCOMM) ako záloha – na FYT rádiách býva BT mimo Androidu, preto zatiaľ iba Wi-Fi;
  automatické spustenie po pripojení k Wi-Fi rádia; ďalšie prehrávače (už ide vypnutím „Iba Spotify“).
