package tv.imperum.app

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** „Gleiche Lautstärke“ für den eingebauten Player: Einstellung, Gedächtnis je Sender und der Baustein in der Tonkette */
object Level {
    /** 0 = aus · 1 = nur Sender und Filme untereinander · 2 = immer gleich, auch leise Stimmen und laute Szenen */
    @Volatile var mode = 2
        private set
    val on: Boolean get() = mode > 0
    private var app: Context? = null
    private const val KEEP = 400
    /** Sender (nur ein Zahlenwert aus der Adresse, nie die Adresse selbst) → zuletzt nötige Verstärkung in dB */
    private val memory = object : LinkedHashMap<String, Float>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Float>?): Boolean = size > KEEP
    }

    private fun prefs(c: Context) = c.getSharedPreferences("imptv_native", Context.MODE_PRIVATE)

    @Synchronized fun init(c: Context) {
        if (app != null) return
        app = c.applicationContext
        val p = prefs(c)
        mode = p.getInt("levelMode", if (p.getBoolean("level", true)) 2 else 0).coerceIn(0, 2)   // in 1.0.454 gab es nur an/aus
        try {
            (p.getString("levelMem", "") ?: "").split(';').forEach { e ->
                val x = e.split('='); val v = x.getOrNull(1)?.toFloatOrNull()
                if (x.size == 2 && v != null) memory[x[0]] = v
            }
        } catch (e: Throwable) { memory.clear() }
    }

    fun set(m: Int) {
        mode = m.coerceIn(0, 2)
        app?.let { prefs(it).edit().putInt("levelMode", mode).putBoolean("level", mode > 0).apply() }
    }

    fun key(url: String): String = Integer.toHexString(url.hashCode())

    @Synchronized fun remembered(key: String): Double = memory[key]?.toDouble() ?: Double.NaN

    @Synchronized fun remember(key: String, db: Double) {
        if (key.isEmpty() || db.isNaN()) return
        val old = memory[key]
        memory[key] = (Math.round(db * 10) / 10.0).toFloat()
        if (old != null && Math.abs(old - db) < 0.5) return                 // nichts Neues: nicht schreiben
        val a = app ?: return
        prefs(a).edit().putString("levelMem", memory.entries.joinToString(";") { it.key + "=" + it.value }).apply()
    }
}

/** Sitzt in der Tonkette des Players. Der Ton wird weder verzögert noch verlängert – Bild und Ton bleiben zusammen. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LevelProcessor : BaseAudioProcessor() {
    private class Next(val key: String, val film: Boolean)
    private val core = LevelCore()
    private var key = ""
    private var buf = ShortArray(0)
    @Volatile private var next: Next? = null
    /** jetzt angewendet (für die Anzeige) */
    @Volatile var gainNow = 0.0
        private set
    @Volatile var measured = false
        private set

    /** Vor dem Öffnen: was kommt als Nächstes? (gilt ab dem ersten Ton davon) */
    fun next(url: String, film: Boolean) { next = Next(Level.key(url), film) }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT && inputAudioFormat.channelCount in 1..8) inputAudioFormat
        else AudioProcessor.AudioFormat.NOT_SET                            // unbekanntes Format: unverändert durchlassen

    override fun onFlush() {
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) core.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        val n = next ?: return
        next = null
        if (n.key == key && n.film == core.film && core.blocks > 0) return  // derselbe Sender neu geöffnet: weiter wie bisher
        keep()
        key = n.key; core.film = n.film; measured = false
        core.fresh(Level.remembered(n.key))
    }

    override fun onReset() { keep() }

    private fun keep() { if (core.blocks > 70) Level.remember(key, core.gain) }   // erst ab gut 5 s Messung merken

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val out = replaceOutputBuffer(size)
        val n = size / 2
        val ch = inputAudioFormat.channelCount
        if (buf.size < n) buf = ShortArray(n)
        inputBuffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(buf, 0, n)
        val m = Level.mode
        core.on = m > 0; core.even = m == 2
        try { core.process(buf, n / ch) } catch (e: Throwable) { /* lieber unverändert als stumm */ }
        gainNow = core.gainNow; measured = core.blocks > 30
        out.order(ByteOrder.nativeOrder()).asShortBuffer().put(buf, 0, n)
        out.position(size)
        out.flip()
        inputBuffer.position(inputBuffer.limit())
    }
}
