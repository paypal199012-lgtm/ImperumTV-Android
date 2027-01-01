package tv.imperum.app

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * „Gleiche Lautstärke“: misst, wie laut ein Sender oder Film wirklich wirkt (Gewichtung nach ITU-R BS.1770, wie im Fernsehen üblich),
 * und zieht ihn langsam auf einen festen Zielwert. Alle Kanäle bekommen dieselbe Verstärkung – Stereo und 5.1 klingen also räumlich
 * wie vorher. Eine Spitzenbremse verhindert Übersteuern, wenn leise Sender angehoben werden.
 * Reine Rechnung ohne Android, damit sie sich am PC prüfen lässt. Nur vom Ton-Faden des Players benutzen.
 */
class LevelCore {
    companion object {
        const val TARGET = -20.0            // Zielwert (LUFS): etwas lauter als die TV-Norm −23, genug Luft für Spitzen
        const val MAX_UP = 12.0             // höchstens so viel lauter (dB)
        const val MAX_DOWN = -16.0          // höchstens so viel leiser (dB)
        private const val SILENCE = -55.0   // darunter zählt es als Stille: nichts ändern (sonst käme Rauschen hoch)
        private const val QUIET = -60.0     // leiser als das ist Grundrauschen: nicht weiter anheben
        private const val PEAK_OVER = 1.5   // Sprache liegt in ihren lauten Silben so viel über dem Mittel
        private const val CEIL = 0.89f      // −1 dB: lauter wird keine Spitze
        private const val MINI = 48         // Länge eines Stückchens für die Spitzenbremse (1 ms)
    }

    private var ch = 0
    private var rate = 0
    private var lfe = -1                    // Bass-Kanal zählt bei der Messung nicht mit (so verlangt es die Norm)

    // K-Gewichtung: zwei Filter hintereinander, je Kanal eigener Speicher
    private var b0 = 0.0; private var b1 = 0.0; private var b2 = 0.0; private var a1 = 0.0; private var a2 = 0.0
    private var c1 = 0.0; private var c2 = 0.0
    private var z = DoubleArray(0)
    private var weight = DoubleArray(0)

    private var blockLen = 0
    private var blockN = 0
    private var blockSum = 0.0

    /** geschätzte Lautheit als Energie; n = gezählte 100-ms-Stücke */
    private var energy = 0.0
    private var n = 0
    private var quietN = 0
    private var loudN = 0
    private var gainDb = 0.0                // jetzt angewendet
    private var limit = 1f                  // Spitzenbremse
    private var node = 1f                   // Verstärkung am Ende des letzten Stückchens
    private var applied = 1f                // Verstärkung am Ende des letzten Stücks (ohne Spitzenbremse)
    private var t = FloatArray(0)
    private var gs = FloatArray(0)

    @Volatile var on = true
    /** „Immer gleich“: auch leise Stimmen hoch und laute Szenen herunter – nicht nur Sender untereinander angleichen */
    @Volatile var even = true
    private var fastLen = 0; private var fastN = 0; private var fastSum = 0.0
    private var env = -120.0                // wie laut gesprochen wird (folgt schnell nach oben, langsam nach unten)
    private var hold = 0                    // Sprechpause: so lange nichts anheben (sonst rauscht es zwischen den Wörtern)
    private var smooth = 0.0
    private var evenDb = 0.0                // Verstärkung in dieser Stufe
    /** Film/Folge: viel träger, damit leise Szenen leise bleiben dürfen */
    @Volatile var film = false

    val loudness: Double get() = if (n == 0) Double.NaN else lufs(energy)
    val gain: Double get() = gainDb
    val gainNow: Double get() = if (even) evenDb else gainDb
    val blocks: Int get() = n

    private fun lufs(e: Double): Double = if (e <= 1e-12) -120.0 else -0.691 + 10 * log10(e)

    fun configure(sampleRate: Int, channels: Int) {
        if (sampleRate == rate && channels == ch) return
        rate = sampleRate; ch = channels
        z = DoubleArray(ch * 4)
        // Android-Reihenfolge ab 5.1: links, rechts, Mitte, Bass, hinten …
        lfe = if (ch >= 6) 3 else -1
        weight = DoubleArray(ch) { i -> if (i == lfe) 0.0 else if (ch >= 4 && i >= (if (ch >= 6) 4 else if (ch == 5) 3 else 2)) 1.41 else 1.0 }
        // Filter 1: Höhen +4 dB (Kopfform)
        val f0 = 1681.974450955533; val g = 3.999843853973347; val q = 0.7071752369554196
        val k = tan(PI * f0 / rate); val vh = 10.0.pow(g / 20); val vb = vh.pow(0.4996667741545416)
        val a0 = 1 + k / q + k * k
        b0 = (vh + vb * k / q + k * k) / a0; b1 = 2 * (k * k - vh) / a0; b2 = (vh - vb * k / q + k * k) / a0
        a1 = 2 * (k * k - 1) / a0; a2 = (1 - k / q + k * k) / a0
        // Filter 2: tiefer Bass weg
        val f1 = 38.13547087602444; val q1 = 0.5003270373238773
        val k1 = tan(PI * f1 / rate); val d = 1 + k1 / q1 + k1 * k1
        c1 = 2 * (k1 * k1 - 1) / d; c2 = (1 - k1 / q1 + k1 * k1) / d
        blockLen = max(1, rate / 10); blockN = 0; blockSum = 0.0
        fastLen = max(1, rate / 50); fastN = 0; fastSum = 0.0; env = -120.0; smooth = 0.0; hold = 0
        limit = 1f
    }

    /** Neuer Sender/Film. startDb = Wert vom letzten Mal (NaN = unbekannt) */
    fun fresh(startDb: Double) {
        energy = 0.0; n = 0; quietN = 0; loudN = 0; blockN = 0; blockSum = 0.0; z.fill(0.0); limit = 1f
        if (!startDb.isNaN()) {
            gainDb = startDb.coerceIn(MAX_DOWN, MAX_UP)
            // gemerkter Wert zählt wie 2 Sekunden Messung: fängt richtig an und lernt trotzdem schnell um
            energy = 10.0.pow((TARGET - gainDb + 0.691) / 10); n = 20
        } else gainDb = min(0.0, gainDb)                   // unbekannt: nie mit einer Anhebung vom vorigen Sender starten
        fastN = 0; fastSum = 0.0; env = -120.0; smooth = 0.0; hold = 0; evenDb = gainDb
        applied = if (on) lin(gainNow) else 1f
        node = applied
    }

    private fun lin(db: Double): Float = 10.0.pow(db / 20).toFloat()

    /** Ein Stück von 100 ms ist gemessen */
    private fun block(e: Double) {
        val l = lufs(e)
        if (l < SILENCE) return
        if (n == 0) { energy = e; n = 1 } else {
            val now = lufs(energy)
            // viel leiser als bisher = leise Stelle im selben Programm: erst nach einer Weile ernst nehmen
            val low = l < now - 10
            quietN = if (low) quietN + 1 else max(0, quietN - 3)
            val tau = when {
                low && quietN < (if (film) 1800 else 50) -> if (film) 600.0 else 90.0   // Film: bis 3 Minuten
                film -> if (n < 100) 6.0 else 40.0
                low -> 1.5                                       // seit 5 s deutlich leiser: jetzt zügig anheben
                l > now + 3 -> 1.5                                // plötzlich laut (Werbung): schnell
                else -> 4.0
            }
            val a = max(if (n < 30 && !low) 1.0 / (n + 1) else 0.0, 0.1 / tau).coerceAtMost(1.0)
            // Ein kurzer Knall ist noch kein lauter Sender: ein einzelnes Stück zählt höchstens 8 dB über dem bisherigen Wert
            loudN = if (l > now + 8) loudN + 1 else 0
            val capped = if (n < 8 || loudN > 3) e else min(e, energy * 6.3)      // hält es länger an als 0,3 s, zählt es voll
            energy += a * (capped - energy)
            if (n < 1_000_000) n++
        }
        val want = (TARGET - lufs(energy)).coerceIn(MAX_DOWN, MAX_UP)
        val fast = n <= 20                                        // die ersten 2 s: zügig auf den richtigen Wert
        val up = if (fast) 2.0 else if (film) 0.05 else 0.3       // dB je 100 ms
        val down = if (fast) 4.0 else if (film) 0.4 else 1.2
        gainDb += (want - gainDb).coerceIn(-down, up)
    }

    /** Ein Stück von 20 ms ist gemessen (Stufe „Immer gleich“) */
    private fun fast(e: Double) {
        // wie das Ohr: über etwa eine Viertelsekunde gemittelt; ein plötzlicher Knall wird trotzdem sofort bemerkt
        smooth += (e - smooth) * 0.08
        val now = lufs(e)
        val l = max(lufs(smooth), now - 9)
        if (l > env) { env = l; hold = 20 }
        else if (now > QUIET) { if (hold > 0) hold-- else env = max(l, env - 0.45) }           // nach 0,4 s: 22 dB je Sekunde nach unten
        // Grundlage ist die Lautstärke des Senders, dazu kommt, was gerade zu leise oder zu laut ist
        val base = TARGET + PEAK_OVER
        val want = (gainDb + (base - (env + gainDb)) * 0.9).coerceIn(MAX_DOWN - 8, 24.0)
        val goal = if (env < QUIET) gainDb else want
        evenDb += (goal - evenDb).coerceIn(-3.0, 0.5)                                         // je 20 ms: schnell leiser, sanfter lauter
    }

    /** data: 16-Bit-Werte, Kanäle verschachtelt; wird an Ort und Stelle geändert */
    fun process(data: ShortArray, frames: Int) {
        if (ch == 0 || frames <= 0) return
        if (!on && applied == 1f && limit == 1f) { node = 1f; return }          // ausgeschaltet: Ton unberührt, keine Rechenarbeit
        // 1. messen
        var p = 0
        for (f in 0 until frames) {
            var s = 0.0
            for (c in 0 until ch) {
                val w = weight[c]
                if (w != 0.0) {
                    val x = data[p + c] * (1.0 / 32768)
                    val o = c * 4
                    val y = b0 * x + z[o]
                    z[o] = b1 * x - a1 * y + z[o + 1]
                    z[o + 1] = b2 * x - a2 * y
                    val v = y + z[o + 2]
                    z[o + 2] = -2 * y - c1 * v + z[o + 3]
                    z[o + 3] = y - c2 * v
                    s += w * v * v
                }
            }
            blockSum += s; fastSum += s
            p += ch
            if (++fastN >= fastLen) { fast(fastSum / fastN); fastN = 0; fastSum = 0.0 }
            if (++blockN >= blockLen) { block(blockSum / blockN); blockN = 0; blockSum = 0.0 }
        }
        // sehr kleine Reste auf null (sonst rechnen manche Prozessoren bei Stille langsam)
        for (i in z.indices) if (abs(z[i]) < 1e-20) z[i] = 0.0
        val g = if (on) lin(gainNow) else 1f
        val g0 = applied
        applied = g
        if (g == 1f && g0 == 1f && limit == 1f && !loudPeak(data, frames * ch)) return
        // 2. Verstärkung mit Spitzenbremse: je Millisekunde die Spitze ansehen, rechtzeitig absenken, langsam wieder los
        val m = (frames + MINI - 1) / MINI
        if (t.size < m) { t = FloatArray(m); gs = FloatArray(m) }
        for (i in 0 until m) {
            gs[i] = g0 + (g - g0) * (i + 1) / m                              // Änderungen gleiten über das ganze Stück, es knackt nichts
            var pk = 0
            val from = i * MINI * ch; val to = min(frames, (i + 1) * MINI) * ch
            for (q in from until to) { val v = abs(data[q].toInt()); if (v > pk) pk = v }
            val out = pk / 32768f * max(gs[i], if (i == 0) g0 else gs[i - 1])
            t[i] = if ((on || g0 != 1f) && out > CEIL) CEIL / out else 1f
        }
        for (i in m - 2 downTo 0) t[i] = min(t[i], t[i + 1] + 0.08f)           // vor der Spitze sanft herunter
        for (i in 0 until m) { limit = min(t[i], limit + 0.005f); t[i] = limit }   // ganz zurück in etwa 0,2 s
        var q = 0
        for (i in 0 until m) {
            val len = min(MINI, frames - i * MINI)
            val end = gs[i] * min(t[i], if (i + 1 < m) t[i + 1] else t[i])
            var cur = if (t[i] < 1f) min(node, gs[i] * t[i]) else node
            val step = (end - cur) / len
            for (f in 0 until len) {
                cur += step
                for (c in 0 until ch) {
                    val v = data[q] * cur
                    data[q] = (if (v > 32767f) 32767f else if (v < -32768f) -32768f else v).toInt().toShort()
                    q++
                }
            }
            node = end
        }
    }

    /** Gibt es ohne Verstärkung überhaupt eine Spitze über der Grenze? Ausgeschaltet bleibt der Ton völlig unberührt */
    private fun loudPeak(data: ShortArray, len: Int): Boolean {
        if (!on) return false
        val top = (CEIL * 32768).toInt()
        for (i in 0 until len) if (data[i] > top || data[i] < -top) return true
        return false
    }
}
