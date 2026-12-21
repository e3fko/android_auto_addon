# Polaris Addon (android_auto_addon)

Malá aplikácia do **mobilu**, ktorá cez **Wi-Fi** posiela skladbu zo **Spotify** a **upozornenia** do launchera
**[Polaris](https://github.com/e3fko/Polaris-launcher)** v rádiu auta. Rieši to, že ZLink / Android Auto prijímač
v rádiu nedáva launcheru názov skladby.

Do rádia posiela: názov skladby, interpreta, album, **obal albumu**, dĺžku a **aktuálnu minútu**, či hrá / je pauza.
Z rádia späť prijíma tlačidlá ◀◀ ▶/❚❚ ▶▶ (ovládajú Spotify v mobile).

Od 3.0 posiela aj **upozornenia z mobilu** (správy, e-maily…) – iba do spárovaného rádia a zašifrované.

## Inštalácia
1. APK: GitHub → **Releases** → `PolarisAddon-….apk` (alebo `./gradlew :app:assembleRelease`).
2. Nainštaluj do mobilu, otvor **Polaris Addon** → **Povoliť prístup** (prístup k upozorneniam – iba tak
   Android dovolí zistiť, čo hrá Spotify, a čítať upozornenia).
3. Odporúčané: **Úspora batérie** → pre Polaris Addon *Neoptimalizovať*.
4. V rádiu: Polaris (v2.16+) → Nastavenia (podrž hodiny) → Hudba → **Skladba z mobilu** (predvolene zapnuté).
5. Upozornenia: *3. Upozornenia* → **Spárovať rádio** → kód opíš v rádiu (zvonček → **Spárovať s mobilom**).
   **Vybrať aplikácie** = ktoré aplikácie smú posielať.

## Súkromie
Upozornenia dostane iba spárované rádio. Kľúč vznikne pri párovaní (ECDH overené 6-miestnym kódom) a po sieti neputuje,
odpovede sú šifrované (AES-256-GCM). Obsah sa nezapisuje do záznamu ani na disk mobilu. Skladba (`/now`, `/art`, `/cmd`)
funguje ďalej bez párovania.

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
| `GET /pair?p=<kľúč>&m=<HMAC>&name=` | `{"p","m","id","device"}`; 403 = zlý kód alebo sa práve nepáruje |
| `GET /notif?id=&e=<beh>&s=<posledné q>&n=<náhodné>&m=<HMAC>` | zašifrované `{"v":1,"e","head","next","more","off","items":[{"q","id","rev","pkg","app","icon","title","text","ts","tz","age","alert"}]}`; 401 = nespárované |
| `GET /nicon?id=&p=<balík>&n=&m=` | zašifrovaná ikona aplikácie (PNG 96×96) |
| `GET /ping` | `{"name":"PolarisAddon","ver":1,"device":"…","ips":["192.168.43.54",…]}` |

Rádio: posledná funkčná IP, inak sken /24 (32 súbežne, `/ping` s timeoutom 300 ms, každých 10 s);
potom `/now` každú 1 s (timeout 800 ms), `/art` pri zmene `artId`; 3 chyby po sebe = mobil stratený.
Strana rádia: `media/PhoneHttp.kt` v repozitári launchera.

`/notif` sa pýta každé 2 s. Zašifrované telo = 12 B IV + AES-256-GCM, overovacie dáta = cieľ požiadavky bez `&m=…`.
Rádio s iným `e` (reštart addonu) dostane všetko, čo je práve zobrazené, inak iba zmeny s `q` > `s`, najviac 20 naraz.
Strana rádia: `notif/PhoneNotifs.kt`.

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
├── NotifHub.kt / NotifBuffer.kt / NotifUi.kt / PairCrypto.kt – upozornenia pre spárované rádio
├── LinkClient.kt            – záloha: hľadanie rádia + TCP spojenie
├── AddonState.kt / AddonPrefs.kt / Protocol.kt
app/src/debug/…/DemoPlayerActivity.kt – skúšobný prehrávač na test v emulátore (iba debug)
```
