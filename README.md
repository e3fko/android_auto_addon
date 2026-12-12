# Polaris Addon (android_auto_addon)

Malá aplikácia do **mobilu**, ktorá zisťuje, čo hrá na **Spotify**, a cez **Wi-Fi** to posiela do launchera
**[Polaris](https://github.com/e3fko/Polaris-launcher)** v rádiu auta. Rieši to, že ZLink / Android Auto prijímač
v rádiu nedáva launcheru názov skladby.

Do rádia posiela: názov skladby, interpreta, album, **obal albumu**, dĺžku a **aktuálnu minútu**, či hrá / je pauza.
Z rádia späť prijíma tlačidlá ◀◀ ▶/❚❚ ▶▶ (ovládajú Spotify v mobile).

## Inštalácia
1. APK: GitHub → **Actions** → posledný beh *Build APK* → artefakt `PolarisAddon-apk` (alebo `./gradlew :app:assembleRelease`).
2. Nainštaluj do mobilu, otvor **Polaris Addon** → **Povoliť prístup** (prístup k upozorneniam – iba tak
   Android dovolí zistiť, čo hrá Spotify; upozornenia sa nečítajú ani neposielajú).
3. Odporúčané: **Úspora batérie** → pre Polaris Addon *Neoptimalizovať*.
4. V rádiu: Polaris (v2.16+) → Nastavenia (podrž hodiny) → Hudba → **Skladba z mobilu** (predvolene zapnuté).

## Ako sa spoja (od 1.1)
Mobil a rádio musia byť v **jednej Wi-Fi sieti** – internet netreba.

**Hlavná cesta – rádio sa pýta mobilu (HTTP, port 47802).** Pri bezdrôtovom Android Auto / ZLinku (Wi-Fi
`AndroidAP_*`, „Pripojené cez Android Auto“) si sieť vyžiada aplikácia Android Auto cez `WifiNetworkSpecifier`;
ostatné aplikácie ju nevidia a ich odchádzajúce spojenia idú mobilnými dátami. Prijímať z wlan0 však vedia a odpoveď
odíde tou istou sieťou. Preto v mobile beží malý HTTP server (v službe – aj keď je aplikácia zatvorená) a launcher
Polaris ho nájde skenom svojej podsiete (napr. 192.168.43.2–254), potom sa pýta každú sekundu.

**Záloha – mobil sa pripája k rádiu (TCP 47800 / UDP)**: maják cez UDP broadcast, brána Wi-Fi siete,
Wi-Fi Direct 192.168.49.1, alebo ručná **IP adresa rádia** v aplikácii. Hodí sa pri hotspote mobilu.
Od verzie 1.3 je predvolene **vypnutá** (Nastavenia → Záloha (UDP / TCP)).

## Protokol
### HTTP (hlavná cesta, mobil počúva na TCP 47802, HTTP/1.0, `Connection: close`)
| požiadavka | odpoveď |
|---|---|
| `GET /now` | `{"v":1,"title","artist","album","pkg","app","playing","pos","dur","speed","ts","artId"}` – `pos` v ms k času `ts` (epoch ms) |
| `GET /art` | JPEG 200×200 aktuálneho obalu (`image/jpeg`), 404 ak nie je |
| `GET /cmd?c=play_pause\|play\|pause\|next\|prev` | `ok` |
| `GET /ping` | `{"name":"PolarisAddon","ver":1,"device":"…","ips":["192.168.43.54",…]}` |

Rádio: posledná funkčná IP, inak sken /24 (32 súbežne, `/ping` s timeoutom 300 ms, každých 10 s);
potom `/now` každú 1 s (timeout 800 ms), `/art` pri zmene `artId`; 3 chyby po sebe = mobil stratený.
Strana rádia: `media/PhoneHttp.kt` v repozitári launchera.

### TCP/UDP (záloha, verzia 1)
| | |
|---|---|
| TCP 47800 (rádio) | riadky JSON v UTF-8 ukončené `\n` |
| mobil → rádio | `hello` {device, app}, `state` {pkg, app, title, artist, album, dur, pos, playing, speed, artId}, `art` {id, jpg = base64 JPEG ≤ 320 px}, `ping` |
| rádio → mobil | `hello` {name}, `cmd` {c = play / pause / toggle / next / prev}, `pong` |
| UDP 47801 (rádio) | `{"t":"discover"}` → odpoveď `{"t":"polaris","v":1,"port":47800,"name":…}` |
| UDP 47802 (mobil) | maják `{"t":"polaris",…}` z rádia každé 2 s na broadcast adresy |

`state` sa posiela pri každej zmene a aspoň každé 2 s, `ping` každých 5 s – spojenie sa zatvorí po 15 s ticha.
Ak rádio dostáva čerstvé odpovede cez HTTP, `state` z TCP ignoruje.
Strana rádia: `app/src/main/java/sk/altea/launcher/media/PhoneLink.kt` v repozitári launchera.

## Štruktúra
```
app/src/main/java/sk/polaris/addon/
├── MainActivity.kt          – obrazovka (prístup, stav spojenia, čo hrá, nastavenia, diagnostika)
├── AddonListenerService.kt  – NotificationListenerService, drží pri živote sledovanie aj spojenie
├── PlayerWatcher.kt         – MediaSession Spotify (alebo iného prehrávača) → NowPlaying, príkazy
├── RadioServer.kt           – HTTP server :47802 (/now, /art, /cmd, /ping) – hlavná cesta
├── LinkClient.kt            – záloha: hľadanie rádia + TCP spojenie
├── AddonState.kt / AddonPrefs.kt / Protocol.kt
app/src/debug/…/DemoPlayerActivity.kt – skúšobný prehrávač na test v emulátore (iba debug)
```
