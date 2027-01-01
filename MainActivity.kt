package tv.imperum.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.content.FileProvider
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.Loader
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * ImperumTV für Android (Handy, Tablet, Android TV, Google TV, Fire TV).
 * Die Oberfläche ist eine Web-Seite (assets/www), das Video läuft über ExoPlayer
 * und liegt unter der durchsichtigen Web-Ansicht.
 */
@UnstableApi
class MainActivity : Activity() {

    companion object {
        private const val REQ_EXTERNAL = 4711
        /** Erfundene Adresse: Anfragen dorthin beantwortet die App selbst mit verkleinerten Postern */
        const val THUMB_HOST = "thumbs.imperum.local"
        /** Erfundene Adresse: große Listen des Anbieters liest der Android-Teil und gibt sie gekürzt weiter */
        const val LIST_HOST = "lists.imperum.local"
        /** Oberfläche (app.js, style.css) kommt über diese Adresse – so kann ein Live-Update sie austauschen */
        const val UI_HOST = "ui.imperum.local"
    }

    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var playerView: PlayerView
    private lateinit var player: ExoPlayer
    /** Zweiter Player für Live TV (VLC), wenn in den Einstellungen gewählt */
    private lateinit var vlc: VlcEngine
    /** Läuft der aktuelle Sender gerade in VLC? */
    @Volatile private var useVlc = false
    /** Nur der nächste Sender mit VLC (eingebauter Player konnte ihn nicht lesen) */
    @Volatile private var forceVlcNext = false
    private lateinit var httpFactory: DefaultHttpDataSource.Factory
    /** Multi-View (Beta): bis zu 4 Sender gleichzeitig – erst beim ersten Öffnen angelegt */
    private var multi: MultiView? = null
    private fun mv(): MultiView = multi ?: MultiView(this, root, httpFactory, { webView }) { json ->
        handler.post { if (uiReady) webView.evaluateJavascript("window.__androidMv && window.__androidMv($json)", null) }
    }.also { multi = it }
    /** Oberfläche schon aufgebaut? (Während der Fehlerbericht offen ist, noch nicht) */
    private val uiReady: Boolean get() = ::webView.isInitialized && ::player.isInitialized

    // ---------- Internet da? (für die Meldung „Keine Internetverbindung“ und automatisches Weiterspielen) ----------
    @Volatile private var netOnline = true
    private var netCb: android.net.ConnectivityManager.NetworkCallback? = null

    @Suppress("DEPRECATION")
    private fun currentOnline(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        if (Build.VERSION.SDK_INT >= 23) {
            // Irgendein Netz mit Internet (WLAN, LAN, VPN) – nicht nur das „aktive“: das fehlt auf manchen Sticks kurz nach dem Wiederverbinden
            val active = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            (active != null && active.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) ||
                cm.allNetworks.any { n -> cm.getNetworkCapabilities(n)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true } ||
                cm.activeNetworkInfo?.isConnected == true
        } else cm.activeNetworkInfo?.isConnected == true
    } catch (e: Throwable) { true }

    /** Netz hat sich geändert: kurz warten (WLAN-Wechsel), dann der Oberfläche melden */
    private fun netChanged() {
        handler.removeCallbacks(netCheck)
        handler.postDelayed(netCheck, 1_500)
    }
    private val netCheck = Runnable {
        val on = currentOnline()
        if (on != netOnline) {
            netOnline = on
            if (uiReady) webView.evaluateJavascript("window.__androidNet && window.__androidNet($on)", null)
        }
    }

    // ---------- Fernseher aus, Stick läuft weiter: Wiedergabe anhalten ----------
    // Zwei Zeichen: HDMI meldet „getrennt“ (Fernseher in Bereitschaft) oder der Bildschirm ist aus.
    // Erst nach 8 s ohne Signal anhalten – beim Umschalten der Bildrate/Auflösung oder des Eingangs flackert HDMI kurz.
    private var hdmiOff = false
    private var displayOff = false
    private var tvOn = true
    private val tvOffRunnable = Runnable {
        if (hdmiOff || displayOff) {
            tvOn = false
            if (uiReady) webView.evaluateJavascript("window.__androidTv && window.__androidTv(false)", null)
        }
    }
    private val hdmiReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (isInitialStickyBroadcast) return                 // nur Änderungen zählen, nicht den Stand beim Start
            val st = i.getIntExtra(android.media.AudioManager.EXTRA_AUDIO_PLUG_STATE, -1)
            if (st < 0) return
            hdmiOff = st == 0
            tvSignalChanged()
        }
    }

    private fun tvSignalChanged() {
        handler.removeCallbacks(tvOffRunnable)
        if (hdmiOff || displayOff) handler.postDelayed(tvOffRunnable, 8_000)
        else if (!tvOn) {
            tvOn = true
            if (uiReady) webView.evaluateJavascript("window.__androidTv && window.__androidTv(true)", null)
        }
    }

    private fun watchTv() {
        try {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(hdmiReceiver, android.content.IntentFilter(android.media.AudioManager.ACTION_HDMI_AUDIO_PLUG))
        } catch (e: Throwable) { }
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            displayListener?.let { try { dm.unregisterDisplayListener(it) } catch (e: Throwable) { } }
            val dl = object : android.hardware.display.DisplayManager.DisplayListener {
                override fun onDisplayAdded(id: Int) { }
                override fun onDisplayRemoved(id: Int) { }
                override fun onDisplayChanged(id: Int) {
                    if (id != android.view.Display.DEFAULT_DISPLAY) return
                    val st = dm.getDisplay(id)?.state ?: return
                    val off = st == android.view.Display.STATE_OFF
                    if (off != displayOff) { displayOff = off; tvSignalChanged() }
                }
            }
            dm.registerDisplayListener(dl, handler)
            displayListener = dl
        } catch (e: Throwable) { }
    }
    /** Gemerkt, damit er beim Beenden wieder abgemeldet wird (sonst hält das System die alte Activity fest) */
    private var displayListener: android.hardware.display.DisplayManager.DisplayListener? = null

    private fun watchNetwork() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) { handler.post { netChanged() } }
                override fun onLost(network: android.net.Network) { handler.post { netChanged() } }
            }
            val req = android.net.NetworkRequest.Builder().addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            cm.registerNetworkCallback(req, cb)
            netCb = cb
            netOnline = currentOnline()
        } catch (e: Throwable) { }
    }

    private val handler = Handler(Looper.getMainLooper())

    // Werte, die die Web-Seite jederzeit abfragen darf (werden auf dem Haupt-Thread aktualisiert)
    @Volatile private var cachedPlaying = false
    @Volatile private var cachedPosition = 0.0
    @Volatile private var cachedDuration = 0.0
    private var subtitleIndex = -1
    private var readySent = false

    // Standbild-Erkennung: läuft der Sender, aber es kommen keine neuen Bilder, wird neu geladen (max. 2× je Sender)
    private var lastFrames = -1
    private var frozenSince = 0L
    private var freezeFixes = 0
    private var lastFixAt = 0L
    /** Für dieses Standbild schon „frozen“ gemeldet */
    private var frozenSent = false
    /** Ab wann ein stehendes Bild als Hänger gilt (Einstellung „Ersatzsender“, Standard 1,5 s) */
    @Volatile private var stallMs = 1_000L
    /** Adresse des laufenden Senders/Films (für das Neu-Öffnen nach einem Hänger) */
    private var currentUrl = ""
    private var audioWarned = false

    /** Filme/Serien: gewünschte Tonsprachen in Reihenfolge (z. B. de, en); leer bei Sendern */
    private var audioLangs: List<String> = emptyList()
    private var langPickPending = false

    private fun langMatches(f: Format, want: String): Boolean {
        val code = (f.language ?: "").lowercase(Locale.ROOT)
        val label = (f.label ?: "").lowercase(Locale.ROOT)
        return when (want) {
            "de" -> Regex("^(de|deu|ger)(-|$)").containsMatchIn(code) ||
                Regex("(^|[^a-z])(deutsch|german|ger|deu|de)([^a-z]|$)").containsMatchIn(label)
            "en" -> Regex("^(en|eng)(-|$)").containsMatchIn(code) ||
                Regex("(^|[^a-z])(englisch|english|eng|en)([^a-z]|$)").containsMatchIn(label)
            else -> code == want
        }
    }

    /** Einmal je Film: Deutsch nehmen, sonst Englisch, sonst so lassen. Danach entscheidet der Zuschauer. */
    private fun pickPreferredAudio(tracks: Tracks) {
        val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.isSupported }
        if (groups.isEmpty()) return
        langPickPending = false
        if (groups.size < 2) return
        for (want in audioLangs) {
            val hits = groups.filter { g -> (0 until g.length).any { langMatches(g.getTrackFormat(it), want) } }
            if (hits.isEmpty()) continue
            val best = hits.firstOrNull { (it.getTrackFormat(0).roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO) == 0 } ?: hits[0]
            if (!best.isSelected) select(best)
            return
        }
    }

    // ---------- Direkte Bildausgabe (Tunneling) ----------
    // Automatisch an. Kommt nach dem Start kein Ton, kein Bild oder läuft die Zeit nicht weiter, wird für diesen Sender
    // auf normal umgeschaltet. Läuft es dann, kann das Gerät es nicht → dauerhaft aus (merkt sich die App).
    private lateinit var trackSelector: DefaultTrackSelector
    /** Dieser Sender läuft wegen eines Problems ohne Tunneling (Prüfung, ob es daran lag) */
    private var tunnelOffNow = false
    private var tunnelProbe = false
    private var readyAt = 0L
    private var posAtReady = 0L
    private var audioAtReady = -1
    private var firstFrame = false
    /** Kein Bild gemeldet (einmal pro Sender) und seit wann der Sender läuft (für die Prüfung „schwarzes Bild“) */
    private var blankSent = false
    private var blankSince = 0L
    private var videoWarned = false
    private var tunnelChecked = false
    /** Hänger mit direkter Bildausgabe seit App-Start */
    private var tunnelFreezes = 0
    /** Zählen die Bild-Zähler auf diesem Gerät auch mit direkter Bildausgabe? */
    private var tunnelCountersOk = false

    private fun tunnelPref(): String =
        getSharedPreferences("imptv_native", Context.MODE_PRIVATE).getString("tunnel", "auto") ?: "auto"
    private fun tunnelBroken(): Boolean =
        getSharedPreferences("imptv_native", Context.MODE_PRIVATE).getBoolean("tunnelBroken", false)
    private fun tunnelWanted(): Boolean = tunnelPref() == "auto" && !tunnelBroken() && Build.VERSION.SDK_INT >= 23

    private fun applyTunnel(on: Boolean) {
        try {
            trackSelector.setParameters(trackSelector.buildUponParameters().setTunnelingEnabled(on))
        } catch (e: Throwable) { }
    }

    private fun audioCount(): Int {
        val c = player.audioDecoderCounters ?: return -1
        c.ensureUpdated()
        return c.renderedOutputBufferCount
    }

    private fun hasAudioTrack(): Boolean =
        player.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }

    /** Wann der Sender zum ersten Mal „bereit“ war (seit dem Öffnen bzw. dem Neustart ohne direkte Bildausgabe) */
    private var firstReadyAt = 0L

    /**
     * Schwarzes Bild: Der Sender ist gestartet, hat (oder erwartet) eine Videospur, aber es wurde noch kein einziges Bild gezeichnet.
     *  – läuft (Ton/Zeit) und nach 2 s kein Bild → „blank“ (z. B. 4K/UHD, das dieses Gerät nicht darstellen kann)
     *  – nach dem Start hängt er beim Laden fest und nach 2,5 s noch kein Bild → „stuck“ (Quelle liefert nichts)
     * Der Oberfläche melden – sie schaltet auf eine andere Qualität. Reine Radiosender (ohne Videospur) zählen nicht.
     * Mit direkter Bildausgabe prüft bei laufendem Sender erst checkTunnel (die schaltet in den normalen Modus), danach diese Prüfung.
     */
    private fun checkBlank() {
        if (blankSent || useVlc || firstFrame || firstReadyAt == 0L || !player.playWhenReady) return
        val tracks = player.currentTracks
        val hasVideo = player.videoFormat != null || tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO }
        if (!hasVideo && !tracks.isEmpty) return                               // Radio: nur Ton
        val playing = player.playbackState == Player.STATE_READY && player.isPlaying
        if (playing && tunnelWanted() && !tunnelOffNow && !tunnelChecked) return   // erst die Prüfung der direkten Bildausgabe
        val since = System.currentTimeMillis() - firstReadyAt
        // läuft ohne Bild: 1,5 s (nach der Prüfung der direkten Bildausgabe) bzw. 2 s; hängt beim Laden: 2,5 s
        val limit = if (!playing) 2_500L else if (tunnelOffNow) 1_500L else 2_000L
        if (since < limit) return
        blankSent = true
        val f = player.videoFormat
        val info = f?.let { " (" + codecName(it.sampleMimeType ?: "") + (if (it.height > 0) " ${it.width}×${it.height}" else "") + ")" } ?: ""
        if (playing) emit("blank", "kein Bild$info")
        else emit("stuck", "kein Bild, lädt nicht weiter$info")
    }

    /** Alle 500 ms: läuft der Sender seit 5 s ohne Hänger – stimmen Bild, Ton und Zeit? */
    private fun checkTunnel() {
        if (tunnelChecked || (!tunnelWanted() && !tunnelProbe)) return
        val now = System.currentTimeMillis()
        if (player.playbackState != Player.STATE_READY || !player.isPlaying) { readyAt = 0L; return }
        if (readyAt == 0L) {
            readyAt = now; posAtReady = player.currentPosition; audioAtReady = audioCount(); return
        }
        // Kein Bild fällt schon nach 1 s auf (dann schnell ohne direkte Bildausgabe neu prüfen), Ton/Zeit werden nach 5 s geprüft
        val earlyNoPic = now - readyAt >= 1_000 && player.videoFormat != null && !firstFrame
        if (now - readyAt < 5_000 && !earlyNoPic) return
        tunnelChecked = true
        val noTime = Math.abs(player.currentPosition - posAtReady) < 1_500
        val noPicture = player.videoFormat != null && !firstFrame
        val ac = audioCount()
        val noSound = hasAudioTrack() && (ac < 0 || ac <= audioAtReady)
        val bad = noTime || noPicture || noSound
        val what = if (noSound) "kein Ton" else if (noPicture) "kein Bild" else "Bild steht"
        if (tunnelProbe) {
            // Ohne Tunneling erneut geprüft
            tunnelProbe = false
            if (!bad) {
                getSharedPreferences("imptv_native", Context.MODE_PRIVATE).edit().putBoolean("tunnelBroken", true).apply()
                emit("notice", "Direkte Bildausgabe klappt auf diesem Gerät nicht – normaler Modus ist jetzt eingestellt.")
            }
            return
        }
        if (bad) {
            // Mit Tunneling stimmt etwas nicht: diesen Sender ohne Tunneling neu starten und noch einmal prüfen
            tunnelOffNow = true
            tunnelProbe = true
            tunnelChecked = false
            readyAt = 0L
            firstFrame = false
            firstReadyAt = 0L
            applyTunnel(false)
            player.stop()
            if (currentUrl.isNotEmpty()) player.setMediaItem(playItem())
            player.prepare()
            player.playWhenReady = true
            emit("notice", "Direkte Bildausgabe: $what – Sender läuft jetzt im normalen Modus …")
        }
    }

    /** VLC: Standbild genauso schnell melden wie beim eingebauten Player (gleiche Wartezeit „Hänger erkennen“) */
    private var vlcFrozenSent = false
    private var vlcFreezeFixes = 0
    private var vlcSession = -1
    private fun checkFrozenVlc() {
        if (!::vlc.isInitialized) return
        // Reparaturen zählen je Sender: ein anderer Sender beginnt wieder bei null (eigenes Neuöffnen zählt nicht als neuer Sender)
        val ses = vlc.session()
        if (ses != vlcSession) { vlcSession = ses; vlcFreezeFixes = 0; vlcFrozenSent = false }
        val ms = vlc.frozenMs()
        // 90 s nachweislich laufendes Bild (Pause/Laden/unbekannter Zähler zählen nicht): wieder volle 4 Versuche
        if (vlcFreezeFixes > 0 && vlc.stableMs() > 90_000) vlcFreezeFixes = 0
        if (ms == 0L) { vlcFrozenSent = false; return }
        if (ms > stallMs && !vlcFrozenSent) { vlcFrozenSent = true; emit("frozen", null) }
        // Kein Ersatzsender hat übernommen: nach 8 s denselben Sender neu öffnen (höchstens 4× wie beim eingebauten Player).
        // Nur bei Live TV – ein Film würde sonst von vorne starten.
        if (ms > 8_000 && vlcFreezeFixes < 4 && vlc.isLive()) { vlcFreezeFixes++; vlcFrozenSent = false; vlc.reopenFrozen() }
    }

    private fun checkFrozen() {
        if (!player.isPlaying || player.videoFormat == null) { frozenSince = System.currentTimeMillis(); return }
        val tunnelOn = tunnelWanted() && !tunnelOffNow
        val counters = player.videoDecoderCounters ?: return
        counters.ensureUpdated()
        // Direkte Bildausgabe: Bild-Zähler laufen dort nicht auf jedem Gerät mit. Zählen sie hier (schon einmal > 0 gesehen),
        // gelten sie auch dort – sonst würde ein stehendes Bild bei weiterlaufendem Ton nicht erkannt. Ohne Zähler: Laufzeit (1/4 s).
        if (tunnelOn && counters.renderedOutputBufferCount > 0) tunnelCountersOk = true
        val n = if (tunnelOn && !tunnelCountersOk) (player.currentPosition / 250).toInt() else counters.renderedOutputBufferCount
        val now = System.currentTimeMillis()
        if (n != lastFrames) {
            // Bild stand kurz (2,5–8 s) und läuft von selbst weiter: der Oberfläche melden (zählt für den Ersatzsender)
            if (lastFrames >= 0 && now - frozenSince >= 2_500 && !frozenSent) emit("hiccup", (now - frozenSince).toInt())
            frozenSent = false
            lastFrames = n; frozenSince = now
            // Lief der Sender nach der letzten Reparatur wieder 90 s sauber: Zähler zurück
            if (freezeFixes > 0 && now - lastFixAt > 90_000) freezeFixes = 0
            return
        }
        // Bild steht länger als eingestellt (Standard 1,5 s, Ton evtl. auch): der Oberfläche melden – sie schaltet auf einen Ersatzsender
        if (now - frozenSince > stallMs && !frozenSent && lastFrames >= 0) { frozenSent = true; emit("frozen", null) }
        if (now - frozenSince > 8_000 && freezeFixes < 4 && currentUrl.isNotEmpty()) {
            freezeFixes++
            frozenSince = now
            lastFixAt = now
            lastFrames = -1
            // Hing das Bild mit direkter Bildausgabe: diesen Sender ohne sie neu öffnen.
            // Passiert das ein zweites Mal (seit App-Start), bleibt sie auf diesem Gerät aus (Einstellungen: „Noch einmal versuchen“).
            if (tunnelOn) {
                tunnelFreezes++
                tunnelOffNow = true
                applyTunnel(false)
                if (tunnelFreezes >= 2) {
                    getSharedPreferences("imptv_native", Context.MODE_PRIVATE).edit().putBoolean("tunnelBroken", true).apply()
                    emit("stall", "Bild stand still mit direkter Bildausgabe (2. Mal) – direkte Bildausgabe auf diesem Gerät abgeschaltet")
                    emit("notice", "Bild hing – direkte Bildausgabe wurde auf diesem Gerät abgeschaltet.")
                } else {
                    emit("stall", "Bild stand still mit direkter Bildausgabe – Sender ohne sie neu geöffnet")
                }
            } else {
                emit("stall", "Bild stand still (normale Bildausgabe) – Sender automatisch neu geöffnet")
            }
            // Wie beim Umschalten: Sender ganz neu öffnen (nur Nachladen half beim zweiten Hänger oft nicht)
            // Film, Folge oder Aufnahme: an derselben Stelle weiter statt von vorn
            val at = if (!currentIsLive && player.isCurrentMediaItemSeekable && player.duration != C.TIME_UNSET) player.currentPosition else C.TIME_UNSET
            player.stop()
            if (at != C.TIME_UNSET && at > 0L) player.setMediaItem(playItem(), at) else player.setMediaItem(playItem())
            player.prepare()
            player.playWhenReady = true
            if (!(tunnelOn && tunnelFreezes >= 2)) emit("notice", "Bild hing – Sender wird neu geladen …")
        }
    }

    /** Ist der FFmpeg-Ton-Decoder in dieser Version eingebaut? */
    private fun ffmpegAvailable(): Boolean = try {
        Class.forName("androidx.media3.decoder.ffmpeg.FfmpegLibrary").getMethod("isAvailable").invoke(null) as Boolean
    } catch (e: Throwable) { false }

    /** Ruhe im Vollbild (von der Oberfläche gesetzt): weniger Meldungen an die Oberfläche, Programm-Laden gebremst */
    @Volatile private var quiet = false
    private var tickCount = 0

    private val ticker = object : Runnable {
        override fun run() {
            tickCount++
            // Ruhe: Laufzeit nur alle 5 s an die Oberfläche (sonst 2× pro Sekunde); Hänger-Erkennung läuft unverändert
            val sendTime = !quiet || tickCount % 10 == 0
            if (!useVlc) {
                try { checkTunnel() } catch (e: Throwable) { }
                try { checkBlank() } catch (e: Throwable) { }
                try { checkFrozen() } catch (e: Throwable) { }
            } else {
                try { checkFrozenVlc() } catch (e: Throwable) { }
            }
            updateCache()
            if (!sendTime) {
                // nichts melden
            } else if (useVlc) {
                updateMediaSession(vlc.playingNow())
                if (vlc.playingNow()) emit("time", cachedPosition)
                try { lastBitrate = vlc.bitrate() } catch (e: Throwable) { }
            } else if (player.playbackState == Player.STATE_READY && player.isPlaying) {
                emit("time", cachedPosition)
            }
            handler.postDelayed(this, 500)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Level.init(this)
        if (intent?.getBooleanExtra(ChatPush.EXTRA_OPEN_CHAT, false) == true) { openChatPending = true; intent.removeExtra(ChatPush.EXTRA_OPEN_CHAT) }
        refreshLauncherTileAfterUpdate()
        // Absturz-Bericht: Fehler merken und beim nächsten Start anzeigen (zum Abfotografieren)
        installCrashReporter()
        val report = takeCrashReport()
        // Gab es beim letzten Start einen Absturz: erst den Bericht zeigen, dann die App aufbauen
        if (report != null) showCrashReport(report) { buildUi() } else buildUi()
        setupMediaSession()
    }

    // ---------- Alexa / Sprachsteuerung (Fire TV): „Alexa, Pause“, „Alexa, weiter“, „Alexa, vorspulen“, „Alexa, nächster“ ----------
    // Amazon schickt diese Befehle an die Media Session der App. Sie werden wie Tasten der Fernbedienung behandelt:
    // nächster/vorheriger = Kanal hoch/runter. Sender per Namen („Alexa, schalte auf …“) geht nur mit einem Amazon-Video-Skill (Appstore).

    private var mediaSession: android.media.session.MediaSession? = null
    private var msState = -1

    private fun setupMediaSession() {
        try {
            val ms = android.media.session.MediaSession(this, "ImperumTV")
            ms.setCallback(object : android.media.session.MediaSession.Callback() {
                override fun onPlay() { voiceKey(415) }
                override fun onPause() { voiceKey(19) }
                override fun onStop() { voiceKey(19) }
                override fun onFastForward() { voiceKey(417) }
                override fun onRewind() { voiceKey(412) }
                override fun onSkipToNext() { voiceKey(427) }
                override fun onSkipToPrevious() { voiceKey(428) }
                override fun onSeekTo(pos: Long) {
                    handler.post { try { if (!useVlc && ::player.isInitialized && player.isCurrentMediaItemSeekable) player.seekTo(pos) } catch (e: Throwable) { } }
                }
            })
            @Suppress("DEPRECATION")
            ms.setFlags(android.media.session.MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or android.media.session.MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            ms.isActive = true
            mediaSession = ms
            updateMediaSession(false)
        } catch (e: Throwable) { }
    }

    private fun voiceKey(code: Int) { handler.post { try { if (uiReady) sendKey(code) } catch (e: Throwable) { } } }

    /** Alexa muss wissen, ob gerade etwas läuft (sonst landen „Pause“/„Weiter“ nicht bei dieser App) */
    private fun updateMediaSession(playing: Boolean) {
        val ms = mediaSession ?: return
        val st = if (playing) android.media.session.PlaybackState.STATE_PLAYING else android.media.session.PlaybackState.STATE_PAUSED
        if (st == msState) return
        msState = st
        val actions = android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PAUSE or
            android.media.session.PlaybackState.ACTION_PLAY_PAUSE or android.media.session.PlaybackState.ACTION_STOP or
            android.media.session.PlaybackState.ACTION_FAST_FORWARD or android.media.session.PlaybackState.ACTION_REWIND or
            android.media.session.PlaybackState.ACTION_SEEK_TO or android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT or
            android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS
        try {
            ms.setPlaybackState(android.media.session.PlaybackState.Builder()
                .setActions(actions)
                .setState(st, (cachedPosition * 1000).toLong(), if (playing) 1f else 0f)
                .build())
        } catch (e: Throwable) { }
    }


    /**
     * Fire TV merkt sich das Bild der App-Kachel. Nach einem Update zeigt es oft nur eine graue Kachel,
     * weil der Startbildschirm noch auf die alte Installation zeigt. Nach einem Update deshalb einen
     * unsichtbaren Eintrag kurz aus- und wieder einschalten: Das meldet dem Startbildschirm „App geändert“,
     * und er lädt Symbol und Kachel neu.
     */
    private fun refreshLauncherTileAfterUpdate() {
        try {
            val info = packageManager.getPackageInfo(packageName, 0)
            @Suppress("DEPRECATION")
            val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            val prefs = getSharedPreferences("imptv_native", Context.MODE_PRIVATE)
            if (prefs.getLong("tileVersion", 0L) == code) return
            prefs.edit().putLong("tileVersion", code).apply()
            val alias = android.content.ComponentName(this, "$packageName.TileRefresh")
            val pm = packageManager
            pm.setComponentEnabledSetting(alias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            handler.postDelayed({
                try {
                    pm.setComponentEnabledSetting(alias, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
                } catch (e: Throwable) { }
            }, 1500)
        } catch (e: Throwable) { }
    }

    /** Was der Player für den aktuellen Sender öffnet (Gemeinsam schauen: über den Vorrat, sonst direkt) */
    private fun playItem(): MediaItem =
        if (SyncTap.active && currentIsLive && ptsProbe) MediaItem.fromUri(SyncTap.uri()) else MediaItem.fromUri(currentUrl)

    /** „Gleiche Lautstärke“ im jetzigen Player */
    private var level: LevelProcessor? = null

    /** Player bauen (beim Start und wenn der Puffer in den Einstellungen geändert wird) */
    private fun createPlayer(http: DefaultHttpDataSource.Factory, bufferMode: String? = null): ExoPlayer {
        // Ton, den das Gerät selbst nicht kann (MP2 vieler TV-Sender, Dolby, DTS …): FFmpeg springt ein, falls eingebaut.
        // Bild: klappt der eingebaute Decoder nicht, nimmt der Player den nächsten.
        // Ton immer selbst entschlüsseln und als PCM ausgeben: kein „Durchreichen“ von Dolby an den Fernseher
        // (kann der Fernseher das Format nicht, bleibt es sonst stumm – ohne Fehlermeldung).
        // Decoder des Geräts zuerst; FFmpeg nur für Ton, den das Gerät nicht kann (MP2, DTS …).
        val lp = LevelProcessor()
        level = lp
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink? {
                @Suppress("DEPRECATION")
                return DefaultAudioSink.Builder(context)
                    .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(lp))          // „Gleiche Lautstärke“
                    .build()
            }
        }
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        // Standard-Einstellungen für TS-Sender (Sonder-Flags ließen auf manchen Fire-TV-Chips das Bild hängen)
        val baseExtractors = DefaultExtractorsFactory()
        // Sync-Messung (Test): bei TS-Sendern eigener Zeitstempel-Umrechner, damit die App den echten Zeitstempel (PTS)
        // des gezeigten Bildes kennt. Nur wenn die Messung an ist – sonst genau die Standard-Extraktoren.
        val extractors = object : androidx.media3.extractor.ExtractorsFactory {
            private fun wrap(list: Array<androidx.media3.extractor.Extractor>): Array<androidx.media3.extractor.Extractor> {
                if (!ptsProbe) return list
                return Array(list.size) { i ->
                    val e = list[i]
                    if (e is androidx.media3.extractor.ts.TsExtractor) {
                        val adj = androidx.media3.common.util.TimestampAdjuster(0)
                        tsAdjuster = adj
                        androidx.media3.extractor.ts.TsExtractor(
                            androidx.media3.extractor.ts.TsExtractor.MODE_SINGLE_PMT, 0,
                            androidx.media3.extractor.text.DefaultSubtitleParserFactory(), adj,
                            androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory(0),
                            androidx.media3.extractor.ts.TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES)
                    } else e
                }
            }
            override fun createExtractors(): Array<androidx.media3.extractor.Extractor> = wrap(baseExtractors.createExtractors())
            override fun createExtractors(uri: android.net.Uri, responseHeaders: Map<String, List<String>>): Array<androidx.media3.extractor.Extractor> =
                wrap(baseExtractors.createExtractors(uri, responseHeaders))
        }
        // Schneller Start: schon nach 1 s Video loslegen (Standard 2,5 s), nach einem Hänger nach 2 s (Standard 5 s).
        // Der große Vorrat (bis 50 s) bleibt, damit es danach nicht öfter nachlädt.
        // Puffer aus den Einstellungen: klein = schnellster Start, groß = weniger Ruckler bei schwachem Internet
        // Einmalig auf die Werte wie bei XCIPTV umstellen (Standard-Puffer, kein Aufholen, keine Bildraten-Umstellung)
        val prefs = getSharedPreferences("imptv_native", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("xcDefaults1", false)) {
            prefs.edit().putString("buffer", "normal").putBoolean("catchup", false).remove("afr").putBoolean("xcDefaults1", true).apply()
        }
        // Normal = Standardwerte des Players (wie XCIPTV): 2,5 s vor dem Start, 5 s nach einem Hänger
        val (startMs, rebufferMs) = when (bufferMode ?: prefs.getString("buffer", "normal")) {
            "small" -> Pair(1_000, 2_000)
            "large" -> Pair(5_000, 10_000)
            else -> Pair(2_500, 5_000)
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                startMs,
                rebufferMs)
            .build()
        // Kurze Netz-Aussetzer (WLAN) nicht gleich als Fehler werten: öfter still neu versuchen
        val sources = DefaultMediaSourceFactory(SyncTap.Factory(DefaultDataSource.Factory(this, http)), extractors)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(10))
        trackSelector = DefaultTrackSelector(this)
        trackSelector.setParameters(trackSelector.buildUponParameters().setTunnelingEnabled(tunnelWanted()))
        val p = ExoPlayer.Builder(this, renderers)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(sources)
            .setLoadControl(loadControl)
            // Während der Wiedergabe WLAN-Stromsparen aus (Fire TV/Boxen drosseln sonst das WLAN → Hänger)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            // Schwache Geräte geben die Bildfläche beim Umschalten (Vorschau ↔ Vollbild) manchmal zu langsam frei:
            // Standard 2 s → „Detaching surface timed out“. Mehr Zeit lassen statt mit Fehler abzubrechen.
            .setDetachSurfaceTimeoutMs(8_000)
            .build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> emit("buffer", true)
                    Player.STATE_READY -> {
                        emit("buffer", false)
                        if (firstReadyAt == 0L) firstReadyAt = System.currentTimeMillis()
                        if (!readySent) {
                            readySent = true
                            emit("ready", null)
                        }
                    }
                    Player.STATE_ENDED -> emit("end", null)
                    else -> {}
                }
                updateCache()
            }

            override fun onTracksChanged(tracks: Tracks) {
                // Bild (z. B. 4K HEVC 10 Bit) kann dieses Gerät gar nicht abspielen: sofort melden
                if (!videoWarned) {
                    val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                    if (video.isNotEmpty() && video.none { g -> (0 until g.length).any { g.isTrackSupported(it) } }) {
                        videoWarned = true
                        val f = video[0].getTrackFormat(0)
                        emit("novideo", codecName(f.sampleMimeType ?: "") + (if (f.height > 0) " ${f.width}×${f.height}" else ""))
                    }
                }
                if (langPickPending) pickPreferredAudio(tracks)
                if (audioWarned) return
                val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                if (audio.isEmpty()) return
                val anyOk = audio.any { g -> (0 until g.length).any { g.isTrackSupported(it) } }
                if (anyOk) return
                audioWarned = true
                val names = audio.map { codecName(it.getTrackFormat(0).sampleMimeType ?: "") }.distinct().joinToString(", ")
                emit("notice", "Der Ton ($names) wird auf diesem Gerät nicht unterstützt" + (if (ffmpegAvailable()) "." else " (FFmpeg-Ton fehlt in dieser Version)."))
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updateCache()
                updateMediaSession(isPlaying)
            }

            override fun onRenderedFirstFrame() {
                if (!firstFrame) emit("frame", null)
                firstFrame = true
            }

            override fun onPlayerError(error: PlaybackException) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    emit("stall", "Zu weit hinter dem Live-Bild – neu gestartet")
                    player.seekToDefaultPosition()
                    player.prepare()
                    return
                }
                if (handleCodecError(error)) return
                // Programmfehler beim Lesen des Stroms (z. B. ArrayIndexOutOfBounds im HEVC-Leser): kein Netzfehler.
                // Eigener Name, damit die Oberfläche den Sender gleich mit VLC öffnet statt nur neu zu verbinden.
                if (error.cause is Loader.UnexpectedLoaderException) {
                    emit("error", "PARSER_CRASH" + formatInfo(error))
                    return
                }
                emit("error", error.errorCodeName + formatInfo(error))
            }
        })
        // Datenrate für die Verbindungsanzeige im Player
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onBandwidthEstimate(eventTime: AnalyticsListener.EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long) {
                lastBitrate = bitrateEstimate
            }
        })
        return p
    }

    /** Läuft gerade ein Live-Sender? */
    @Volatile private var currentIsLive = false

    /** Zuletzt gemessene Datenrate (Bit/s) */
    @Volatile private var lastBitrate = 0L
    /** Größe des App-Caches in MB (−1 = noch nicht gezählt) und wann zuletzt gezählt */
    @Volatile private var cacheMb = -1L
    @Volatile private var cacheCountAt = 0L

    private fun buildUi() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Handys mit Kamera-Loch: Bild bis an den Rand (die Oberfläche hält selbst Abstand zum Loch)
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = lp
            } catch (e: Throwable) { }
        }

        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        // ---------- Video ----------
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent("ImperumTV/1.0 (Android)")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
        httpFactory = http
        player = createPlayer(http)

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(Color.BLACK)
            setKeepContentOnPlayerReset(false)
            player = this@MainActivity.player
            visibility = View.GONE
            isFocusable = false
        }
        root.addView(playerView, FrameLayout.LayoutParams(0, 0))
        vlc = VlcEngine(this) { n, v -> emit(n, v) }

        // ---------- Oberfläche ----------
        webView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = true
            settings.mediaPlaybackRequiresUserGesture = false
            // Wie eine IPTV-App auftreten, nicht wie ein Browser: manche Anbieter-Server sperren Browser-Anfragen (HTTP 403)
            settings.userAgentString = "ImperumTV/1.0 (Linux; Android " + Build.VERSION.RELEASE + ")"
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            // Die Oberfläche ist für 1920 x 1080 gebaut: so groß anlegen und aufs Display einpassen
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.textZoom = 100
            // Flüssigeres Scrollen: Bereiche knapp außerhalb des Bildes schon vorzeichnen (ab Android 6)
            // (Vorab-Zeichnen außerhalb des Bildes ist aus: kostet auf Fire TV zu viel Grafikspeicher)
            // Bilder aus dem Zwischenspeicher nehmen, wenn sie schon einmal geladen wurden
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            isFocusable = true
            isFocusableInTouchMode = true
            // Oberfläche nie „schlafen legen“: sonst braucht sie nach längerer Pause Sekunden, bis sie wieder reagiert
            if (Build.VERSION.SDK_INT >= 26) {
                try { setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) } catch (e: Throwable) { }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    fitToScreen()
                }

                // Oberfläche abgestürzt (meist Speicher voll): App NICHT beenden lassen,
                // sondern neu aufbauen. Die Oberfläche startet dann im Sparmodus.
                @android.annotation.TargetApi(26)
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    // Im Hintergrund vom System weggeräumt (kein Absturz): ganz normal bei Handys und Sticks.
                    // Kein Fehlerbericht, kein Sparmodus – nur still neu aufbauen.
                    if (!inFront && !detail.didCrash()) {
                        try { (view.parent as? ViewGroup)?.removeView(view) } catch (e: Throwable) { }
                        try { view.destroy() } catch (e: Throwable) { }
                        this@MainActivity.handler.post { recreate() }
                        return true
                    }
                    val prefs = getSharedPreferences("imptv_native", Context.MODE_PRIVATE)
                    val now = System.currentTimeMillis()
                    val last = prefs.getLong("renderGone", 0L)
                    val count = if (now - last < 60_000) prefs.getInt("renderGoneCount", 0) + 1 else 1
                    prefs.edit().putLong("renderGone", now).putInt("renderGoneCount", count).apply()
                    try { (view.parent as? ViewGroup)?.removeView(view) } catch (e: Throwable) { }
                    try { view.destroy() } catch (e: Throwable) { }
                    val why = if (detail.didCrash()) "Oberfläche abgestürzt" else "Oberfläche wegen Speichermangel beendet"
                    saveCrashReport("$why (${count}x in 1 Min.)\nApp im Vordergrund: ${if (inFront) "ja" else "nein (im Hintergrund vom System freigegeben)"}\nWebView: ${webViewVersion()}")
                    // Achtung: hier wäre „handler“ der Handler der (schon zerstörten) WebView → null. Darum der der Activity.
                    this@MainActivity.handler.post {
                        // Dreimal in einer Minute: aufgeben statt endlos neu zu starten
                        if (count >= 3) finish() else recreate()
                    }
                    return true
                }

                // Poster verkleinert liefern (läuft im Hintergrund, nicht auf dem Haupt-Thread)
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val uri = request.url
                    val lf = LiveUpdate.file
                    if (lf != null && uri.scheme == "file" && (uri.path ?: "").endsWith("/www/js/app.js")) {
                        return try { WebResourceResponse("application/javascript", "utf-8", java.io.FileInputStream(lf)) } catch (e: Throwable) { null }
                    }
                    if (uri.host == UI_HOST) return uiResponse(uri)
                    val lc = LiveUpdate.css
                    if (lc != null && uri.scheme == "file" && (uri.path ?: "").endsWith("/www/css/style.css")) {
                        return try { WebResourceResponse("text/css", "utf-8", java.io.FileInputStream(lc)) } catch (e: Throwable) { null }
                    }
                    if (uri.host == THUMB_HOST) return thumbResponse(uri)
                    if (uri.host == LIST_HOST) return listResponse(uri)
                    // Anfragen an den IPTV-Server selbst stellen: ohne die Zusatz-Kennungen der Oberfläche
                    // (Origin: null, X-Requested-With …), die manche Server/Firewalls mit 403 ablehnen
                    if (isProviderApi(request)) return try { providerResponse(uri.toString()) } catch (e: Throwable) { null }
                    return null
                }
            }
            webChromeClient = WebChromeClient()
            addJavascriptInterface(Bridge(), "AndroidBridge")
        }
        root.addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Bildschirmgröße ändert sich (Start, Drehen, Fernseher meldet die Größe erst später): neu einpassen
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) fitToScreen()
        }

        setContentView(root)
        // Leisten erst ausblenden, wenn das Fenster steht (sonst Absturz auf Fire OS 8 / Android 11)
        hideSystemBars()
        // Live-Update: neuere Oberfläche (app.js) vom Server statt der eingebauten – mit Sicherheitsnetz
        LiveUpdate.prepare(this)
        webView.loadUrl("file:///android_asset/www/index.html")
        if (LiveUpdate.active > 0) {
            val v = LiveUpdate.active
            handler.postDelayed({
                // Neue Oberfläche meldet sich nicht → zurück zur eingebauten (nur wenn man gerade davor sitzt)
                if (LiveUpdate.active == v && LiveUpdate.isPending(this) && inFront && !isFinishing) {
                    LiveUpdate.rollBack(this, v, "keine Rückmeldung nach 25 s")
                    recreate()
                }
            }, 25_000)
        }
        trimThumbs()
        epgLoadSaved()
        watchNetwork()
        watchTv()

        // OpenVPN mit eigener .ovpn-Datei: nur verbinden, wenn man „beim Start verbinden“ gewählt hat
        ovpnListener = { s, e ->
            handler.post {
                if (uiReady) webView.evaluateJavascript("window.__androidOvpn && window.__androidOvpn(${JSONObject.quote(s)}, ${JSONObject.quote(e)})", null)
            }
        }
        ImperumOVpn.listener = ovpnListener
        try { ImperumOVpn.startIfWanted(this) } catch (e: Throwable) { }

        // Geplante Aufnahmen: Wecker neu stellen, verpasste Starts nachholen
        try { Recorder.armAll(this) } catch (e: Exception) { }
        // Android 13+: Erlaubnis für die Benachrichtigung während einer Aufnahme
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 7) } catch (e: Exception) { }
        }
        webView.requestFocus()
        handler.post(ticker)
    }

    /** Oberfläche neu an die Displaygröße anpassen */
    private fun fitToScreen() {
        handler.postDelayed({
            updateSafeInsets()
            webView.evaluateJavascript("window.dispatchEvent(new Event('resize'))", null)
        }, 100)
    }

    /** Abstand links/rechts wegen Kamera-Loch (in CSS-Pixeln der Oberfläche) */
    @Volatile private var safeInsetsJson = "{\"l\":0,\"r\":0}"

    private fun updateSafeInsets() {
        try {
            if (Build.VERSION.SDK_INT < 28) return
            val cut = webView.rootWindowInsets?.displayCutout
            val d = resources.displayMetrics.density
            val l = ((cut?.safeInsetLeft ?: 0) / d).toInt()
            val r = ((cut?.safeInsetRight ?: 0) / d).toInt()
            safeInsetsJson = "{\"l\":$l,\"r\":$r}"
        } catch (e: Throwable) { }
    }

    // ---------- Tasten der Fernbedienung ----------

    private val keyMap = mapOf(
        KeyEvent.KEYCODE_BACK to 10009,
        KeyEvent.KEYCODE_ESCAPE to 10009,
        KeyEvent.KEYCODE_DPAD_CENTER to 13,
        KeyEvent.KEYCODE_ENTER to 13,
        KeyEvent.KEYCODE_NUMPAD_ENTER to 13,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to 10252,
        KeyEvent.KEYCODE_HEADSETHOOK to 10252,
        KeyEvent.KEYCODE_MEDIA_PLAY to 415,
        KeyEvent.KEYCODE_MEDIA_PAUSE to 19,
        KeyEvent.KEYCODE_MEDIA_STOP to 413,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD to 417,
        KeyEvent.KEYCODE_MEDIA_REWIND to 412,
        KeyEvent.KEYCODE_CHANNEL_UP to 427,
        KeyEvent.KEYCODE_PAGE_UP to 427,
        KeyEvent.KEYCODE_CHANNEL_DOWN to 428,
        KeyEvent.KEYCODE_PAGE_DOWN to 428,
        KeyEvent.KEYCODE_PROG_RED to 403,
        KeyEvent.KEYCODE_PROG_GREEN to 404,
        KeyEvent.KEYCODE_PROG_YELLOW to 405,
        KeyEvent.KEYCODE_PROG_BLUE to 406,
        KeyEvent.KEYCODE_MENU to 405          // Menü-Taste (z. B. Fire TV ≡) = Favorit
    )

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!uiReady) return super.dispatchKeyEvent(event)
        if (handleVolumeKey(event)) return true
        val code = keyMap[event.keyCode]
        if (code != null) {
            // Ist die Bildschirmtastatur offen, darf sie Zurück/Enter selbst verarbeiten
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            val keyboardOpen = imm.isAcceptingText && (event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (!keyboardOpen) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    sendKey(code, event.repeatCount > 0)
                } else if (event.action == KeyEvent.ACTION_UP && code == 13) {
                    // Loslassen von OK melden (für „lange drücken = Favorit“)
                    webView.evaluateJavascript("window.__androidKeyUp && window.__androidKeyUp(13)", null)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Wird für ältere Geräte und die Zurück-Geste gebraucht")
    override fun onBackPressed() {
        if (!uiReady) { super.onBackPressed(); return }
        sendKey(10009)
    }

    /**
     * Laut/Leiser selbst regeln und den eigenen Gold-Balken zeigen statt des System-Balkens.
     * Kommt die Taste gar nicht in der App an (Fernbedienung steuert den Fernseher direkt per IR/CEC)
     * oder ist die Lautstärke fest (HDMI), bleibt alles wie vorher beim System.
     */
    private fun handleVolumeKey(event: KeyEvent): Boolean {
        val key = event.keyCode
        if (key != KeyEvent.KEYCODE_VOLUME_UP && key != KeyEvent.KEYCODE_VOLUME_DOWN && key != KeyEvent.KEYCODE_VOLUME_MUTE) return false
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            if (am.isVolumeFixed) return false
            if (event.action == KeyEvent.ACTION_DOWN) {
                val stream = android.media.AudioManager.STREAM_MUSIC
                when (key) {
                    KeyEvent.KEYCODE_VOLUME_UP -> am.adjustStreamVolume(stream, android.media.AudioManager.ADJUST_RAISE, 0)
                    KeyEvent.KEYCODE_VOLUME_DOWN -> am.adjustStreamVolume(stream, android.media.AudioManager.ADJUST_LOWER, 0)
                    else -> if (event.repeatCount == 0) am.adjustStreamVolume(stream, android.media.AudioManager.ADJUST_TOGGLE_MUTE, 0)
                }
                val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
                val cur = am.getStreamVolume(stream)
                val muted = if (Build.VERSION.SDK_INT >= 23) am.isStreamMute(stream) else cur == 0
                webView.evaluateJavascript("window.__androidVolume && window.__androidVolume($cur, $max, $muted)", null)
            }
            true
        } catch (e: Throwable) { false }
    }

    private var lastKeyAt = 0L
    private fun sendKey(code: Int, repeat: Boolean = false) {
        if (!uiReady) return
        val now = System.currentTimeMillis()
        val idle = if (lastKeyAt == 0L) 0L else now - lastKeyAt
        lastKeyAt = now
        webView.evaluateJavascript("window.__androidKey && window.__androidKey($code, $repeat, $now, $idle)", null)
    }

    // ---------- Lebenszyklus ----------

    /** Support-Chat im Hintergrund eingeschaltet? (merkt sich die App, sobald die Oberfläche ihn einrichtet) */
    private fun chatPushOn() = getSharedPreferences("imptv_native", Context.MODE_PRIVATE).getBoolean("chatPush", false)

    /** Benachrichtigung „Neue Nachricht vom Support“ angetippt: Chat öffnen */
    @Volatile private var openChatPending = false

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(ChatPush.EXTRA_OPEN_CHAT, false)) {
            intent.removeExtra(ChatPush.EXTRA_OPEN_CHAT)
            if (uiReady) webView.evaluateJavascript("window.__openChat ? window.__openChat() : 0", null) else openChatPending = true
        }
    }

    /** App gerade sichtbar? (für den Bericht, falls das System die Oberfläche beendet) */
    @Volatile private var inFront = false

    override fun onStart() {
        super.onStart()
        inFront = true
        if (chatPushOn()) ChatPush.visible(this, true)
        hideSystemBars()
        if (!uiReady) return
        webView.onResume()
        webView.evaluateJavascript("window.__androidLifecycle && window.__androidLifecycle('visible')", null)
        try { multi?.resume() } catch (e: Throwable) { }
    }

    /** Das System braucht Speicher: der Oberfläche Bescheid geben, damit sie Zwischenspeicher freigibt */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        try { if (uiReady) webView.evaluateJavascript("window.__androidTrim && window.__androidTrim($level)", null) } catch (e: Throwable) { }
    }

    override fun onStop() {
        inFront = false
        if (chatPushOn()) ChatPush.visible(this, false)
        if (!uiReady) { super.onStop(); return }
        webView.evaluateJavascript("window.__androidLifecycle && window.__androidLifecycle('hidden')", null)
        player.pause()
        if (useVlc) vlc.pause()
        try { multi?.pause() } catch (e: Throwable) { }
        webView.onPause()
        super.onStop()
    }

    // ---------- Externer Player (VLC, MX Player …) kommt zurück ----------

    @Deprecated("Einfachster Weg, die Position vom externen Player zurückzubekommen")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == ImperumOVpn.REQUEST) {
            try { ImperumOVpn.onPermission(this, resultCode == RESULT_OK) } catch (e: Throwable) { }
            return
        }
        if (requestCode != REQ_EXTERNAL || !uiReady) return
        val extras = data?.extras
        fun num(vararg keys: String): Long {
            for (k in keys) {
                val v = try { extras?.get(k) } catch (e: Exception) { null }
                if (v is Number) return v.toLong()
            }
            return -1L
        }
        val pos = num("extra_position", "position")
        val dur = num("extra_duration", "duration")
        val done = data?.getStringExtra("end_by") == "playback_completion"
        webView.evaluateJavascript("window.__androidExternal && window.__androidExternal($pos, $dur, $done)", null)
    }

    // ---------- Update aus der App heraus ----------

    // ---------- Programm (EPG): einmal am Tag komplett laden und auf dem Gerät speichern ----------
    // Format der Datei: 1. Zeile Infos (JSON), danach je Sender eine Zeile  epg-id <TAB> [[start,ende,"Titel","Text"],…]

    @Volatile private var epgMap: HashMap<String, String> = HashMap()
    @Volatile private var epgMeta: String = "{}"
    @Volatile private var epgBusy = false
    private val epgFile: File get() = File(filesDir, "epg.txt")

    private class Prog(val start: Long, val stop: Long, val title: String, val desc: String)

    /** Gespeichertes Programm beim Start einlesen (im Hintergrund) */
    private fun epgLoadSaved() {
        Thread {
            try {
                val f = epgFile
                if (!f.exists()) return@Thread
                val map = HashMap<String, String>()
                var meta = "{}"
                f.bufferedReader().useLines { lines ->
                    var first = true
                    for (line in lines) {
                        if (first) { meta = line; first = false; continue }
                        val tab = line.indexOf('\t')
                        if (tab > 0) map[line.substring(0, tab)] = line.substring(tab + 1)
                    }
                }
                epgMap = map
                epgMeta = meta
            } catch (e: Throwable) { }
        }.start()
    }

    private fun emitEpg(state: String, info: String) {
        handler.post {
            if (uiReady) webView.evaluateJavascript("window.__androidEpg && window.__androidEpg(${JSONObject.quote(state)}, $info)", null)
        }
    }

    /** XMLTV-Zeit "20261030170000 +0100" in Millisekunden */
    private val XMLTV_OFF = Regex("([+-])(\\d{2}):?(\\d{2})")
    /** cal: wiederverwendbarer UTC-Kalender (pro Download-Thread einer – Calendar ist nicht threadsicher) */
    private fun xmltvTime(v: String?, reuse: java.util.Calendar? = null): Long {
        if (v == null || v.length < 14) return 0L
        return try {
            val cal = reuse ?: java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
            cal.clear()
            cal.set(v.substring(0, 4).toInt(), v.substring(4, 6).toInt() - 1, v.substring(6, 8).toInt(),
                v.substring(8, 10).toInt(), v.substring(10, 12).toInt(), v.substring(12, 14).toInt())
            var ms = cal.timeInMillis
            val m = XMLTV_OFF.find(v.substring(14))
            if (m != null) {
                val sign = if (m.groupValues[1] == "-") -1 else 1
                val off = (m.groupValues[2].toInt() * 60 + m.groupValues[3].toInt()) * 60_000L
                ms -= sign * off
            }
            ms
        } catch (e: Throwable) { 0L }
    }

    /** XMLTV laden, nur die nächsten 36 Stunden der eigenen Sender behalten, als Datei speichern */
    private fun epgDownload(address: String, account: String, wanted: Set<String>) {
        val off = clockOff                                   // Uhr des Geräts geht falsch: mit der richtigen Zeit filtern (wie die Oberfläche)
        if (epgBusy) return
        epgBusy = true
        Thread {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                val now = System.currentTimeMillis() + off
                val from = now - 3 * 3600_000L
                val until = now + 36 * 3600_000L
                var conn = URL(address).openConnection() as HttpURLConnection
                var redirects = 0
                while (true) {
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 20_000
                    conn.readTimeout = 90_000
                    conn.setRequestProperty("User-Agent", "ImperumTV/1.0 (Android)")
                    val code = conn.responseCode
                    if (code in 300..399 && redirects < 5) {
                        val next = URL(conn.url, conn.getHeaderField("Location") ?: throw Exception("Weiterleitung ohne Ziel"))
                        conn.disconnect(); conn = next.openConnection() as HttpURLConnection; redirects++; continue
                    }
                    if (code != 200) throw Exception("HTTP $code")
                    break
                }
                val progs = HashMap<String, ArrayList<Prog>>()
                val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
                var count = 0
                val counter = object : java.io.FilterInputStream(conn.inputStream) {
                    var bytes = 0L
                    var lastMb = 0L
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        // Ruhe im Vollbild: Programm nur gebremst laden (Verbindung bleibt offen), damit das Bild Vorrang hat
                        if (quiet) try { Thread.sleep(40) } catch (e: InterruptedException) { }
                        val n = super.read(b, off, len)
                        if (n > 0) {
                            bytes += n
                            val mb = bytes / (1024 * 1024)
                            if (mb >= lastMb + 5) { lastMb = mb; emitEpg("progress", "{\"mb\":$mb}") }
                        }
                        return n
                    }
                }
                counter.use { input ->
                    val parser = android.util.Xml.newPullParser()
                    parser.setInput(input, null)
                    var ev = parser.eventType
                    var chan: String? = null
                    var start = 0L
                    var stop = 0L
                    var title = ""
                    var desc = ""
                    var keep = false
                    while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                        if (ev == org.xmlpull.v1.XmlPullParser.START_TAG) {
                            when (parser.name) {
                                "programme" -> {
                                    chan = parser.getAttributeValue(null, "channel")
                                    title = ""; desc = ""
                                    // Erst den Sender prüfen: Zeiten nur für Sender umrechnen, die gebraucht werden
                                    if (chan != null && (wanted.isEmpty() || wanted.contains(chan))) {
                                        start = xmltvTime(parser.getAttributeValue(null, "start"), cal)
                                        stop = xmltvTime(parser.getAttributeValue(null, "stop"), cal)
                                        keep = stop > from && start < until && start > 0
                                    } else keep = false
                                }
                                "title" -> if (keep && title.isEmpty()) title = parser.nextText().trim()
                                "desc" -> if (keep && desc.isEmpty()) desc = parser.nextText().trim().take(400)
                            }
                        } else if (ev == org.xmlpull.v1.XmlPullParser.END_TAG && parser.name == "programme") {
                            if (keep && title.isNotEmpty() && chan != null) {
                                progs.getOrPut(chan) { ArrayList() }.add(Prog(start, stop, title, desc))
                                count++
                            }
                            keep = false
                        }
                        ev = parser.next()
                    }
                }
                conn.disconnect()
                if (count == 0) throw Exception("Anbieter liefert kein Programm")
                val map = HashMap<String, String>()
                // Sender für Sender umwandeln und die fertigen Rohdaten gleich freigeben (nicht beides zugleich im Speicher)
                val iter = progs.entries.iterator()
                while (iter.hasNext()) {
                    val (id, list) = iter.next()
                    list.sortBy { p -> p.start }
                    val arr = JSONArray()
                    for (p in list) arr.put(JSONArray().put(p.start).put(p.stop).put(p.title).put(p.desc))
                    map[id] = arr.toString()
                    iter.remove()
                }
                val meta = JSONObject().put("at", now).put("account", account).put("channels", map.size).put("count", count).toString()
                val tmp = File(filesDir, "epg.tmp")
                tmp.bufferedWriter().use { w ->
                    w.write(meta); w.write("\n")
                    for ((id, json) in map) {
                        if (id.contains('\t') || id.contains('\n')) continue
                        w.write(id); w.write("\t"); w.write(json); w.write("\n")
                    }
                }
                if (!tmp.renameTo(epgFile)) { epgFile.delete(); tmp.renameTo(epgFile) }
                epgMap = map
                epgMeta = meta
                emitEpg("done", meta)
            } catch (e: Throwable) {
                emitEpg("error", JSONObject().put("message", (e.message ?: e.javaClass.simpleName)).toString())
            } finally {
                epgBusy = false
            }
        }.start()
    }

    private fun emitUpdate(state: String, pct: Int, msg: String = "") {
        handler.post {
            webView.evaluateJavascript(
                "window.__androidUpdate && window.__androidUpdate(${JSONObject.quote(state)}, $pct, ${JSONObject.quote(msg)})", null
            )
        }
    }

    /** Ordner für die heruntergeladene APK (ab Android 7 über FileProvider, davor muss der Installer sie lesen können) */
    private fun updateDir(): File {
        val base = if (Build.VERSION.SDK_INT >= 24) cacheDir else (externalCacheDir ?: cacheDir)
        return File(base, "updates").apply { mkdirs() }
    }

    private fun installApk(file: File) {
        try {
            val uri = if (Build.VERSION.SDK_INT >= 24) {
                FileProvider.getUriForFile(this, "$packageName.updates", file)
            } else {
                file.setReadable(true, false)
                Uri.fromFile(file)
            }
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            emitUpdate("installing", 100)
        } catch (e: Exception) {
            emitUpdate("error", 0, e.message ?: "Installation ließ sich nicht starten")
        }
    }

    private fun downloadApk(address: String) {
        Thread {
            try {
                val file = File(updateDir(), "ImperumTV.apk")
                if (file.exists()) file.delete()
                var conn = URL(address).openConnection() as HttpURLConnection
                var redirects = 0
                while (true) {
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 30_000
                    conn.setRequestProperty("User-Agent", "ImperumTV-Update")
                    val code = conn.responseCode
                    if (code in 300..399 && redirects < 8) {
                        val location = conn.getHeaderField("Location") ?: throw Exception("Weiterleitung ohne Ziel")
                        val next = URL(conn.url, location)
                        conn.disconnect()
                        conn = next.openConnection() as HttpURLConnection
                        redirects++
                        continue
                    }
                    if (code != 200) throw Exception("Server antwortet mit HTTP $code")
                    break
                }
                val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                var done = 0L
                var last = -1
                conn.inputStream.use { input ->
                    FileOutputStream(file).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val pct = (done * 100 / total).toInt()
                                if (pct != last) {
                                    last = pct
                                    emitUpdate("progress", pct)
                                }
                            }
                        }
                    }
                }
                conn.disconnect()
                if (done < 100_000) throw Exception("Die Datei ist unvollständig")
                handler.post { installApk(file) }
            } catch (e: Exception) {
                emitUpdate("error", 0, e.message ?: "Download fehlgeschlagen")
            }
        }.start()
    }

    // ---------- Absturz-Bericht ----------
    private fun installCrashReporter() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is CrashCatcher) return
        Thread.setDefaultUncaughtExceptionHandler(CrashCatcher(applicationContext, previous))
    }

    private class CrashCatcher(val ctx: Context, val previous: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            try {
                val sw = java.io.StringWriter()
                e.printStackTrace(java.io.PrintWriter(sw))
                val lines = sw.toString().lines().filter { it.isNotBlank() }.take(14).joinToString("\n")
                val text = "Absturz (${t.name}):\n$lines"
                ctx.getSharedPreferences("imptv_native", Context.MODE_PRIVATE).edit()
                    .putString("crashReport", text)
                    .putLong("crashReportAt", System.currentTimeMillis())
                    .putString("crashSend", text)                  // wird beim nächsten Start an die Website geschickt
                    .putLong("crashSendAt", System.currentTimeMillis())
                    .commit()
            } catch (x: Throwable) { }
            previous?.uncaughtException(t, e)
        }
    }

    /** Abweichung der Geräte-Uhr in ms (von der Oberfläche gemeldet, siehe TimeFix in app.js) */
    @Volatile private var clockOff = 0L
    /** Verschiebung des Anbieter-Programms in ms (siehe EpgShift in app.js) */
    @Volatile private var epgShift = 0L

    private fun saveCrashReport(text: String) {
        getSharedPreferences("imptv_native", Context.MODE_PRIVATE).edit()
            .putString("crashReport", text).putLong("crashReportAt", System.currentTimeMillis())
            .putString("crashSend", text).putLong("crashSendAt", System.currentTimeMillis())
            .commit()
    }

    /** Bericht vom letzten Absturz (nur wenn jünger als 30 Minuten) – wird danach gelöscht */
    private fun takeCrashReport(): String? {
        val prefs = getSharedPreferences("imptv_native", Context.MODE_PRIVATE)
        val text = prefs.getString("crashReport", null) ?: return null
        val at = prefs.getLong("crashReportAt", 0L)
        prefs.edit().remove("crashReport").remove("crashReportAt").apply()
        return if (System.currentTimeMillis() - at < 30 * 60_000) text else null
    }

    private fun webViewVersion(): String = try {
        if (Build.VERSION.SDK_INT >= 26) WebView.getCurrentWebViewPackage()?.let { it.packageName + " " + it.versionName } ?: "?" else "?"
    } catch (e: Throwable) { "?" }

    private fun showCrashReport(text: String, then: () -> Unit) {
        try {
            android.app.AlertDialog.Builder(this)
                .setTitle("ImperumTV – Fehlerbericht")
                .setMessage(text + "\n\nAndroid " + Build.VERSION.RELEASE + " · " + Build.MODEL + "\nBitte abfotografieren und schicken.")
                .setCancelable(false)
                .setPositiveButton("Weiter") { _, _ -> then() }
                .show()
        } catch (e: Throwable) { then() }
    }

    /** Eigener Rückruf für OpenVPN – beim Beenden nur diesen entfernen (eine neue Activity setzt ihren eigenen) */
    private var ovpnListener: ((String, String) -> Unit)? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { if (ImperumOVpn.listener === ovpnListener) ImperumOVpn.listener = null } catch (e: Throwable) { }
        ovpnListener = null
        try { displayListener?.let { (getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager).unregisterDisplayListener(it) } } catch (e: Throwable) { }
        displayListener = null
        try { SyncTap.stop() } catch (e: Throwable) { }   // „Gemeinsam schauen“: Lesethread und Vorrat freigeben
        try { mediaSession?.release() } catch (e: Throwable) { }
        try { unregisterReceiver(hdmiReceiver) } catch (e: Throwable) { }
        try { netCb?.let { (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).unregisterNetworkCallback(it) } } catch (e: Throwable) { }
        try { if (::player.isInitialized) player.release() } catch (e: Throwable) { }
        try { if (::vlc.isInitialized) vlc.release() } catch (e: Throwable) { }
        try { multi?.closeAll() } catch (e: Throwable) { }
        try { webView.destroy() } catch (e: Throwable) { }
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        @Suppress("DEPRECATION")
        val legacy = (View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        try {
            // Fensterinhalt sicher anlegen, bevor nach dem Controller gefragt wird
            val decor = window.decorView
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
                val controller = decor.windowInsetsController
                if (controller != null) {
                    controller.hide(WindowInsets.Type.systemBars())
                    controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                } else {
                    @Suppress("DEPRECATION")
                    decor.systemUiVisibility = legacy
                }
            } else {
                @Suppress("DEPRECATION")
                decor.systemUiVisibility = legacy
            }
        } catch (e: Throwable) {
            // Manche Fire-OS-Versionen: alte Methode, und wenn auch die nicht geht, eben nicht ausblenden
            try {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = legacy
            } catch (x: Throwable) { }
        }
    }

    // ---------- Hilfen für den Player ----------

    private fun updateCache() {
        if (useVlc && ::vlc.isInitialized) {
            cachedPlaying = vlc.isPlaying()
            cachedPosition = vlc.position()
            cachedDuration = vlc.duration()
            cachedLiveSeekable = false
            trackBehind(vlc.playingNow(), (cachedPosition * 1000).toLong())
            return
        }
        cachedPlaying = player.playWhenReady && player.playbackState != Player.STATE_ENDED &&
            player.playbackState != Player.STATE_IDLE
        cachedPosition = player.currentPosition / 1000.0
        val d = player.duration
        cachedDuration = if (d == C.TIME_UNSET || d <= 0 || player.isCurrentMediaItemLive) 0.0 else d / 1000.0
        cachedLiveSeekable = player.isCurrentMediaItemLive && player.isCurrentMediaItemSeekable
        if (ptsProbe) {
            cachedPtsMs = try {
                val off = tsAdjuster?.timestampOffsetUs ?: C.TIME_UNSET
                if (off == C.TIME_UNSET || player.playbackState == Player.STATE_IDLE) -1.0
                else (player.currentPosition * 1000L - off) / 1000.0
            } catch (e: Throwable) { -1.0 }
            cachedPtsAt = android.os.SystemClock.elapsedRealtime()
            cachedPtsRunning = try { player.isPlaying } catch (e: Throwable) { false }
            cachedBufMs = try { (player.bufferedPosition - player.currentPosition).toDouble() } catch (e: Throwable) { -1.0 }
        }
        trackBehind(player.isPlaying || player.playbackState == Player.STATE_BUFFERING, player.currentPosition)
    }

    // ---------- Rückstand zum Live-Bild ----------
    // Seit dem Start vergangene Zeit minus abgespielte Zeit: jeder Hänger (Nachladen) lässt den Sender weiter
    // hinter das echte Live-Bild rutschen. Springt die Position zurück (Sender neu geöffnet), beginnt die Messung neu.
    @Volatile private var cachedBehind = 0L
    // Sync-Messung (Test)
    @Volatile private var ptsProbe = false
    @Volatile private var tsAdjuster: androidx.media3.common.util.TimestampAdjuster? = null
    @Volatile private var cachedPtsMs = -1.0
    @Volatile private var cachedPtsAt = 0L
    @Volatile private var cachedPtsRunning = false
    @Volatile private var cachedBufMs = -1.0
    @Volatile private var cachedLiveSeekable = false
    private var behindWall = 0L
    private var behindPos = 0L

    private fun trackBehind(running: Boolean, posMs: Long) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (behindWall != 0L && posMs < behindPos - 1_000) behindWall = 0L          // neu geöffnet
        if (behindWall == 0L) {
            cachedBehind = 0L
            if (running && posMs > 0) { behindWall = now; behindPos = posMs }
            return
        }
        cachedBehind = ((now - behindWall) - (posMs - behindPos)).coerceAtLeast(0L)
    }

    // ---------- Poster verkleinern und auf dem Gerät aufheben ----------
    // Anbieter liefern Poster oft in voller Größe (1000–2000 px). Angezeigt werden ~200 px.
    // Hier wird jedes Bild einmal geladen, klein gerechnet und als kleines JPEG im Zwischenspeicher abgelegt.

    private val thumbDir: File by lazy { File(cacheDir, "thumbs").apply { mkdirs() } }

    // ---------- Anfragen an den IPTV-Server (Xtream) ----------

    private val apiAgents: List<String> by lazy {
        listOf("ImperumTV/1.0 (Linux; Android " + Build.VERSION.RELEASE + ")", "okhttp/4.12.0", "VLC/3.0.20 LibVLC/3.0.20")
    }

    private fun isProviderApi(request: WebResourceRequest): Boolean {
        if (request.method != "GET") return false
        val uri = request.url
        val scheme = uri.scheme ?: return false
        if (scheme != "http" && scheme != "https") return false
        val path = (uri.path ?: "").lowercase()
        return path.endsWith("/player_api.php") || path.endsWith("/get.php") || path.endsWith("/xmltv.php") || path.endsWith("/panel_api.php")
    }

    /** Stellt die Anfrage selbst. Lehnt der Server mit 403 ab, wird es mit einer anderen Kennung erneut versucht;
     *  die passende Kennung wird pro Server gemerkt und auch für den Player benutzt. */
    private fun providerResponse(address: String): WebResourceResponse? {
        val host = Uri.parse(address).host ?: return null
        val prefs = getSharedPreferences("api_agents", MODE_PRIVATE)
        val known = prefs.getString(host, null)
        val order = if (known != null) listOf(known) + apiAgents.filter { it != known } else apiAgents
        var last: WebResourceResponse? = null
        for ((i, agent) in order.withIndex()) {
            val res = providerFetch(address, agent) ?: return last
            val (code, conn) = res
            if (code == 403 && i < order.size - 1) {
                try { conn.errorStream?.close() } catch (e: Throwable) { }
                conn.disconnect()
                continue
            }
            if (code in 200..299) {
                if (agent != known) prefs.edit().putString(host, agent).apply()
                if (agent != apiAgents[0]) { try { httpFactory.setUserAgent(agent) } catch (e: Throwable) { } }
            }
            val type = (conn.contentType ?: "application/json").substringBefore(';').trim().ifEmpty { "application/json" }
            val charset = Regex("charset=([^;]+)", RegexOption.IGNORE_CASE).find(conn.contentType ?: "")?.groupValues?.get(1)?.trim() ?: "utf-8"
            val body = try { if (code >= 400) conn.errorStream else conn.inputStream } catch (e: Throwable) { conn.errorStream }
            val reason = conn.responseMessage?.takeIf { it.isNotBlank() } ?: (if (code in 200..299) "OK" else "Error")
            val headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store")
            val status = if (code in 300..399 || code < 100 || code > 599) 502 else code
            last = WebResourceResponse(type, charset, status, reason, headers, body ?: java.io.ByteArrayInputStream(ByteArray(0)))
            return last
        }
        return last
    }

    private fun plainResponse(code: Int, text: String): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", code, if (code in 200..299) "OK" else "Error",
            mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store"),
            java.io.ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))

    /** Große Liste (Sender/Filme/Serien) beim Anbieter holen und hier gekürzt umrechnen, siehe ListMapper.
     *  599 = bitte auf den alten Weg ausweichen (die Oberfläche lädt dann selbst). */
    private fun listResponse(uri: Uri): WebResourceResponse {
        val src = uri.getQueryParameter("u") ?: return plainResponse(400, "Adresse fehlt")
        // Einfache M3U/M3U8-Liste: nur durchreichen (am Browser vorbei, sonst sperrt CORS fremde Server)
        if (uri.path == "/raw") {
            val scheme = Uri.parse(src).scheme ?: ""
            if (scheme != "http" && scheme != "https") return plainResponse(400, "Ungültige Adresse")
            return (try { providerResponse(src) } catch (e: Throwable) { null })
                ?: plainResponse(502, "Die Liste ist nicht erreichbar. Prüfe den Link und die Internetverbindung.")
        }
        val kind = uri.getQueryParameter("kind") ?: "live"
        val res = (try { providerResponse(src) } catch (e: Throwable) { null })
            ?: return plainResponse(502, "Der Server ist nicht erreichbar. Prüfe die Adresse und die Internetverbindung.")
        val body = res.data ?: return plainResponse(599, "")
        if (res.statusCode !in 200..299) return res
        return try {
            val data = ListMapper.map(body, res.encoding ?: "utf-8", kind)
            WebResourceResponse("application/x-ndjson", "utf-8", 200, "OK",
                mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store"), data)
        } catch (e: OutOfMemoryError) {
            // Zu wenig Speicher: eigene Meldung (507). Die Oberfläche behält dann die bisherige Liste und holt NICHT
            // die noch größere Originalliste (599 = „bitte auf den alten Weg ausweichen“ nur bei Formatfehlern)
            plainResponse(507, "")
        } catch (e: Throwable) {
            plainResponse(599, "")
        } finally {
            try { body.close() } catch (e: Throwable) { }
        }
    }

    private val marks = Regex("\\p{M}+")
    private fun foldText(s: String): String =
        java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(marks, "").replace("ß", "ss")

    /** Ganzes Wort enthalten? (verhindert z. B. „roma“ in „romantik“) */
    private fun hasWord(text: String, w: String): Boolean {
        var i = text.indexOf(w)
        while (i >= 0) {
            val before = if (i > 0) text[i - 1] else ' '
            val after = if (i + w.length < text.length) text[i + w.length] else ' '
            if (!before.isLetterOrDigit() && !after.isLetterOrDigit()) return true
            i = text.indexOf(w, i + 1)
        }
        return false
    }

    private class FbQuery(val key: String, val words: List<String>, val t: Long) { val hits = ArrayList<LongArray>(); val titles = ArrayList<String>(); val ids = ArrayList<String>() }

    private fun epgSearchRun(map: Map<String, String>, query: String, out: JSONObject) {
        val q = JSONArray(query)
        val qs = ArrayList<FbQuery>()
        for (i in 0 until q.length()) {
            val o = q.getJSONObject(i)
            val w = o.getJSONArray("w")
            val words = (0 until w.length()).map { w.getString(it) }.filter { it.length >= 3 }
            if (words.isNotEmpty()) qs.add(FbQuery(o.getString("k"), words, o.getLong("t")))
        }
        if (qs.isEmpty()) return
        val allWords = qs.flatMap { it.words }.toSet()
        val minT = qs.minOf { it.t } - 3 * 3600_000L
        val maxT = qs.maxOf { it.t } + 3 * 3600_000L
        for ((id, raw) in map) {
            val folded = foldText(raw)
            if (allWords.none { folded.contains(it) }) continue
            val list = try { JSONArray(raw) } catch (e: Throwable) { continue }
            for (j in 0 until list.length()) {
                val e = list.optJSONArray(j) ?: continue
                val start = e.optLong(0); val end = e.optLong(1)
                if (end < minT || start > maxT) continue
                val titleRaw = e.optString(2)
                val title = foldText(titleRaw); val desc = foldText(e.optString(3))
                for (fq in qs) {
                    val near = Math.abs(start - fq.t) <= 45 * 60_000L || (start <= fq.t + 10 * 60_000L && end >= fq.t + 30 * 60_000L)
                    if (!near) continue
                    var score = 0
                    for (w in fq.words) { if (hasWord(title, w)) score += 2 else if (hasWord(desc, w)) score += 1 }
                    if (score == 0) continue
                    fq.hits.add(longArrayOf(score.toLong(), start, end, Math.abs(start - fq.t)))
                    fq.titles.add(titleRaw); fq.ids.add(id)
                }
            }
        }
        for (fq in qs) {
            if (fq.hits.isEmpty()) continue
            val order = fq.hits.indices.sortedWith(compareBy<Int>({ -fq.hits[it][0] }, { fq.hits[it][3] }))
            val arr = JSONArray()
            val seen = HashSet<String>()
            for (i in order) {
                if (!seen.add(fq.ids[i])) continue
                arr.put(JSONArray().put(fq.ids[i]).put(fq.hits[i][0]).put(fq.hits[i][1]).put(fq.hits[i][2]).put(fq.titles[i]))
                if (arr.length() >= 4) break
            }
            out.put(fq.key, arr)
        }
    }

    /** GET mit Weiterleitungen (auch http ↔ https). null = Server nicht erreichbar. */
    private fun providerFetch(address: String, agent: String): Pair<Int, HttpURLConnection>? {
        var url = URL(address)
        var redirects = 0
        while (true) {
            val conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("User-Agent", agent)
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Connection", "keep-alive")
            val code = try { conn.responseCode } catch (e: Throwable) { conn.disconnect(); return null }
            if (code in 300..399 && redirects < 5) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return null
                url = URL(url, loc)
                redirects++
                continue
            }
            return Pair(code, conn)
        }
    }

    /** Datei der Oberfläche: Live-Update (falls aktiv) oder die eingebaute aus der App */
    private fun uiResponse(uri: android.net.Uri): WebResourceResponse? {
        val path = (uri.path ?: "").trimStart('/')
        if (path.isEmpty() || path.contains("..")) return null
        val mime = when {
            path.endsWith(".js") -> "application/javascript"
            path.endsWith(".css") -> "text/css"
            path.endsWith(".png") -> "image/png"
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            path.endsWith(".svg") -> "image/svg+xml"
            path.endsWith(".json") -> "application/json"
            else -> "application/octet-stream"
        }
        return try {
            val live = when (path) { "js/app.js" -> LiveUpdate.file; "css/style.css" -> LiveUpdate.css; else -> null }
            val ins = if (live != null) java.io.FileInputStream(live) else assets.open("www/$path")
            val r = WebResourceResponse(mime, if (mime.startsWith("image/")) null else "utf-8", ins)
            r.responseHeaders = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store")
            r
        } catch (e: Throwable) { null }
    }

    // Gleiche Bilder nur einmal gleichzeitig laden (zwei Poster mit demselben Bild → ein Download)
    private val thumbLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    // Dekodieren braucht kurz viel Speicher: auf schwachen Geräten höchstens 2 gleichzeitig (Laden bleibt parallel)
    private val thumbDecode: java.util.concurrent.Semaphore by lazy {
        val weak = try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
            am.isLowRamDevice || mi.totalMem < 2_000L * 1024 * 1024
        } catch (e: Throwable) { true }
        java.util.concurrent.Semaphore(if (weak) 2 else 4)
    }

    private fun thumbResponse(uri: Uri): WebResourceResponse {
        val src = uri.getQueryParameter("u")
        val width = (uri.getQueryParameter("w")?.toIntOrNull() ?: 260).coerceIn(80, 1280)
        // Senderlogos: durchsichtig lassen (PNG), sonst JPEG
        val png = uri.getQueryParameter("f") == "png"
        if (src.isNullOrBlank()) return notFound()
        val name = Integer.toHexString(src.hashCode()) + "_" + Integer.toHexString(src.length) + "_" + width + (if (png) ".png" else ".jpg")
        val file = File(thumbDir, name)
        try {
            if (!file.exists() || file.length() == 0L) {
                val lock = thumbLocks.getOrPut(name) { Any() }
                try {
                    synchronized(lock) {
                        if (!file.exists() || file.length() == 0L) makeThumb(src, width, png, file)
                    }
                } finally { thumbLocks.remove(name, lock) }
            }
            if (!file.exists() || file.length() == 0L) return notFound()
            val headers = mapOf("Cache-Control" to "max-age=2592000", "Access-Control-Allow-Origin" to "*")
            return WebResourceResponse(if (png) "image/png" else "image/jpeg", null, 200, "OK", headers, file.inputStream())
        } catch (e: Throwable) {
            return notFound()
        }
    }

    /** Bild laden (in eine Datei, nicht in den Arbeitsspeicher), klein rechnen und als kleines Bild ablegen */
    private fun makeThumb(src: String, width: Int, png: Boolean, file: File) {
        val tag = Thread.currentThread().id
        val raw = File(thumbDir, file.name + ".dl" + tag)
        val tmp = File(thumbDir, file.name + ".tmp" + tag)
        try {
            if (!downloadTo(src, raw)) return
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(raw.path, bounds)
            val w = bounds.outWidth; val h = bounds.outHeight
            if (w <= 0 || h <= 0 || w > 20_000 || h > 20_000) return
            var sample = 1
            while (w / (sample * 2) >= width) sample *= 2
            // Auch die Höhe zählt (sehr hohe Bilder): dekodiert höchstens ~4 Millionen Pixel
            while ((w.toLong() / sample) * (h.toLong() / sample) > 4_000_000L) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = if (png) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
            }
            thumbDecode.acquire()
            try {
                val decoded = BitmapFactory.decodeFile(raw.path, opts) ?: return
                val scaled = if (decoded.width > width * 5 / 4) {
                    Bitmap.createScaledBitmap(decoded, width, (decoded.height.toLong() * width / decoded.width).toInt().coerceAtLeast(1), true)
                } else decoded
                FileOutputStream(tmp).use { if (png) scaled.compress(Bitmap.CompressFormat.PNG, 100, it) else scaled.compress(Bitmap.CompressFormat.JPEG, 82, it) }
                if (scaled !== decoded) scaled.recycle()
                decoded.recycle()
            } finally { thumbDecode.release() }
            if (!tmp.renameTo(file)) tmp.delete()
        } finally {
            raw.delete()
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun notFound(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", 404, "Not Found", mapOf("Access-Control-Allow-Origin" to "*"), java.io.ByteArrayInputStream(ByteArray(0)))

    /** Bild in eine Datei laden, Weiterleitungen (auch http↔https) selbst folgen. Höchstens 15 MB –
     *  auch wenn der Server keine Größe nennt (dann wird beim Lesen mitgezählt und abgebrochen). */
    private fun downloadTo(start: String, dest: File): Boolean {
        val limit = 15_000_000L
        var url = start
        repeat(5) {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 12_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "ImperumTV/1.0 (Android)")
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val next = conn.getHeaderField("Location") ?: return false
                    url = URL(URL(url), next).toString()
                    return@repeat
                }
                if (code !in 200..299) return false
                if ((conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L) > limit) return false
                var total = 0L
                conn.inputStream.use { inp ->
                    FileOutputStream(dest).use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > limit) return false
                            out.write(buf, 0, n)
                        }
                    }
                }
                return total > 0
            } finally {
                conn.disconnect()
            }
        }
        return false
    }

    /** Zwischenspeicher klein halten (älteste Bilder zuerst weg) */
    private fun trimThumbs() {
        Thread {
            try {
                val all = thumbDir.listFiles() ?: return@Thread
                // Reste abgebrochener Downloads (App wurde mittendrin beendet) wegräumen
                val now = System.currentTimeMillis()
                val files = all.filter { f ->
                    val part = f.name.contains(".dl") || f.name.contains(".tmp")
                    if (part && now - f.lastModified() > 600_000) f.delete()   // laufende Downloads nicht anfassen
                    !part
                }
                var total = files.sumOf { it.length() }
                val limit = 120L * 1024 * 1024
                if (total <= limit) return@Thread
                for (f in files.sortedBy { it.lastModified() }) {
                    total -= f.length()
                    f.delete()
                    if (total <= limit * 3 / 4) break
                }
            } catch (e: Exception) { }
        }.start()
    }

    private fun emit(name: String, value: Any?) {
        val js = when (value) {
            null -> "null"
            is Boolean, is Number -> value.toString()
            else -> JSONObject.quote(value.toString())
        }
        handler.post {
            webView.evaluateJavascript("window.__androidPlayerEvent && window.__androidPlayerEvent('$name', $js)", null)
        }
    }

    /** Ton ließ sich nicht abspielen → Bild ohne Ton weiterlaufen lassen (einmal je Sender) */
    private var audioOffRetry = false

    private fun handleCodecError(error: PlaybackException): Boolean {
        val code = error.errorCode
        val renderer = (error as? ExoPlaybackException)?.takeIf { it.type == ExoPlaybackException.TYPE_RENDERER }
        val mime = renderer?.rendererFormat?.sampleMimeType ?: ""
        val audioProblem = mime.startsWith("audio/") || code == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
            code == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
        if (!audioProblem || audioOffRetry) return false
        audioOffRetry = true
        // Zuerst mit VLC weiter: VLC kann viele Tonformate (z. B. AAC-LATM, AC-3 auf Geräten ohne Decoder),
        // die der eingebaute Player hier nicht kann – Filme an derselben Stelle, Sender live
        if (::vlc.isInitialized && vlc.available && !useVlc && currentUrl.isNotEmpty()) {
            try {
                val url = currentUrl
                val pos = if (currentIsLive) 0.0 else (player.currentPosition.coerceAtLeast(0L) / 1000.0)
                val lp = playerView.layoutParams as? FrameLayout.LayoutParams
                useVlc = true
                SyncTap.stop()
                player.stop()
                player.clearMediaItems()
                val v = vlc.view(root)
                if (lp != null && lp.width > 4) { v.layoutParams = FrameLayout.LayoutParams(lp); v.visibility = View.VISIBLE }
                parkVideo()
                val prefs = getSharedPreferences("imptv_native", Context.MODE_PRIVATE)
                vlc.open(url, currentIsLive, prefs.getString("buffer", "normal") ?: "normal", pos)
                updateCache()
                emit("notice", "~Der Ton (${codecName(mime)}) läuft im eingebauten Player nicht – automatisch weiter mit VLC")
                return true
            } catch (e: Throwable) { useVlc = false }
        }
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        player.prepare()
        player.playWhenReady = true
        emit("notice", "Der Ton (${codecName(mime)}) läuft auf diesem Gerät nicht – das Bild läuft ohne Ton.")
        return true
    }

    /** Für Fehlermeldungen: welches Format machte Probleme (ohne Adresse/Zugangsdaten) */
    private fun formatInfo(error: PlaybackException): String {
        val f = (error as? ExoPlaybackException)?.takeIf { it.type == ExoPlaybackException.TYPE_RENDERER }?.rendererFormat
        val parts = ArrayList<String>()
        if (f != null) {
            parts.add(codecName(f.sampleMimeType ?: ""))
            if (f.width > 0) parts.add("${f.width}x${f.height}")
            if (f.frameRate > 0) parts.add("${f.frameRate.toInt()} fps")
        }
        val msg = (error.cause?.message ?: error.message ?: "").take(120)
        if (msg.isNotBlank()) parts.add(msg)
        // Programmfehler: die obersten Stellen im Code mitschicken (zeigt im Fehlerbericht, welcher Teil abstürzt)
        val where = crashFrames(error)
        if (where.isNotBlank()) parts.add("bei $where")
        return if (parts.isEmpty()) "" else " · " + parts.joinToString(" · ")
    }

    /** Bei unerwarteten Programmfehlern: die obersten 4 Stellen, z. B. "H265Reader.parse:210 < TsExtractor.read:401" */
    private fun crashFrames(error: PlaybackException): String {
        var c: Throwable? = error.cause
        if (c !is Loader.UnexpectedLoaderException && c !is RuntimeException) return ""
        while (c?.cause != null && c.cause !== c) c = c.cause
        val frames = c?.stackTrace ?: return ""
        return frames.take(4).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
    }

    private fun codecName(mime: String): String = when {
        mime.contains("hevc") || mime.contains("h265") -> "HEVC/H.265"
        mime.contains("avc") -> "H.264"
        mime.contains("mpeg2") -> "MPEG-2"
        mime.contains("av01") -> "AV1"
        mime.contains("vp9") -> "VP9"
        mime.contains("eac3") -> "Dolby Digital Plus"
        mime.contains("ac3") -> "Dolby Digital"
        mime.contains("ac4") -> "Dolby AC-4"
        mime.contains("true-hd") || mime.contains("truehd") -> "Dolby TrueHD"
        mime.contains("dts") -> "DTS"
        mime.contains("mpeg-l2") -> "MP2"
        mime.contains("opus") -> "Opus"
        mime.isEmpty() -> "unbekannt"
        else -> mime.substringAfter('/').uppercase()
    }

    private fun placeVideo(x: Double, y: Double, w: Double, h: Double) {
        placeView(playerView, x, y, w, h)
    }

    /** Bild ausblenden, OHNE die Bildfläche zu zerstören: winzig klein außerhalb des Bildschirms parken.
     *  Bei GONE/INVISIBLE wird die Fläche zerstört – manche Boxen (z. B. Amlogic/Formuler) geben den Decoder
     *  dann nicht rechtzeitig frei → „Detaching surface timed out“. */
    private fun parkVideo() {
        val lp = FrameLayout.LayoutParams(1, 1)
        lp.leftMargin = -4
        lp.topMargin = -4
        playerView.layoutParams = lp
        playerView.visibility = View.VISIBLE
    }

    // ---------- Fernhilfe: Videobild ----------
    private var frameBusy = false
    private fun frameDone(b64: String) {
        frameBusy = false
        if (uiReady) webView.evaluateJavascript("window.__helpFrame && window.__helpFrame(${JSONObject.quote(b64)})", null)
    }
    /** Sichtbare Bildfläche (ExoPlayer oder VLC) suchen – die WebView selbst nicht */
    private fun findVideoSurface(v: View): android.view.SurfaceView? {
        if (v === webView || !v.isShown || v.width <= 1 || v.height <= 1) return null
        if (v is android.view.SurfaceView) return if (v.holder.surface?.isValid == true) v else null
        if (v is ViewGroup) for (i in 0 until v.childCount) findVideoSurface(v.getChildAt(i))?.let { return it }
        return null
    }
    private fun grabVideoFrame(maxW: Int, quality: Int) {
        if (frameBusy) return
        if (Build.VERSION.SDK_INT < 24) { frameDone(""); return }
        val sv = try { findVideoSurface(root) } catch (e: Throwable) { null }
        if (sv == null) { frameDone(""); return }
        val w = minOf(maxW.coerceIn(80, 960), sv.width)
        val h = (sv.height.toLong() * w / sv.width).toInt().coerceAtLeast(1)
        val bmp = try { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) } catch (e: Throwable) { frameDone(""); return }
        frameBusy = true
        try {
            android.view.PixelCopy.request(sv, bmp, { res ->
                var out = ""
                if (res == android.view.PixelCopy.SUCCESS) {
                    try {
                        val bo = java.io.ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 85), bo)
                        out = android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP)
                    } catch (e: Throwable) { }
                }
                bmp.recycle()
                frameDone(out)
            }, handler)
        } catch (e: Throwable) { bmp.recycle(); frameDone("") }
    }

    // ---------- Schwarzbild/Standbild erkennen ----------
    private var probeBusy = false
    private var probeAt = 0L
    private var probePrev: IntArray? = null
    private fun probeDone(json: String) {
        probeBusy = false
        if (uiReady) webView.evaluateJavascript("window.__videoProbe && window.__videoProbe($json)", null)
    }
    /** 32×18 Pixel vom Video: mittlere Helligkeit, Kontrast (Streuung) und Änderung zum letzten Bild (0–255) */
    private fun probeVideo() {
        if (probeBusy && System.currentTimeMillis() - probeAt < 4000) return
        if (Build.VERSION.SDK_INT < 24) { probeDone("{\"ok\":false}"); return }
        val sv = try { findVideoSurface(root) } catch (e: Throwable) { null }
        if (sv == null) { probeDone("{\"ok\":false}"); return }
        val bmp = try { Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888) } catch (e: Throwable) { probeDone("{\"ok\":false}"); return }
        probeBusy = true; probeAt = System.currentTimeMillis()
        try {
            android.view.PixelCopy.request(sv, bmp, { res ->
                if (res != android.view.PixelCopy.SUCCESS) {
                    bmp.recycle(); probeDone("{\"ok\":false,\"err\":$res}")
                } else {
                    var out = "{\"ok\":false}"
                    try {
                        val px = IntArray(32 * 18)
                        bmp.getPixels(px, 0, 32, 0, 0, 32, 18)
                        val lum = IntArray(px.size)
                        var sum = 0L
                        for (i in px.indices) {
                            val c = px[i]
                            val l = (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000
                            lum[i] = l; sum += l
                        }
                        val mean = sum.toDouble() / lum.size
                        var v = 0.0
                        for (l in lum) { val d = l - mean; v += d * d }
                        val sd = Math.sqrt(v / lum.size)
                        val prev = probePrev
                        var diff = -1.0
                        if (prev != null && prev.size == lum.size) {
                            var s = 0L
                            for (i in lum.indices) s += Math.abs(lum[i] - prev[i])
                            diff = s.toDouble() / lum.size
                        }
                        probePrev = lum
                        out = String.format(Locale.US, "{\"ok\":true,\"mean\":%.1f,\"sd\":%.1f,\"diff\":%.2f}", mean, sd, diff)
                    } catch (e: Throwable) { }
                    bmp.recycle(); probeDone(out)
                }
            }, handler)
        } catch (e: Throwable) { bmp.recycle(); probeDone("{\"ok\":false}") }
    }

    private fun placeView(view: View, x: Double, y: Double, w: Double, h: Double) {
        val width = root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val height = root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val lp = FrameLayout.LayoutParams((w * width).toInt().coerceAtLeast(1), (h * height).toInt().coerceAtLeast(1))
        lp.leftMargin = (x * width).toInt()
        lp.topMargin = (y * height).toInt()
        view.layoutParams = lp
        view.visibility = View.VISIBLE
    }

    private fun trackName(format: Format, fallback: String): String {
        format.label?.takeIf { it.isNotBlank() }?.let { return it }
        val lang = format.language
        if (!lang.isNullOrBlank() && lang != "und") {
            val name = Locale(lang).getDisplayLanguage(Locale.GERMAN)
            if (name.isNotBlank()) return name.replaceFirstChar { it.uppercase() }
        }
        return fallback
    }

    /** Zusatzinfo zur Spur, z. B. "Dolby Digital · 5.1" */
    private fun trackDetail(f: Format): String {
        val parts = ArrayList<String>()
        when (f.sampleMimeType) {
            "audio/ac3" -> parts.add("Dolby Digital")
            "audio/eac3", "audio/eac3-joc" -> parts.add("Dolby Digital Plus")
            "audio/true-hd" -> parts.add("Dolby TrueHD")
            "audio/vnd.dts", "audio/vnd.dts.hd" -> parts.add("DTS")
            "audio/mp4a-latm" -> parts.add("AAC")
            "audio/mpeg", "audio/mpeg-L2" -> parts.add("MP3")
            "audio/opus" -> parts.add("Opus")
        }
        when (f.channelCount) {
            1 -> parts.add("Mono")
            2 -> parts.add("Stereo")
            6 -> parts.add("5.1")
            8 -> parts.add("7.1")
        }
        if ((f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0) parts.add("Nur fremdsprachige Stellen")
        if ((f.roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO) != 0) parts.add("Hörfilm")
        if ((f.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0) parts.add("Für Hörgeschädigte")
        return parts.joinToString(" · ")
    }

    private fun groups(type: Int): List<Tracks.Group> =
        player.currentTracks.groups.filter { it.type == type && it.isSupported }

    private fun select(group: Tracks.Group) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(group.type, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
            .build()
    }

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val task = FutureTask(Callable { block() })
        handler.post(task)
        return task.get(3, TimeUnit.SECONDS)
    }

    // ---------- Schnittstelle für die Web-Seite ----------

    inner class Bridge {

        /** Support-Chat im Hintergrund einrichten: {"url","apikey","mac","key","seen","tTitle","tChannel","tBg","on"} */
        @JavascriptInterface
        fun chatPush(cfg: String) {
            try {
                val c = JSONObject(cfg)
                val on = c.optBoolean("on", true)
                getSharedPreferences("imptv_native", Context.MODE_PRIVATE).edit().putBoolean("chatPush", on).apply()
                if (on) ChatPush.configure(this@MainActivity, c)
                else ChatPush.startService(this@MainActivity, Intent(this@MainActivity, ChatPushService::class.java).setAction("config").putExtra("cfg", cfg), quiet = true)
            } catch (e: Throwable) { }
        }

        /** Nachrichten bis zu dieser Nummer hat der Kunde in der App gesehen (keine Benachrichtigung mehr dafür) */
        @JavascriptInterface
        fun chatSeen(id: Long) { try { ChatPush.seen(this@MainActivity, id) } catch (e: Throwable) { } }

        /** Wurde die App über die Benachrichtigung „Neue Nachricht“ geöffnet? (einmalig true) */
        @JavascriptInterface
        fun takeOpenChat(): Boolean { val v = openChatPending; openChatPending = false; return v }

        /** Noch nicht gesendeter Absturzbericht: {"text":"…","at":…,"device":"…","android":"…"} oder "" */
        @JavascriptInterface
        fun pendingCrash(): String {
            val prefs = getSharedPreferences("imptv_native", Context.MODE_PRIVATE)
            val text = prefs.getString("crashSend", null) ?: return ""
            return JSONObject().put("text", text).put("at", prefs.getLong("crashSendAt", 0L))
                .put("device", Build.MANUFACTURER + " " + Build.MODEL).put("android", Build.VERSION.RELEASE)
                .put("webview", webViewVersion()).toString()
        }

        /** Bericht ist angekommen: nicht noch einmal schicken */
        @JavascriptInterface
        fun clearPendingCrash() {
            getSharedPreferences("imptv_native", Context.MODE_PRIVATE).edit().remove("crashSend").remove("crashSendAt").apply()
        }

        /**
         * „Cache leeren“: verkleinerte Poster, Programm (EPG), alte Update-Dateien und den Browser-Zwischenspeicher löschen.
         * Favoriten, Weiterschauen und Einstellungen bleiben erhalten. Gibt die freigegebenen Bytes zurück.
         */
        @JavascriptInterface
        fun clearCache(): String {
            var freed = 0L
            fun wipe(dir: File?) {
                dir?.listFiles()?.forEach { f ->
                    if (f.isDirectory) wipe(f)
                    freed += f.length()
                    f.delete()
                }
            }
            try { wipe(thumbDir) } catch (e: Throwable) { }
            try { wipe(File(cacheDir, "updates")) } catch (e: Throwable) { }
            try { externalCacheDir?.let { wipe(File(it, "updates")) } } catch (e: Throwable) { }
            try {
                if (epgFile.exists()) { freed += epgFile.length(); epgFile.delete() }
                epgMap = HashMap()
                epgMeta = "{}"
            } catch (e: Throwable) { }
            handler.post { try { if (uiReady) webView.clearCache(true) } catch (e: Throwable) { } }
            return freed.toString()
        }

        /** OpenVPN: in dieser Version eingebaut? */
        @JavascriptInterface
        fun ovpnAvailable(): Boolean = ImperumOVpn.available()

        @JavascriptInterface
        fun safeInsets(): String = safeInsetsJson

        @JavascriptInterface
        fun ovpnLog(): String = try { ImperumOVpn.log() } catch (e: Throwable) { "" }

        /** OpenVPN-Stand: {"state":"an|aus|verbindet|fehler","error":"…","has":true,"user":"…","auto":false} */
        @JavascriptInterface
        fun ovpnInfo(): String = try {
            JSONObject().put("state", ImperumOVpn.state).put("error", ImperumOVpn.lastError)
                .put("has", ImperumOVpn.config(this@MainActivity).isNotBlank())
                .put("user", ImperumOVpn.user(this@MainActivity))
                .put("server", Regex("(?im)^\\s*remote\\s+(\\S+)").find(ImperumOVpn.config(this@MainActivity))?.groupValues?.get(1) ?: "")
                .put("auto", ImperumOVpn.autoStart(this@MainActivity)).toString()
        } catch (e: Throwable) { "{}" }

        /** Eigene .ovpn-Datei + Zugangsdaten (kommen von der Website) */
        @JavascriptInterface
        fun ovpnSetProfile(conf: String, user: String, pass: String) {
            handler.post { try { ImperumOVpn.setProfile(this@MainActivity, conf, user, pass) } catch (e: Throwable) { } }
        }

        @JavascriptInterface
        fun ovpnConnect(on: Boolean) {
            handler.post {
                try { if (on) ImperumOVpn.connect(this@MainActivity) else ImperumOVpn.disconnect(this@MainActivity) } catch (e: Throwable) { }
            }
        }

        @JavascriptInterface
        fun ovpnSetAutoStart(on: Boolean) { try { ImperumOVpn.setAutoStart(this@MainActivity, on) } catch (e: Throwable) { } }

        /** Gerätename für Fehlerberichte */
        @JavascriptInterface
        fun deviceName(): String = Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE +
            (if (ffmpegAvailable()) " · FFmpeg-Ton" else " · ohne FFmpeg") +
            (if (ImperumOVpn.available()) " · OpenVPN" else "")

        /** Infos zum gespeicherten Programm: {"at":…, "account":"…", "channels":…, "busy":true/false} */
        @JavascriptInterface
        fun epgInfo(): String = try {
            JSONObject(epgMeta).put("busy", epgBusy).put("loaded", epgMap.size).toString()
        } catch (e: Throwable) { "{}" }

        /** Uhr des Geräts geht falsch: so viele ms rechnet die Oberfläche dazu (für „Was läuft gerade?“) */
        @JavascriptInterface
        fun setClockOffset(ms: String) { clockOff = ms.toLongOrNull()?.coerceIn(-400L * 86_400_000L, 400L * 86_400_000L) ?: 0L }

        /** Programm des Anbieters um ganze Stunden verschoben: so viele ms rechnet die Oberfläche dazu */
        @JavascriptInterface
        fun setEpgShift(ms: String) { epgShift = ms.toLongOrNull()?.coerceIn(-3L * 3_600_000L, 3L * 3_600_000L) ?: 0L }

        /** Programm eines Senders: [[start,ende,"Titel","Text"],…] oder "" */
        @JavascriptInterface
        fun epgFor(id: String): String = epgMap[id] ?: ""

        /** Was läuft gerade? Für viele Sender auf einmal: ids = JSON-Liste, Antwort {"id":"Titel",…} */
        @JavascriptInterface
        fun epgNow(ids: String): String {
            val out = JSONObject()
            try {
                val now = System.currentTimeMillis() + clockOff - epgShift
                val a = JSONArray(ids)
                val map = epgMap
                for (i in 0 until a.length()) {
                    val id = a.getString(i)
                    val raw = map[id] ?: continue
                    val list = JSONArray(raw)
                    for (j in 0 until list.length()) {
                        val e = list.getJSONArray(j)
                        if (e.getLong(0) <= now && e.getLong(1) > now) { out.put(id, e.getString(2)); break }
                        if (e.getLong(0) > now) break
                    }
                }
            } catch (e: Throwable) { }
            return out.toString()
        }

        /** Welche Sender haben überhaupt Programm? ids = JSON-Liste, Antwort = JSON-Liste der vorhandenen (schnell, ohne Auspacken) */
        @JavascriptInterface
        fun epgHas(ids: String): String {
            val out = JSONArray()
            try {
                val a = JSONArray(ids)
                val map = epgMap
                for (i in 0 until a.length()) { val id = a.getString(i); if (map.containsKey(id)) out.put(id) }
            } catch (e: Throwable) { }
            return out.toString()
        }

        /** Wie epgNow, aber mit Beginn und Ende: {"epgId":["Titel",Start-ms,Ende-ms],…} (für den Fortschrittsbalken) */
        @JavascriptInterface
        fun epgNowFull(ids: String): String {
            val out = JSONObject()
            try {
                val now = System.currentTimeMillis() + clockOff - epgShift
                val a = JSONArray(ids)
                val map = epgMap
                for (i in 0 until a.length()) {
                    val id = a.getString(i)
                    val raw = map[id] ?: continue
                    val list = JSONArray(raw)
                    for (j in 0 until list.length()) {
                        val e = list.getJSONArray(j)
                        if (e.getLong(0) <= now && e.getLong(1) > now) {
                            out.put(id, JSONArray().put(e.getString(2)).put(e.getLong(0)).put(e.getLong(1)))
                            break
                        }
                        if (e.getLong(0) > now) break
                    }
                }
            } catch (e: Throwable) { }
            return out.toString()
        }

        /** Fußball: Spiele im gespeicherten Programm suchen. query = [{"k":"Spiel-ID","w":["bayern","dortmund"],"t":Anstoß-ms},…]
         *  Läuft im Hintergrund; Antwort kommt über window.__androidEpgSearch(cb, {"Spiel-ID":[[epgId,Punkte,Start,Ende,"Titel"],…]}) */
        @JavascriptInterface
        fun epgSearch(query: String, cb: String) {
            val map = epgMap
            Thread {
                val out = JSONObject()
                try { epgSearchRun(map, query, out) } catch (e: Throwable) { }
                val js = "window.__androidEpgSearch && window.__androidEpgSearch(" + JSONObject.quote(cb) + "," + JSONObject.quote(out.toString()) + ")"
                handler.post { try { webView.evaluateJavascript(js, null) } catch (e: Throwable) { } }
            }.start()
        }

        /** Programm komplett neu laden (XMLTV des Anbieters). ids: JSON-Liste der benötigten Sender */
        @JavascriptInterface
        fun epgSync(url: String, account: String, ids: String) {
            val wanted = HashSet<String>()
            try { val a = JSONArray(ids); for (i in 0 until a.length()) wanted.add(a.getString(i)) } catch (e: Throwable) { }
            epgDownload(url, account, wanted)
        }

        /** Schlaf-Timer: nach dem Stoppen den Bildschirm nicht mehr wach halten (Fire TV darf in den Ruhemodus) */
        @JavascriptInterface
        fun keepAwake(on: Boolean) {
            handler.post {
                if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        /** Verbindungsanzeige: gemessene Datenrate in kbit/s */
        @JavascriptInterface
        fun netInfo(): String = "{\"kbps\":" + (lastBitrate / 1000) + "}"

        /** Puffer: "small" | "normal" | "large" – Player wird mit der neuen Einstellung neu gebaut */
        @JavascriptInterface
        fun setBuffer(mode: String) {
            val m = if (mode == "small" || mode == "large") mode else "normal"
            handler.post {
                // Neuen Player erst fertig bauen; nur wenn das klappt, übernehmen und die Einstellung speichern.
                // Klappt es nicht, bleibt der alte Player (und getBuffer meldet weiter den tatsächlich aktiven Puffer).
                val old = player
                var fresh: ExoPlayer? = null
                try {
                    val p = createPlayer(httpFactory, m)
                    fresh = p
                    p.trackSelectionParameters = old.trackSelectionParameters   // Sprache/Untertitel behalten
                    playerView.player = p
                    player = p
                    getSharedPreferences("imptv_native", Context.MODE_PRIVATE).edit().putString("buffer", m).apply()
                } catch (e: Throwable) {
                    player = old
                    try { playerView.player = old } catch (e2: Throwable) { }
                    if (fresh != null && fresh !== old) try { fresh.release() } catch (e3: Throwable) { }
                    return@post
                }
                try { old.release() } catch (e: Throwable) { }
            }
        }

        /** Player für Live TV: "exo" (eingebaut) oder "vlc". Gilt ab dem nächsten Senderwechsel. */
        @JavascriptInterface
        fun setLiveEngine(mode: String) {
            getSharedPreferences("imptv_native", Context.MODE_PRIVATE).edit()
                .putString("liveEngine", if (mode == "vlc") "vlc" else "exo").apply()
        }

        @JavascriptInterface
        fun getLiveEngine(): String =
            getSharedPreferences("imptv_native", Context.MODE_PRIVATE).getString("liveEngine", "exo") ?: "exo"

        /** Nur für den nächsten open(): "vlc" = diesen Sender mit VLC versuchen */
        @JavascriptInterface
        fun setNextEngine(mode: String) { forceVlcNext = mode == "vlc" }

        /** Sync-Messung (Test) an/aus – gilt ab dem nächsten Öffnen eines Senders */
        @JavascriptInterface
        fun setPtsProbe(on: Boolean) { ptsProbe = on; if (!on) { tsAdjuster = null; cachedPtsMs = -1.0 } }

        /** Zeitstempel (ms) des gerade gezeigten Bildes aus dem Sender-Signal (90-kHz-PTS), -1 = unbekannt */
        @JavascriptInterface
        fun streamPtsMs(): Double {
            val p = cachedPtsMs
            if (p < 0 || !ptsProbe) return -1.0
            return if (cachedPtsRunning) p + (android.os.SystemClock.elapsedRealtime() - cachedPtsAt) else p
        }

        /** Gemeinsam schauen (Test): Player neu öffnen und ab dieser Zeitmarke (ms) abspielen – Daten kommen sofort aus dem Vorrat */
        @JavascriptInterface
        fun syncJump(pts: Double): Boolean {
            if (!SyncTap.active) return false
            handler.post {
                val u = SyncTap.prepareJump(pts) ?: return@post
                cachedPtsMs = -1.0
                player.setPlaybackSpeed(1f)
                player.setMediaItem(MediaItem.fromUri(u))
                player.prepare()
                player.playWhenReady = true
                updateCache()
            }
            cachedPtsMs = -1.0
            return true
        }

        /** „Auf Fernseher“ nur auf Handys/Tablets: Fire TV, Android-TV-Boxen und Geräte ohne Touchscreen sind selbst am Fernseher */
        @JavascriptInterface
        fun castAvailable(): Boolean = try {
            val ui = getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager
            ui.currentModeType != android.content.res.Configuration.UI_MODE_TYPE_TELEVISION &&
                !packageManager.hasSystemFeature("android.software.leanback") &&
                !packageManager.hasSystemFeature("amazon.hardware.fire_tv") &&
                packageManager.hasSystemFeature("android.hardware.touchscreen")
        } catch (e: Throwable) { false }

        /** TEST „Auf Fernseher“ (DLNA): Fernseher im WLAN suchen → Ereignis castDevices (JSON-Liste) */
        @JavascriptInterface
        fun castScan(ip: String?): Boolean { TvCast.scan(this@MainActivity, ip ?: "") { emit("castDevices", it) }; return true }

        /** Sender an den Fernseher schicken → Ereignis castResult ({ok,msg}) */
        @JavascriptInterface
        fun castPlay(id: String, url: String, title: String?): Boolean {
            TvCast.play(id, url, title ?: "") { ok, msg -> emit("castResult", JSONObject().put("ok", ok).put("msg", msg).toString()) }
            return true
        }

        @JavascriptInterface
        fun castStop(id: String): Boolean { TvCast.stop(id); return true }

        /** Neueste empfangene Zeitmarke (ms) im Vorrat, -1 = keine */
        @JavascriptInterface
        fun syncRange1(): Double = SyncTap.lastPts

        /** Gepufferter Vorrat in ms (für die Messung) */
        @JavascriptInterface
        fun bufferedMs(): Double = cachedBufMs

        /** Direkte Bildausgabe: "auto" (an, schaltet bei Problemen selbst ab) oder "off". Rückgabe von getTunnel: auto | off | broken */
        @JavascriptInterface
        fun setTunnel(mode: String) {
            getSharedPreferences("imptv_native", Context.MODE_PRIVATE).edit()
                .putString("tunnel", if (mode == "off") "off" else "auto")
                .putBoolean("tunnelBroken", false).apply()
            // Sofort wirksam (vorher erst nach App-Neustart)
            handler.post { applyTunnel(tunnelWanted()) }
        }

        @JavascriptInterface
        fun getTunnel(): String = if (tunnelPref() == "off") "off" else if (tunnelBroken() || Build.VERSION.SDK_INT < 23) "broken" else "auto"

        /** Ruhe im Vollbild an/aus (siehe Quiet in app.js) */
        @JavascriptInterface
        fun setQuiet(on: Boolean) { quiet = on }

        /** Ist VLC in dieser Version eingebaut? */
        @JavascriptInterface
        fun hasVlc(): Boolean = ::vlc.isInitialized && vlc.available

        /** Echte Bildgröße des laufenden Videos (Schild im Player): {"w":1920,"h":1080,"fps":50} – leer, solange unbekannt */
        @JavascriptInterface
        fun videoInfo(): String = onMain {
            try {
                if (useVlc) {
                    val v = vlc.videoInfo()
                    if (v.size < 3 || v[0] <= 0 || v[1] <= 0) "" else "{\"w\":${v[0]},\"h\":${v[1]},\"fps\":${(v[2] + 50) / 100}}"
                } else {
                    val f = player.videoFormat
                    if (f == null || f.width <= 0 || f.height <= 0) ""
                    else "{\"w\":${f.width},\"h\":${f.height},\"fps\":${if (f.frameRate > 1f) Math.round(f.frameRate) else 0}}"
                }
            } catch (e: Throwable) { "" }
        }

        /** Höchste Bildhöhe, die der Fernseher ausgeben kann (2160 = 4K). 0 = unbekannt */
        @JavascriptInterface
        fun maxVideoHeight(): Int = try {
            @Suppress("DEPRECATION")
            val d = windowManager.defaultDisplay
            if (Build.VERSION.SDK_INT >= 23) d.supportedModes.maxOf { maxOf(it.physicalHeight, it.physicalWidth * 9 / 16) }
            else { val m = android.util.DisplayMetrics(); d.getRealMetrics(m); maxOf(m.heightPixels, m.widthPixels * 9 / 16) }
        } catch (e: Throwable) { 0 }

        /** Geräte-Check: welche Bild- und Tonformate der Stick selbst entschlüsseln kann (JSON für die Oberfläche) */
        @JavascriptInterface
        fun codecCaps(): String = try {
            val list = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
            fun has(mime: String) = list.any { ci -> ci.supportedTypes.any { it.equals(mime, true) } }
            fun caps(mime: String) = list.mapNotNull { ci -> if (ci.supportedTypes.any { it.equals(mime, true) }) try { ci.getCapabilitiesForType(mime) } catch (e: Throwable) { null } else null }
            val hevc = caps("video/hevc")
            val hevc4k = hevc.any { it.videoCapabilities?.isSizeSupported(3840, 2160) == true }
            val hevc10 = hevc.any { c -> c.profileLevels.any { it.profile == android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 } }
            var hdr = false
            try {
                @Suppress("DEPRECATION")
                val d = windowManager.defaultDisplay
                if (Build.VERSION.SDK_INT >= 24) hdr = (d.hdrCapabilities?.supportedHdrTypes?.size ?: 0) > 0
            } catch (e: Throwable) { }
            val o = org.json.JSONObject()
            o.put("avc", has("video/avc")); o.put("hevc", hevc.isNotEmpty()); o.put("hevc4k", hevc4k); o.put("hevc10", hevc10)
            o.put("vp9", has("video/x-vnd.on2.vp9")); o.put("av1", has("video/av01"))
            o.put("ac3", has("audio/ac3")); o.put("eac3", has("audio/eac3")); o.put("dts", has("audio/vnd.dts"))
            o.put("hdr", hdr); o.put("maxH", maxVideoHeight()); o.put("ram", totalMemMb())
            o.toString()
        } catch (e: Throwable) { "" }

        /** Internet da? (Netzwerk mit Internet-Zugang vorhanden) */
        @JavascriptInterface
        fun isOnline(): Boolean = currentOnline()

        /** Wartezeit bis zum Ersatzsender, wenn das Bild steht (500–5000 ms) */
        @JavascriptInterface
        fun setStallMs(ms: Int) { stallMs = ms.coerceIn(500, 5_000).toLong() }

        /**
         * Zustand des Sticks für die Admin-Seite: Speicher, Arbeitsspeicher, WLAN, Tempo, Laufzeit, Cache (JSON).
         * Die Cache-Größe wird im Hintergrund gezählt (höchstens alle 30 Minuten) – hier steht der letzte Wert.
         */
        @JavascriptInterface
        fun health(): String {
            val o = org.json.JSONObject()
            try {
                val st = android.os.StatFs(filesDir.path)
                o.put("stFree", st.availableBytes / 1048576L); o.put("stTotal", st.totalBytes / 1048576L)
            } catch (e: Throwable) { }
            try {
                val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                val mi = android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
                o.put("ramFree", mi.availMem / 1048576L); o.put("ramTotal", mi.totalMem / 1048576L); o.put("lowMem", mi.lowMemory)
            } catch (e: Throwable) { }
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                val caps = if (Build.VERSION.SDK_INT >= 23) cm.getNetworkCapabilities(cm.activeNetwork) else null
                val net = when {
                    caps == null -> ""
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "lan"
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wlan"
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobil"
                    else -> "anders"
                }
                o.put("net", net)
                if (net == "wlan") {
                    @Suppress("DEPRECATION")
                    val wi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo
                    if (wi != null) {
                        if (wi.rssi in -127..0) o.put("rssi", wi.rssi)
                        if (wi.frequency > 0) o.put("mhz", wi.frequency)
                        if (wi.linkSpeed > 0) o.put("link", wi.linkSpeed)
                    }
                }
            } catch (e: Throwable) { }
            o.put("kbps", lastBitrate / 1000)
            o.put("up", android.os.SystemClock.elapsedRealtime() / 1000)
            if (cacheMb >= 0) o.put("cache", cacheMb)
            if (System.currentTimeMillis() - cacheCountAt > 30 * 60_000) {
                cacheCountAt = System.currentTimeMillis()
                Thread {
                    try {
                        var n = 0L
                        listOfNotNull(cacheDir, externalCacheDir).forEach { d -> d.walkTopDown().forEach { f -> if (f.isFile) n += f.length() } }
                        cacheMb = n / 1048576L
                    } catch (e: Throwable) { }
                }.start()
            }
            return o.toString()
        }

        /** Wie weit liegt der laufende Live-Sender hinter dem echten Live-Bild (ms, 0 = unbekannt/aktuell) */
        @JavascriptInterface
        fun liveBehindMs(): Long = cachedBehind

        /**
         * Zum Live-Bild aufholen. Bei Sendern mit Zeitfenster (HLS) wird gesprungen (true).
         * Bei normalen Streams false – dann öffnet die Oberfläche den Sender neu (beginnt beim aktuellen Bild).
         */
        @JavascriptInterface
        fun liveCatchUp(): Boolean {
            if (useVlc || !cachedLiveSeekable) return false
            handler.post {
                try { player.seekToDefaultPosition(); behindWall = 0L; cachedBehind = 0L } catch (e: Throwable) { }
            }
            return true
        }

        /** Arbeitsspeicher des Geräts in MB (für die leichte Darstellung auf schwachen Sticks) */
        @JavascriptInterface
        fun totalMemMb(): Int = try {
            val am = getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
            (mi.totalMem / (1024 * 1024)).toInt()
        } catch (e: Throwable) { 0 }

        /** „Gleiche Lautstärke“ (alle Sender und Filme etwa gleich laut) – gilt sofort, VLC übernimmt es beim nächsten Öffnen */
        @JavascriptInterface
        fun setLevel(on: Boolean) { Level.set(if (on) 2 else 0) }

        /** 0 = aus · 1 = Sender untereinander · 2 = immer gleich (auch leise Stimmen) */
        @JavascriptInterface
        fun setLevelMode(mode: Int) { Level.set(mode) }

        @JavascriptInterface
        fun getLevelMode(): Int = Level.mode

        @JavascriptInterface
        fun getLevel(): Boolean = Level.on

        /** Was gerade angepasst wird: dB (+ lauter, − leiser) oder leer, wenn noch nichts gemessen ist oder VLC spielt */
        @JavascriptInterface
        fun levelInfo(): String {
            val l = level
            return if (!Level.on || useVlc || l == null || !l.measured) "" else String.format(java.util.Locale.US, "%.1f", l.gainNow)
        }

        @JavascriptInterface
        fun getBuffer(): String =
            getSharedPreferences("imptv_native", Context.MODE_PRIVATE).getString("buffer", "normal") ?: "normal"

        /** Gespeicherte Listen (Sender, Filme, Serien) für den Schnellstart: als Datei im App-Speicher */
        private fun cacheFile(name: String): java.io.File =
            java.io.File(filesDir, "liste-" + name.replace(Regex("[^a-zA-Z0-9]"), "") + ".json")

        @JavascriptInterface
        fun cacheSave(name: String, text: String): Boolean = try {
            val f = cacheFile(name)
            val tmp = java.io.File(f.path + ".tmp")
            tmp.writeText(text)
            tmp.renameTo(f)
        } catch (e: Throwable) { false }

        @JavascriptInterface
        fun cacheLoad(name: String): String = try {
            val f = cacheFile(name)
            if (f.exists()) f.readText() else ""
        } catch (e: Throwable) { "" }

        @JavascriptInterface
        fun cacheClear(name: String) {
            try { cacheFile(name).delete() } catch (e: Throwable) { }
        }

        /** Zeitpunkt des letzten Absturzes der Oberfläche (ms seit 1970, 0 = nie) */
        @JavascriptInterface
        fun lastCrash(): Double =
            getSharedPreferences("imptv_native", Context.MODE_PRIVATE).getLong("renderGone", 0L).toDouble()

        @JavascriptInterface
        fun open(url: String, x: Double, y: Double, w: Double, h: Double) {
            handler.post {
                readySent = false
                blankSent = false
                blankSince = 0L
                videoWarned = false
                subtitleIndex = -1
                // Untertitel zunächst aus, Tonspur automatisch (Ton bei jedem Sender wieder an)
                audioOffRetry = false
                audioWarned = false
                lastFrames = -1
                freezeFixes = 0
                frozenSent = false
                frozenSince = System.currentTimeMillis()
                langPickPending = audioLangs.isNotEmpty()
                tunnelOffNow = false
                tunnelProbe = false
                tunnelChecked = false
                readyAt = 0L
                firstFrame = false
                firstReadyAt = 0L
                behindWall = 0L; cachedBehind = 0L
                applyTunnel(tunnelWanted())
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .clearOverrides()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                    .setPreferredAudioLanguages(*audioLangs.toTypedArray())
                    .build()
                currentIsLive = url.contains("/live/")
                currentUrl = url
                // Live TV mit VLC? (Einstellungen → Player Live TV)
                val prefs = getSharedPreferences("imptv_native", Context.MODE_PRIVATE)
                // Ausdrücklich verlangt (z. B. Film mit Format, das der eingebaute Player nicht lesen kann) gilt auch für Filme und Serien
                useVlc = vlc.available && !ptsProbe && (forceVlcNext || (currentIsLive && prefs.getString("liveEngine", "exo") == "vlc"))
                forceVlcNext = false
                if (useVlc) {
                    SyncTap.stop()
                    player.stop()
                    player.clearMediaItems()
                    parkVideo()
                    placeView(vlc.view(root), x, y, w, h)
                    vlc.open(url, currentIsLive, prefs.getString("buffer", "normal") ?: "normal")
                    updateCache()
                    return@post
                }
                vlc.stop()
                placeVideo(x, y, w, h)
                player.setPlaybackSpeed(1f)
                level?.next(url, !currentIsLive)
                // Gemeinsam schauen (Test): Live-Sender über den eigenen Vorrat, damit das Gerät an jede Stelle springen kann
                if (currentIsLive && ptsProbe && !url.contains(".m3u8")) player.setMediaItem(MediaItem.fromUri(SyncTap.start(url, httpFactory)))
                else { SyncTap.stop(); player.setMediaItem(MediaItem.fromUri(url)) }
                player.prepare()
                player.playWhenReady = true
                updateCache()
            }
        }

        // ---------- Multi-View (Beta): 4 Fenster ----------
        @JavascriptInterface
        fun mvAvailable(): Boolean = true

        @JavascriptInterface
        fun mvOpen(i: Int, url: String, x: Double, y: Double, w: Double, h: Double) {
            handler.post {
                try {
                    // Normaler Player aus: die Fenster brauchen die Decoder
                    if (currentUrl.isNotEmpty()) {
                        SyncTap.stop(); player.stop(); player.clearMediaItems(); parkVideo()
                        vlc.stop(); useVlc = false; currentUrl = ""; updateCache()
                    }
                    mv().open(i, url, x, y, w, h)
                } catch (e: Throwable) { }
            }
        }

        @JavascriptInterface
        fun mvRect(i: Int, x: Double, y: Double, w: Double, h: Double) { handler.post { try { multi?.rect(i, x, y, w, h) } catch (e: Throwable) { } } }

        @JavascriptInterface
        fun mvClose(i: Int) { handler.post { try { multi?.close(i) } catch (e: Throwable) { } } }

        @JavascriptInterface
        fun mvAudio(i: Int) { handler.post { try { multi?.setAudio(i) } catch (e: Throwable) { } } }

        @JavascriptInterface
        fun mvCloseAll() { handler.post { try { multi?.closeAll(); multi = null } catch (e: Throwable) { } } }

        @JavascriptInterface
        fun setRect(x: Double, y: Double, w: Double, h: Double) {
            handler.post { if (useVlc) placeView(vlc.view(root), x, y, w, h) else placeVideo(x, y, w, h) }
        }

        @JavascriptInterface
        fun stop() {
            handler.post {
                SyncTap.stop()
                player.stop()
                player.clearMediaItems()
                parkVideo()
                vlc.stop()
                useVlc = false
                currentUrl = ""
                updateCache()
            }
        }

        @JavascriptInterface
        fun toggle() {
            handler.post {
                if (useVlc) vlc.toggle() else player.playWhenReady = !player.playWhenReady
                updateCache()
            }
        }

        @JavascriptInterface
        fun isPlaying(): Boolean = cachedPlaying

        @JavascriptInterface
        fun position(): Double = cachedPosition

        @JavascriptInterface
        fun duration(): Double = cachedDuration

        /** Bildformat: fit = ganzes Bild, zoom = Bildschirm füllen, fill = strecken */
        @JavascriptInterface
        fun setResize(mode: String) {
            handler.post {
                vlc.setResize(mode)
                playerView.resizeMode = when (mode) {
                    "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    "fill" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            }
        }

        /** Zu einer festen Stelle springen (für "Weiterschauen") */
        @JavascriptInterface
        fun seekTo(seconds: Double) {
            handler.post {
                if (useVlc) { vlc.seekTo(seconds); return@post }
                if (!player.isCurrentMediaItemLive || player.isCurrentMediaItemSeekable) {
                    player.seekTo((seconds * 1000).toLong().coerceAtLeast(0))
                }
            }
        }

        @JavascriptInterface
        fun seekBy(seconds: Double) {
            handler.post {
                if (useVlc) { vlc.seekBy(seconds); return@post }
                if (!player.isCurrentMediaItemLive || player.isCurrentMediaItemSeekable) {
                    val target = (player.currentPosition + (seconds * 1000).toLong()).coerceAtLeast(0)
                    player.seekTo(target)
                }
            }
        }

        /** Nächste Tonspur. Rückgabe: Name, "=Name" bei nur einer Spur, "" wenn keine */
        @JavascriptInterface
        fun nextAudio(): String = onMain {
            if (useVlc) return@onMain vlc.nextAudio()
            val list = groups(C.TRACK_TYPE_AUDIO)
            when {
                list.isEmpty() -> ""
                list.size == 1 -> "=" + trackName(list[0].getTrackFormat(0), "Tonspur 1")
                else -> {
                    val current = list.indexOfFirst { it.isSelected }.coerceAtLeast(0)
                    val nextIndex = (current + 1) % list.size
                    select(list[nextIndex])
                    trackName(list[nextIndex].getTrackFormat(0), "Tonspur ${nextIndex + 1}")
                }
            }
        }

        /** Untertitel durchschalten: Aus → 1 → 2 → … → Aus. Rückgabe: Name, "Aus" oder "" */
        @JavascriptInterface
        fun nextSubtitle(): String = onMain {
            if (useVlc) return@onMain vlc.nextSubtitle()
            val list = groups(C.TRACK_TYPE_TEXT)
            if (list.isEmpty()) return@onMain ""
            subtitleIndex++
            if (subtitleIndex >= list.size) {
                subtitleIndex = -1
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                "Aus"
            } else {
                select(list[subtitleIndex])
                trackName(list[subtitleIndex].getTrackFormat(0), "Untertitel ${subtitleIndex + 1}")
            }
        }

        /** Alle Ton- bzw. Untertitelspuren als JSON-Liste: [{"i":0,"name":"Deutsch","detail":"5.1","selected":true}] */
        @JavascriptInterface
        fun tracks(kind: String): String = onMain {
            if (useVlc) return@onMain vlc.tracks(kind)
            val type = if (kind == "text") C.TRACK_TYPE_TEXT else C.TRACK_TYPE_AUDIO
            val out = JSONArray()
            groups(type).forEachIndexed { i, g ->
                val f = g.getTrackFormat(0)
                val fallback = (if (type == C.TRACK_TYPE_TEXT) "Untertitel " else "Tonspur ") + (i + 1)
                out.put(JSONObject()
                    .put("i", i)
                    .put("name", trackName(f, fallback))
                    .put("detail", trackDetail(f))
                    .put("selected", g.isSelected))
            }
            out.toString()
        }

        /** Spur auswählen. Untertitel mit index -1 = aus */
        @JavascriptInterface
        fun selectTrack(kind: String, index: Int): Boolean = onMain {
            if (useVlc) return@onMain vlc.selectTrack(kind, index)
            val type = if (kind == "text") C.TRACK_TYPE_TEXT else C.TRACK_TYPE_AUDIO
            if (type == C.TRACK_TYPE_TEXT && index < 0) {
                subtitleIndex = -1
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                return@onMain true
            }
            val list = groups(type)
            if (index < 0 || index >= list.size) return@onMain false
            if (type == C.TRACK_TYPE_TEXT) subtitleIndex = index
            select(list[index])
            true
        }

        /** Zuletzt gewählte Sprache und Untertitel wieder nehmen (z. B. Deutsch) */
        /** Vor open(): Tonsprachen für den nächsten Film, z. B. "de,en". Leer = automatisch (Sender). */
        @JavascriptInterface
        fun setAudioLangs(langs: String) {
            val list = langs.split(",").map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
            handler.post { audioLangs = list }
        }

        @JavascriptInterface
        fun applyPrefs(audio: String, subtitle: String) {
            handler.postDelayed({
                if (useVlc) return@postDelayed
                if (audio.isNotBlank()) {
                    groups(C.TRACK_TYPE_AUDIO).firstOrNull { trackName(it.getTrackFormat(0), "") == audio }?.let { select(it) }
                }
                if (subtitle.isNotBlank() && subtitle != "Aus") {
                    val subs = groups(C.TRACK_TYPE_TEXT)
                    val i = subs.indexOfFirst { trackName(it.getTrackFormat(0), "") == subtitle }
                    if (i >= 0) {
                        subtitleIndex = i
                        select(subs[i])
                    }
                }
            }, 300)
        }

        @JavascriptInterface
        fun showKeyboard() {
            handler.post {
                webView.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                if (!imm.showSoftInput(webView, InputMethodManager.SHOW_IMPLICIT)) {
                    // Manche Fernseher (Fire TV) brauchen einen zweiten, kräftigeren Versuch
                    handler.postDelayed({ imm.showSoftInput(webView, InputMethodManager.SHOW_FORCED) }, 200)
                }
            }
        }

        /** Feste Kennung dieses Geräts (daraus macht die App MAC-Adresse und Geräte-Schlüssel) */
        @JavascriptInterface
        fun deviceId(): String =
            Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: ""

        /** Installierte Video-Player als JSON: [{"pkg":"org.videolan.vlc","name":"VLC"}] */
        @JavascriptInterface
        fun externalPlayers(): String {
            val out = JSONArray()
            try {
                val probe = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("http://example.com/film.mkv"), "video/*")
                val seen = HashSet<String>()
                for (info in packageManager.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)) {
                    val pkg = info.activityInfo?.packageName ?: continue
                    if (pkg == packageName || !seen.add(pkg)) continue
                    val name = info.loadLabel(packageManager).toString().ifEmpty { pkg }
                    out.put(JSONObject().put("pkg", pkg).put("name", name))
                }
            } catch (e: Exception) {
                // keine Liste möglich
            }
            return out.toString()
        }

        /** Film/Folge im externen Player öffnen. pkg leer = Android fragt selbst. */
        @JavascriptInterface
        fun openExternal(url: String, pkg: String, title: String, positionSec: Double) {
            handler.post {
                val ms = (positionSec * 1000).toLong().coerceAtLeast(0L)
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), "video/*")
                intent.putExtra("title", title)
                intent.putExtra("return_result", true)
                if (pkg.startsWith("org.videolan")) {
                    intent.putExtra("position", ms)
                    intent.putExtra("from_start", ms == 0L)
                } else {
                    intent.putExtra("position", ms.toInt())
                }
                if (pkg.isNotEmpty()) intent.setPackage(pkg)
                try {
                    player.stop()
                    val start = if (pkg.isEmpty()) Intent.createChooser(intent, "Player wählen") else intent
                    startActivityForResult(start, REQ_EXTERNAL)
                } catch (e: Exception) {
                    webView.evaluateJavascript("window.__androidExternal && window.__androidExternal(-1, -1, false, true)", null)
                }
            }
        }

        /** Fernhilfe: aktuelles Videobild klein als JPEG holen. Kommt über window.__helpFrame('Base64' oder '') zurück. */
        @JavascriptInterface
        fun videoFrame(maxW: Int, quality: Int) {
            handler.post { grabVideoFrame(maxW, quality) }
        }

        /** Schwarzbild/Standbild-Erkennung: winziges Videobild prüfen. Antwort über window.__videoProbe({ok,mean,sd,diff}) */
        @JavascriptInterface
        fun videoProbe(reset: Boolean) {
            handler.post { if (reset) probePrev = null; probeVideo() }
        }

        /** Versionsnummer der installierten App (= Nummer des GitHub-Builds) */
        @JavascriptInterface
        fun signature(): String = try {
            // Fingerabdruck (SHA-256) des Schlüssels, mit dem diese App signiert ist – zeigt nachgebaute Apps
            val cert: ByteArray? = if (Build.VERSION.SDK_INT >= 28) {
                val si = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                val arr = if (si == null) null else if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
                arr?.lastOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures?.firstOrNull()?.toByteArray()
            }
            if (cert == null) "" else java.security.MessageDigest.getInstance("SHA-256").digest(cert).joinToString("") { "%02x".format(it) }
        } catch (e: Throwable) { "" }

        /** Live-Update: Oberfläche läuft. Danach im Hintergrund nach einer neueren Fassung schauen. */
        @JavascriptInterface
        fun liveOk(deviceId: String): String {
            val ctx = this@MainActivity
            LiveUpdate.ok(ctx)
            val rb = LiveUpdate.takeRollback(ctx)
            Thread {
                try { Thread.sleep(20_000) } catch (e: InterruptedException) { }
                try { LiveUpdate.check(ctx, deviceId) } catch (e: Throwable) { }
            }.start()
            return org.json.JSONObject().put("v", LiveUpdate.active).put("rb", rb).toString()
        }

        @JavascriptInterface
        fun liveVersion(): Int = LiveUpdate.active

        /** „Updates“ gedrückt: sofort nach einem Live-Update schauen (Ergebnis über liveState) */
        @Volatile private var liveStateText = ""
        @JavascriptInterface
        fun liveCheckNow(deviceId: String) {
            val ctx = this@MainActivity
            liveStateText = "busy"
            Thread { liveStateText = "done:" + (try { LiveUpdate.check(ctx, deviceId) } catch (e: Throwable) { "" }) }.start()
        }
        @JavascriptInterface
        fun liveState(): String = liveStateText
        @JavascriptInterface
        fun liveNext(): Int = LiveUpdate.nextVersion(this@MainActivity)
        /** Geladenes Live-Update sofort aktivieren: Oberfläche neu aufbauen */
        @JavascriptInterface
        fun liveApply() { this@MainActivity.handler.post { recreate() } }

        @JavascriptInterface
        fun appVersion(): Int {
            return try {
                val info = packageManager.getPackageInfo(packageName, 0)
                if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else info.versionCode
            } catch (e: Exception) {
                0
            }
        }

        /** Darf die App Updates installieren? (ab Android 8 muss man das einmal erlauben) */
        @JavascriptInterface
        fun canInstall(): Boolean =
            Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()

        @JavascriptInterface
        fun openInstallSettings() {
            handler.post {
                try {
                    if (Build.VERSION.SDK_INT >= 26) {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                } catch (e: Exception) {
                    emitUpdate("nosettings", 0)
                }
            }
        }

        /** Neue APK laden und den Installer öffnen. Fortschritt kommt über window.__androidUpdate */
        @JavascriptInterface
        fun downloadUpdate(url: String) {
            downloadApk(url)
        }

        /**
         * Neueste Version bei GitHub nachsehen – ohne GitHub-API (kein Abfrage-Limit, keine CORS-Sperre):
         * github.com/<repo>/releases/latest leitet auf …/releases/tag/v1.0.N weiter.
         * Antwort kommt über window.__androidLatest({tag, error})
         */
        @JavascriptInterface
        fun checkLatest(repo: String) {
            val safeRepo = repo.filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '/' || it == '.' }
            Thread {
                var tag = ""
                var err = ""
                // Bis zu 3 Versuche: direkt nach dem Einschalten ist das Netz oft noch nicht bereit
                for (attempt in 0 until 3) {
                if (attempt > 0) { try { Thread.sleep(if (attempt == 1) 2_000L else 5_000L) } catch (x: InterruptedException) { } }
                tag = ""
                err = ""
                try {
                    var address = "https://github.com/$safeRepo/releases/latest"
                    for (i in 0 until 4) {
                        val conn = URL(address).openConnection() as HttpURLConnection
                        conn.instanceFollowRedirects = false
                        conn.connectTimeout = 12_000
                        conn.readTimeout = 12_000
                        conn.setRequestProperty("User-Agent", "ImperumTV-Update")
                        val code = conn.responseCode
                        val location = conn.getHeaderField("Location") ?: ""
                        conn.disconnect()
                        val found = Regex("/releases/tag/([^/?#]+)").find(location)?.groupValues?.get(1)
                        if (found != null) { tag = found; break }
                        if (code in 300..399 && location.isNotEmpty()) { address = URL(URL(address), location).toString(); continue }
                        err = "HTTP $code"
                        break
                    }
                    if (tag.isEmpty() && err.isEmpty()) err = "keine Version gefunden"
                } catch (e: Throwable) {
                    err = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
                }
                if (tag.isNotEmpty()) break
                }
                val json = JSONObject().put("tag", tag).put("error", err).toString()
                handler.post {
                    if (uiReady) webView.evaluateJavascript("window.__androidLatest && window.__androidLatest($json)", null)
                }
            }.start()
        }

        /** Website im Browser öffnen (Handy/Tablet) */
        @JavascriptInterface
        fun openUrl(url: String) {
            handler.post {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    // Kein Browser auf dem Gerät (z. B. manche Fire-TV-Sticks): einfach nichts tun
                }
            }
        }

        /** Trailer: zuerst die YouTube-App, sonst Browser. false = nichts gefunden (dann zeigt die App ihn selbst) */
        /** Die Oberfläche fragt, ob Poster über die Verkleinerung geladen werden können */
        @JavascriptInterface
        fun thumbHost(): String = THUMB_HOST

        /** Große Listen über den Android-Teil laden (siehe listResponse) */
        @JavascriptInterface
        fun listHost(): String = LIST_HOST

        @JavascriptInterface
        fun openYoutube(id: String): Boolean {
            val clean = id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            if (clean.isEmpty()) return false
            val tries = listOf(
                Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:$clean")),
                Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$clean"))
            )
            for (intent in tries) {
                try {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    return true
                } catch (e: Exception) {
                    // nächste Möglichkeit
                }
            }
            return false
        }

        // ---------- Aufnahmen ----------

        /** Aufnahme planen. Rückgabe: Nummer oder "!Fehlertext" */
        @JavascriptInterface
        fun recSchedule(json: String): String =
            try { Recorder.schedule(this@MainActivity, json) } catch (e: Exception) { "!" + (e.message ?: "Fehler") }

        /** Alle Aufnahmen als JSON-Liste */
        @JavascriptInterface
        fun recList(): String = Recorder.all(this@MainActivity).toString()

        /** Geplante Aufnahme absagen bzw. laufende stoppen */
        @JavascriptInterface
        fun recCancel(id: String) { Recorder.cancel(this@MainActivity, id) }

        /** Aufnahme samt Datei löschen */
        @JavascriptInterface
        fun recDelete(id: String) { Recorder.delete(this@MainActivity, id) }

        /** Freier Speicher für Aufnahmen */
        @JavascriptInterface
        fun recStorage(): String = Recorder.storageJson(this@MainActivity)

        /** Adresse zum Abspielen einer fertigen Aufnahme */
        @JavascriptInterface
        fun recFileUrl(id: String): String {
            val path = Recorder.find(this@MainActivity, id)?.optString("file") ?: return ""
            return if (path.isBlank()) "" else Uri.fromFile(java.io.File(path)).toString()
        }

        @JavascriptInterface
        fun exit() {
            handler.post { finish() }
        }
    }
}
