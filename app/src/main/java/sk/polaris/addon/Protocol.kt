package sk.polaris.addon

/**
 * Protokol s launcherom Polaris (sk.altea.launcher, súbor media/PhoneLink.kt) – pri zmene upraviť obe strany.
 *
 * - TCP [TCP_PORT] na rádiu: riadky JSON v UTF-8, každá správa končí `\n`.
 *   mobil → rádio: `{"t":"hello","v":1,"device":"Pixel 7","app":"Polaris Addon 1.0"}`
 *                  `{"t":"state","pkg","app","title","artist","album","dur","pos","playing","speed","artId"}`
 *                  `{"t":"art","id":"…","jpg":"<base64 JPEG>"}`, `{"t":"ping"}`
 *   rádio → mobil: `{"t":"hello","v":1,"name":"Polaris (…)"}`, `{"t":"cmd","c":"play|pause|toggle|next|prev"}`, `{"t":"pong"}`
 * - UDP: rádio počúva na [DISCOVERY_PORT] správu `{"t":"discover"}` a odpovedá `{"t":"polaris","v":1,"port":47800,"name":…}`;
 *   ten istý maják vysiela každé 2 s na broadcast adresy, port [BEACON_PORT] (tu ho počúvame).
 *   (TCP/UDP vyššie je od 1.1 iba záloha – napr. keď je rádio pripojené na hotspot mobilu.)
 * - HTTP (hlavná cesta od 1.1): mobil počúva na TCP [HTTP_PORT], rádio sa pýta – pozri [RadioServer]:
 *   `GET /now`, `GET /art`, `GET /cmd?c=play_pause|next|prev`, `GET /ping`.
 */
object Protocol {
    const val TCP_PORT = 47800
    const val DISCOVERY_PORT = 47801
    const val BEACON_PORT = 47802
    const val VERSION = 1
    /** HTTP server v mobile (TCP; s UDP majákom na tom istom čísle portu sa nebije). */
    const val HTTP_PORT = 47802
    const val HTTP_VERSION = 1
    const val SPOTIFY = "com.spotify.music"
}
