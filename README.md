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
4. V rádiu: Polaris (v2.15+) → Nastavenia (podrž hodiny) → Hudba → **Skladba z mobilu** (predvolene zapnuté).

## Ako sa spoja
Mobil a rádio musia byť v **jednej Wi-Fi sieti** – internet netreba:
- **bezdrôtové Android Auto / ZLink** – mobil je pripojený na Wi-Fi rádia, alebo
- **hotspot mobilu**, ku ktorému je pripojené rádio (napr. pri AA cez kábel).

Rádio hľadá automaticky (maják cez UDP broadcast, bránu Wi-Fi siete, Wi-Fi Direct 192.168.49.1). Ak to nejde,
zadaj v aplikácii **IP adresu rádia** – zobrazí ju Polaris v Nastaveniach → Hudba.
Pri Wi-Fi bez internetu Android posiela dáta mobilnými dátami – aplikácia preto viaže spojenie priamo na Wi-Fi.

## Protokol (verzia 1)
| | |
|---|---|
| TCP 47800 (rádio) | riadky JSON v UTF-8 ukončené `\n` |
| mobil → rádio | `hello` {device, app}, `state` {pkg, app, title, artist, album, dur, pos, playing, speed, artId}, `art` {id, jpg = base64 JPEG ≤ 320 px}, `ping` |
| rádio → mobil | `hello` {name}, `cmd` {c = play / pause / toggle / next / prev}, `pong` |
| UDP 47801 (rádio) | `{"t":"discover"}` → odpoveď `{"t":"polaris","v":1,"port":47800,"name":…}` |
| UDP 47802 (mobil) | maják `{"t":"polaris",…}` z rádia každé 2 s na broadcast adresy |

`state` sa posiela pri každej zmene a aspoň každé 2 s (`pos` je pozícia v čase odoslania, rádio ju dopočítava),
`ping` každých 5 s – rádio aj mobil zatvoria spojenie po 15 s ticha. Obrázok sa posiela iba pri zmene (`artId` = CRC32).
Strana rádia: `app/src/main/java/sk/altea/launcher/media/PhoneLink.kt` v repozitári launchera.

## Štruktúra
```
app/src/main/java/sk/polaris/addon/
├── MainActivity.kt          – obrazovka (prístup, stav spojenia, čo hrá, nastavenia, diagnostika)
├── AddonListenerService.kt  – NotificationListenerService, drží pri živote sledovanie aj spojenie
├── PlayerWatcher.kt         – MediaSession Spotify (alebo iného prehrávača) → NowPlaying, príkazy
├── LinkClient.kt            – hľadanie rádia + TCP spojenie
├── AddonState.kt / AddonPrefs.kt / Protocol.kt
app/src/debug/…/DemoPlayerActivity.kt – skúšobný prehrávač na test v emulátore (iba debug)
```
