package sk.polaris.addon

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * Sleduje relácie prehrávačov (MediaSession) – predvolene iba Spotify – a hlási [NowPlaying].
 * Beží na hlavnom vlákne; [onChange] sa volá pri každej zmene skladby / stavu.
 */
class PlayerWatcher(
    private val context: Context,
    private val component: ComponentName,
    private val prefs: AddonPrefs,
    private val onChange: (NowPlaying?) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var msm: MediaSessionManager? = null
    private var controller: MediaController? = null

    private var artSource: Bitmap? = null
    private var artJpeg: ByteArray? = null
    private var artId: String = ""
    private val labels = HashMap<String, String>()

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { select(it) }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = emit()
        override fun onMetadataChanged(metadata: MediaMetadata?) = emit()
        override fun onSessionDestroyed() = refresh()
    }

    fun start() {
        val m = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return
        try {
            m.addOnActiveSessionsChangedListener(sessionsListener, component, handler)
            msm = m
            select(m.getActiveSessions(component))
        } catch (e: SecurityException) {
            AddonState.log("Bez prístupu k reláciám: ${e.message}")
        }
    }

    fun stop() {
        runCatching { msm?.removeOnActiveSessionsChangedListener(sessionsListener) }
        msm = null
        controller?.unregisterCallback(callback)
        controller = null
        onChange(null)
    }

    /** Po zmene nastavenia „iba Spotify“. */
    fun refresh() {
        val m = msm ?: return
        runCatching { select(m.getActiveSessions(component)) }
    }

    private fun select(list: List<MediaController>?) {
        val all = list.orEmpty().filter { it.packageName != context.packageName || BuildConfigHelper.isDebug(context) }
        val candidates = if (prefs.spotifyOnly) all.filter { it.packageName == Protocol.SPOTIFY } else all
        val best = candidates.maxByOrNull { score(it) }
        val cur = controller
        if (best != null && cur != null && best.sessionToken == cur.sessionToken) {
            emit()
            return
        }
        cur?.unregisterCallback(callback)
        controller = best
        best?.registerCallback(callback, handler)
        AddonState.log(if (best == null) "Žiadny prehrávač" else "Prehrávač: ${label(best.packageName)}")
        emit()
    }

    private fun score(c: MediaController): Int {
        var s = 0
        val st = c.playbackState?.state
        if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING) s += 4
        if (!c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()) s += 2
        if (c.packageName == Protocol.SPOTIFY) s += 1
        return s
    }

    private fun emit() {
        val c = controller
        if (c == null) {
            onChange(null)
            return
        }
        val md = c.metadata
        val pb = c.playbackState
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: ""
        val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: ""
        val album = md?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        val bmp = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (bmp !== artSource) {
            artSource = bmp
            artJpeg = bmp?.let { runCatching { encode(it) }.getOrNull() }
            artId = artJpeg?.let { bytes -> CRC32().apply { update(bytes) }.value.toString(16) } ?: ""
        }

        val now = SystemClock.elapsedRealtime()
        val state = pb?.state
        val playing = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING
        var pos = pb?.position ?: 0L
        val speed = pb?.playbackSpeed?.takeIf { it > 0f } ?: 1f
        if (state == PlaybackState.STATE_PLAYING && pb != null && pb.lastPositionUpdateTime > 0) {
            pos += ((now - pb.lastPositionUpdateTime) * speed).toLong()
        }
        onChange(
            NowPlaying(
                pkg = c.packageName,
                app = label(c.packageName),
                title = title.trim(),
                artist = artist.trim(),
                album = album.trim(),
                durationMs = md?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L,
                positionMs = pos.coerceAtLeast(0L),
                atElapsed = now,
                playing = playing,
                speed = speed,
                artId = artId,
                artJpeg = artJpeg,
            )
        )
    }

    /** Príkaz z rádia. */
    fun command(c: String) {
        val tc = controller?.transportControls ?: return
        AddonState.log("Príkaz z rádia: $c")
        when (c) {
            "play" -> tc.play()
            "pause" -> tc.pause()
            "toggle" -> if (controller?.playbackState?.state == PlaybackState.STATE_PLAYING) tc.pause() else tc.play()
            "next" -> tc.skipToNext()
            "prev" -> tc.skipToPrevious()
        }
    }

    private fun label(pkg: String): String = labels.getOrPut(pkg) {
        runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull()?.takeIf { it.isNotBlank() && it != pkg } ?: if (pkg == Protocol.SPOTIFY) "Spotify" else pkg
    }

    /** Obal albumu zmenšený na 320 px, JPEG (~20–40 kB). */
    private fun encode(src: Bitmap): ByteArray {
        val max = 320
        val scale = minOf(1f, max.toFloat() / maxOf(src.width, src.height))
        val b = if (scale < 1f) {
            Bitmap.createScaledBitmap(src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true)
        } else src
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 82, out)
        return out.toByteArray()
    }
}

/** V debug zostave sa berie aj vlastný demo prehrávač (test v emulátore bez Spotify). */
object BuildConfigHelper {
    fun isDebug(context: Context): Boolean =
        (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
}
