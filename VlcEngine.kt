package tv.imperum.app

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * Zweiter Player für Live TV: VLC (libVLC). Wird nur benutzt, wenn in den Einstellungen
 * „Player Live TV: VLC“ gewählt ist. Alle Aufrufe kommen auf dem Haupt-Thread.
 * (setup-android.sh nimmt stattdessen VlcStub.kt, falls libVLC beim Bauen nicht zu finden ist.)
 */
class VlcEngine(private val ctx: Context, private val emit: (String, Any?) -> Unit) {
    val available = true

    private var lib: LibVLC? = null
    private var libLevel = -1
    private var mp: MediaPlayer? = null
    private var layout: VLCVideoLayout? = null
    private var attached = false
    private val handler = Handler(Looper.getMainLooper())

    private var url = ""
    private var live = false
    private var cacheMs = 2500
    private var readySent = false
    private var buffering = false
    private var reconnects = 0
    private var playingSince = 0L
    // Standbild-Erkennung wie beim eingebauten Player: gezeigte Bilder zählen
    private var shownLast = -1
    private var shownSince = 0L
    /** Seit wann das Bild ohne Unterbrechung nachweislich weiterläuft (Pause, Laden, Standbild setzen zurück) */
    private var stableFrom = 0L
    /** Zählt echte Senderwechsel (open), nicht das eigene Neuöffnen nach Standbild/Abbruch */
    private var session = 0
    private var scale = "fit"
    /** Film ab dieser Stelle starten (Sekunden), z. B. nach dem Wechsel vom eingebauten Player */
    private var startAt = 0.0

    /** Während VLC spielt: WLAN nicht in den Stromsparmodus (sonst Aussetzer auf Fire TV/Boxen) */
    private val wifiLock: WifiManager.WifiLock? by lazy {
        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ImperumTV:vlc").apply { setReferenceCounted(false) }
        } catch (e: Throwable) { null }
    }

    /** Läuft (oder lädt) gerade etwas in VLC? */
    var active = false
        private set

    /** Fläche für das Bild (liegt wie das normale Bild hinter der Oberfläche) */
    fun view(root: FrameLayout): View {
        layout?.let { return it }
        val l = VLCVideoLayout(ctx)
        l.isFocusable = false
        l.visibility = View.GONE
        root.addView(l, 0, FrameLayout.LayoutParams(1, 1))
        layout = l
        return l
    }

    private fun player(): MediaPlayer {
        mp?.let { return it }
        // „Gleiche Lautstärke“ umgestellt: VLC übernimmt Filter nur beim Anlegen – also neu anlegen
        if (lib != null && libLevel != Level.mode) { try { lib?.release() } catch (e: Throwable) { }; lib = null }
        libLevel = Level.mode
        val options = arrayListOf(
            "--http-reconnect",
            "--network-caching=$cacheMs",
            "--audio-time-stretch",
            "--avcodec-skiploopfilter=1"
        )
        // VLC kann nicht messen wie der eingebaute Player: hier macht ein Kompressor Lautes leiser und hebt alles etwas an
        if (Level.on) options.addAll(listOf(
            "--audio-filter=compressor",
            "--compressor-rms-peak=0.0", "--compressor-attack=60.0", "--compressor-release=800.0", "--compressor-threshold=-30.0",
            "--compressor-ratio=" + (if (Level.mode == 2) "20.0" else "10.0"), "--compressor-knee=" + (if (Level.mode == 2) "2.0" else "6.0"),
            "--compressor-makeup-gain=" + (if (Level.mode == 2) "12.0" else "11.0")
        ))
        val l = lib ?: LibVLC(ctx, options).also { lib = it }
        val p = MediaPlayer(l)
        p.setEventListener { e -> onEvent(e) }
        mp = p
        return p
    }

    private fun setBuffering(b: Boolean) {
        if (b == buffering) return
        buffering = b
        emit("buffer", b)
    }

    private fun sendReady() {
        setBuffering(false)
        if (!readySent) {
            readySent = true
            emit("ready", null)
        }
    }

    private fun onEvent(e: MediaPlayer.Event) {
        when (e.type) {
            MediaPlayer.Event.Opening -> setBuffering(true)
            MediaPlayer.Event.Buffering -> if (e.buffering >= 100f) { if (readySent) setBuffering(false) } else setBuffering(true)
            MediaPlayer.Event.Playing -> { playingSince = System.currentTimeMillis(); sendReady() }
            MediaPlayer.Event.Vout -> if (e.voutCount > 0) sendReady()
            MediaPlayer.Event.EndReached -> {
                if (live && active) reconnect() else emit("end", null)
            }
            MediaPlayer.Event.EncounteredError -> {
                if (live && active && reconnects < 2 && readySent) reconnect()
                else emit("error", "VLC: Sender ließ sich nicht abspielen")
            }
            else -> {}
        }
    }

    /** Bild steht (kein Ersatzsender gefunden): denselben Sender neu öffnen – wie beim eingebauten Player nach 8 s */
    fun reopenFrozen() {
        if (!active || !live || url.isEmpty()) return
        emit("stall", "VLC: Bild stand still – Sender automatisch neu geöffnet")
        shownLast = -1
        shownSince = System.currentTimeMillis()
        stableFrom = shownSince
        setBuffering(true)
        val s = session; val u = url
        handler.post { if (active && s == session && u == url) play(u) }   // inzwischen anderer Sender/gestoppt: nichts tun
    }

    fun session(): Int = session
    fun isLive(): Boolean = active && live
    fun stableMs(): Long = if (stableFrom == 0L) 0L else System.currentTimeMillis() - stableFrom

    /** Live-Sender bricht ab (Server schließt die Verbindung): ohne Rückfrage neu verbinden */
    private fun reconnect() {
        // Lief der Sender eine Weile, zählt ein Abbruch wieder als erster
        if (System.currentTimeMillis() - playingSince > 60_000) reconnects = 0
        if (reconnects >= 3) { emit("error", "VLC: Verbindung zum Sender abgebrochen"); return }
        reconnects++
        emit("stall", "VLC: Verbindung abgebrochen – neu verbunden")
        setBuffering(true)
        val s = session; val u = url
        handler.postDelayed({ if (active && s == session && u == url) play(u) }, 800)
    }

    private fun play(u: String) {
        val p = player()
        val l = layout ?: return
        if (!attached) {
            p.attachViews(l, null, false, false)
            attached = true
        }
        val m = Media(lib ?: return, Uri.parse(u))
        m.setHWDecoderEnabled(true, false)
        m.addOption(":network-caching=$cacheMs")
        m.addOption(":http-user-agent=ImperumTV/1.0 (Android)")
        if (startAt > 1) { m.addOption(":start-time=" + String.format(java.util.Locale.US, "%.1f", startAt)); startAt = 0.0 }
        p.setMedia(m)
        m.release()
        applyScale()
        p.play()
    }

    fun open(u: String, isLive: Boolean, bufferMode: String, startSec: Double = 0.0) {
        if (mp != null && libLevel != Level.mode) stop()          // „Gleiche Lautstärke“ umgestellt: Player freigeben, player() legt ihn neu an
        url = u
        live = isLive
        session++
        startAt = if (isLive) 0.0 else startSec
        cacheMs = when (bufferMode) { "small" -> 1000; "large" -> 5000; else -> 2500 }
        readySent = false
        buffering = false
        reconnects = 0
        shownLast = -1
        shownSince = System.currentTimeMillis()
        stableFrom = shownSince
        active = true
        try { wifiLock?.acquire() } catch (e: Throwable) { }
        layout?.visibility = View.VISIBLE
        play(u)
    }

    fun stop() {
        handler.removeCallbacksAndMessages(null)
        if (!active && !attached) return
        active = false
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (e: Throwable) { }
        try { mp?.stop() } catch (e: Throwable) { }
        try { if (attached) mp?.detachViews() } catch (e: Throwable) { }
        attached = false
        // Player ganz freigeben: sonst hält VLC die Bildausgabe fest und auf manchen Fire TV (Cube) bleibt
        // das letzte Bild als Streifen stehen und verdeckt den nächsten Sender (nur Ton bis zum App-Neustart)
        try { mp?.setEventListener(null); mp?.release() } catch (e: Throwable) { }
        mp = null
        layout?.visibility = View.GONE
    }

    fun pause() { try { if (mp?.isPlaying == true) mp?.pause() } catch (e: Throwable) { } }

    fun toggle() {
        val p = mp ?: return
        if (p.isPlaying) p.pause() else p.play()
    }

    fun isPlaying(): Boolean = active && (mp?.isPlaying == true || buffering)

    fun position(): Double = if (!active) 0.0 else ((mp?.time ?: 0L).coerceAtLeast(0L) / 1000.0)

    fun duration(): Double {
        if (!active || live) return 0.0
        val d = mp?.length ?: 0L
        return if (d > 0) d / 1000.0 else 0.0
    }

    fun playingNow(): Boolean = active && mp?.isPlaying == true

    /** Wie lange (ms) schon kein neues Bild mehr gezeigt wurde – 0, solange es nichts zu messen gibt
     *  (lädt, pausiert, oder die Zahl der gezeigten Bilder ist auf diesem Gerät unbekannt) */
    fun frozenMs(): Long {
        val now = System.currentTimeMillis()
        if (!active || buffering || mp?.isPlaying != true) { shownSince = now; stableFrom = now; return 0L }
        val p = mp ?: run { stableFrom = now; return 0L }
        val m = p.media ?: run { stableFrom = now; return 0L }
        val n = try { m.stats?.displayedPictures ?: -1 } catch (e: Throwable) { -1 } finally { m.release() }
        if (n <= 0) { shownSince = now; stableFrom = now; return 0L }   // Zähler (noch) nicht da: nicht raten
        if (n != shownLast) {
            if (now - shownSince > 2_000) stableFrom = now                // nach einer Lücke beginnt „stabil“ von vorn
            shownLast = n; shownSince = now; return 0L
        }
        if (now - shownSince > 2_000) stableFrom = now
        return now - shownSince
    }

    /** Echte Bildgröße: [Breite, Höhe, Bilder/s × 100] – leer, solange unbekannt */
    fun videoInfo(): IntArray {
        val p = mp ?: return IntArray(0)
        if (!active) return IntArray(0)
        return try {
            val t = p.currentVideoTrack ?: return IntArray(0)
            val fps = if (t.frameRateDen > 0) (t.frameRateNum.toLong() * 100L / t.frameRateDen).toInt() else 0
            intArrayOf(t.width, t.height, fps)
        } catch (e: Throwable) { IntArray(0) }
    }

    /** Datenrate in Bit/s (für die Verbindungsanzeige) */
    fun bitrate(): Long {
        val p = mp ?: return 0L
        val m = p.media ?: return 0L
        return try {
            val s = m.stats ?: return 0L
            (s.inputBitrate * 8_000_000f).toLong()
        } catch (e: Throwable) { 0L } finally { m.release() }
    }

    fun setResize(mode: String) {
        scale = mode
        applyScale()
    }

    private fun applyScale() {
        val p = mp ?: return
        p.setVideoScale(when (scale) {
            "zoom" -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
            "fill" -> MediaPlayer.ScaleType.SURFACE_FILL
            else -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
        })
    }

    fun seekTo(seconds: Double) {
        val p = mp ?: return
        if (p.isSeekable) p.setTime((seconds * 1000).toLong().coerceAtLeast(0))
    }

    fun seekBy(seconds: Double) {
        val p = mp ?: return
        if (p.isSeekable) p.setTime((p.time + (seconds * 1000).toLong()).coerceAtLeast(0))
    }

    // ---------- Ton und Untertitel ----------

    private fun list(kind: String): List<MediaPlayer.TrackDescription> {
        val p = mp ?: return emptyList()
        val arr = (if (kind == "text") p.spuTracks else p.audioTracks) ?: return emptyList()
        return arr.filter { it.id >= 0 }
    }

    private fun current(kind: String): Int {
        val p = mp ?: return -1
        return if (kind == "text") p.spuTrack else p.audioTrack
    }

    private fun name(t: MediaPlayer.TrackDescription, fallback: String): String {
        val n = (t.name ?: "").replace(Regex("^Track \\d+ - "), "").replace(Regex("^Spur \\d+ - "), "").trim()
        return n.ifBlank { fallback }
    }

    fun tracks(kind: String): String {
        val out = JSONArray()
        val cur = current(kind)
        list(kind).forEachIndexed { i, t ->
            out.put(JSONObject()
                .put("i", i)
                .put("name", name(t, (if (kind == "text") "Untertitel " else "Tonspur ") + (i + 1)))
                .put("detail", "")
                .put("selected", t.id == cur))
        }
        return out.toString()
    }

    fun selectTrack(kind: String, index: Int): Boolean {
        val p = mp ?: return false
        if (kind == "text" && index < 0) { p.setSpuTrack(-1); return true }
        val l = list(kind)
        if (index < 0 || index >= l.size) return false
        return if (kind == "text") p.setSpuTrack(l[index].id) else p.setAudioTrack(l[index].id)
    }

    fun nextAudio(): String {
        val l = list("audio")
        if (l.isEmpty()) return ""
        if (l.size == 1) return "=" + name(l[0], "Tonspur 1")
        val i = l.indexOfFirst { it.id == current("audio") }.coerceAtLeast(0)
        val n = (i + 1) % l.size
        mp?.setAudioTrack(l[n].id)
        return name(l[n], "Tonspur ${n + 1}")
    }

    fun nextSubtitle(): String {
        val l = list("text")
        if (l.isEmpty()) return ""
        val i = l.indexOfFirst { it.id == current("text") }
        if (i + 1 >= l.size) { mp?.setSpuTrack(-1); return "Aus" }
        mp?.setSpuTrack(l[i + 1].id)
        return name(l[i + 1], "Untertitel ${i + 2}")
    }

    fun release() {
        stop()
        try { mp?.release() } catch (e: Throwable) { }
        try { lib?.release() } catch (e: Throwable) { }
        mp = null
        lib = null
    }
}
