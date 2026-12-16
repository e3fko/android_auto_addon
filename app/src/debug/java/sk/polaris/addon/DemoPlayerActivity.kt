package sk.polaris.addon

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import android.widget.TextView

/**
 * Iba debug: skúšobný prehrávač s MediaSession (emulátor nemá Spotify). Spustenie:
 * `adb shell am start -n sk.polaris.addon/.DemoPlayerActivity` (v doplnku vypni „Iba Spotify“).
 * Ďalšia/predchádzajúca prepína medzi dvomi skladbami, play/pauza mení stav.
 */
class DemoPlayerActivity : Activity() {
    private lateinit var session: MediaSession
    private var index = 0
    private var playing = true
    private var pos = 0L
    private var posAt = 0L
    private val songs = listOf(
        Triple("Skúšobná skladba", "Polaris Band", Color.rgb(29, 185, 84)),
        Triple("Druhá pieseň s dlhším názvom", "Interpret Dva", Color.rgb(230, 81, 0)),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "Demo prehrávač beží – stlač HOME"; textSize = 22f })
        session = MediaSession(this, "PolarisDemo")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { setPlaying(true) }
            override fun onPause() { setPlaying(false) }
            override fun onSkipToNext() { change(1) }
            override fun onSkipToPrevious() { change(-1) }
        })
        session.isActive = true
        posAt = SystemClock.elapsedRealtime()
        pos = 42_000
        publish()
    }

    private fun currentPos(): Long = if (playing) pos + (SystemClock.elapsedRealtime() - posAt) else pos

    private fun setPlaying(p: Boolean) {
        pos = currentPos(); posAt = SystemClock.elapsedRealtime(); playing = p
        publish()
    }

    private fun change(d: Int) {
        index = (index + d + songs.size) % songs.size
        pos = 0; posAt = SystemClock.elapsedRealtime()
        publish()
    }

    private fun art(color: Int, label: String): Bitmap {
        val b = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(color)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.WHITE; textSize = 120f; textAlign = Paint.Align.CENTER }
        c.drawText(label, 300f, 340f, p)
        return b
    }

    private fun publish() {
        val (t, a, col) = songs[index]
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, t)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, a)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "Demo album")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, 215_000)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art(col, "♪ ${index + 1}"))
                .build()
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, currentPos(), if (playing) 1f else 0f, SystemClock.elapsedRealtime())
                .build()
        )
    }

    /**
     * Test výpadku názvu (ako Spotify medzi skladbami):
     * `am start -n sk.polaris.addon/.DemoPlayerActivity --ei blank 5` → relácia bez metadát na 5 s.
     */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        val s = intent.getIntExtra("blank", 0)
        if (s <= 0) return
        session.setMetadata(null)
        window.decorView.postDelayed({ publish() }, s * 1000L)
    }

    override fun onDestroy() {
        session.release()
        super.onDestroy()
    }
}
