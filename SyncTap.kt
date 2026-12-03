package tv.imperum.app

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource

/**
 * TEST „Gemeinsam schauen“: Die App holt den Sender selbst und behält die letzten Sekunden im Speicher.
 * Der Player liest über „synctap://…“ aus diesem Vorrat. Zum Angleichen wird der Player neu geöffnet und
 * ab einer bestimmten Zeitmarke (PTS) beliefert – das dauert nur ca. 1–2 s statt langem Aufholen.
 * Die Verbindung zum Anbieter bleibt dabei bestehen (kein zweiter Zugriff).
 */
@UnstableApi
object SyncTap {
    private class Chunk(val data: ByteArray, val pts: Double)

    private val lock = Object()
    private val ring = ArrayList<Chunk>()
    private var ringBytes = 0L
    private const val RING_MAX = 40L * 1024 * 1024
    private var firstAbs = 0L            // fortlaufende Nummer von ring[0]
    private var gen = 0
    private var ended = false
    private var thread: Thread? = null
    private var url = ""
    private var opened = false            // hat der Player in dieser Sitzung schon einmal gelesen?
    private var jumpPts = -1.0
    // Wo der letzte Leser stand (für Wiederholungen des Players mit position > 0)
    private var lastAbs = 0L
    private var lastOff = 0
    @Volatile var lastPts = -1.0; private set
    private var carry = ByteArray(0)
    private var pcrPid = -1

    val active: Boolean get() = synchronized(lock) { thread != null }

    fun uri(): Uri = Uri.parse("synctap://tap/s$gen-${System.nanoTime() % 100000}.ts")

    /** Sender über den Vorrat abspielen. Rückgabe: Adresse für den Player */
    fun start(u: String, http: HttpDataSource.Factory): Uri {
        stop()
        synchronized(lock) {
            gen++; url = u; ended = false; opened = false; jumpPts = -1.0
            ring.clear(); ringBytes = 0; firstAbs = 0; lastAbs = 0; lastOff = 0; lastPts = -1.0
            carry = ByteArray(0); pcrPid = -1
            val myGen = gen
            val t = Thread({ pump(myGen, u, http) }, "synctap")
            thread = t
            t.start()
        }
        return uri()
    }

    fun stop() {
        synchronized(lock) {
            gen++
            thread?.interrupt(); thread = null
            ring.clear(); ringBytes = 0; ended = true
            lock.notifyAll()
        }
    }

    /** Nächstes Öffnen durch den Player ab dieser Zeitmarke. Rückgabe: neue Adresse (null = geht gerade nicht) */
    fun prepareJump(pts: Double): Uri? = synchronized(lock) {
        if (thread == null || ring.isEmpty()) null else { jumpPts = pts; uri() }
    }

    private fun pump(myGen: Int, u: String, http: HttpDataSource.Factory) {
        var fails = 0
        val buf = ByteArray(64 * 1024)
        while (true) {
            synchronized(lock) { if (myGen != gen) return }
            val ds = http.createDataSource()
            try {
                ds.open(DataSpec(Uri.parse(u)))
                fails = 0
                while (true) {
                    val n = ds.read(buf, 0, buf.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    if (n <= 0) continue
                    val d = buf.copyOf(n)
                    val pts = parse(d)
                    synchronized(lock) {
                        if (myGen != gen) return
                        ring.add(Chunk(d, pts)); ringBytes += n
                        while (ringBytes > RING_MAX && ring.size > 1) { ringBytes -= ring[0].data.size; ring.removeAt(0); firstAbs++ }
                        lock.notifyAll()
                    }
                }
            } catch (e: Throwable) {
                // kurz weg (WLAN): neu verbinden
            } finally {
                try { ds.close() } catch (e: Throwable) { }
            }
            synchronized(lock) { if (myGen != gen) return }
            fails++
            if (fails > 6) { synchronized(lock) { if (myGen == gen) { ended = true; lock.notifyAll() } }; return }
            try { Thread.sleep(800) } catch (e: InterruptedException) { return }
        }
    }

    /** Liest PCR-PID und Video-PTS mit; gibt die erste Video-PTS (ms) in diesem Stück zurück (-1 = keine) */
    private fun parse(data: ByteArray): Double {
        val b = if (carry.isEmpty()) data else carry + data
        val n = b.size
        var i = 0
        var first = -1.0
        while (i + 188 <= n) {
            if (b[i].toInt() and 0xFF != 0x47) { i++; continue }
            val pusi = (b[i + 1].toInt() and 0x40) != 0
            val afc = (b[i + 3].toInt() shr 4) and 3
            var off = 4
            if (afc and 2 != 0) off = 5 + (b[i + 4].toInt() and 0xFF)
            if (pusi && afc and 1 != 0 && off + 14 <= 188) {
                val p = i + off
                val sid = b[p + 3].toInt() and 0xFF
                if (b[p].toInt() == 0 && b[p + 1].toInt() == 0 && b[p + 2].toInt() == 1 && sid in 0xE0..0xEF && (b[p + 7].toInt() and 0x80) != 0) {
                    fun u(k: Int) = (b[p + k].toLong() and 0xFF)
                    val v = (((u(9) shr 1) and 7) shl 30) or (u(10) shl 22) or ((u(11) shr 1) shl 15) or (u(12) shl 7) or (u(13) shr 1)
                    val ms = v / 90.0
                    if (first < 0) first = ms
                    lastPts = ms
                }
            }
            i += 188
        }
        carry = if (i < n) b.copyOfRange(i, n) else ByteArray(0)
        if (carry.size > 188 * 4) carry = ByteArray(0)
        return first
    }

    /** Leser für den Player */
    class Source : BaseDataSource(true) {
        private var abs = 0L
        private var off = 0
        private var myGen = -1
        private var uri: Uri? = null

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            synchronized(lock) {
                myGen = gen
                if (thread == null) throw java.io.IOException("SyncTap aus")
                when {
                    jumpPts >= 0 -> {
                        // eine Stelle vor der Zielmarke beginnen, damit der Player rechtzeitig Senderinfo bekommt
                        var idx = ring.indexOfFirst { it.pts >= jumpPts }
                        if (idx < 0) idx = ring.size - 1
                        abs = firstAbs + maxOf(0, idx - 1); off = 0
                        jumpPts = -1.0
                    }
                    !opened -> { abs = firstAbs; off = 0 }                         // erstes Öffnen: alles, was schon da ist
                    dataSpec.position > 0 -> { abs = lastAbs; off = lastOff }       // Wiederholung des Players: weiterlesen
                    else -> { abs = firstAbs + maxOf(0, ring.size - 1); off = 0 }   // neu geöffnet: ab jetzt (live)
                }
                opened = true
            }
            return C.LENGTH_UNSET.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            synchronized(lock) {
                while (true) {
                    if (myGen != gen) return C.RESULT_END_OF_INPUT
                    if (abs < firstAbs) { abs = firstAbs; off = 0 }
                    val i = (abs - firstAbs).toInt()
                    if (i < ring.size) {
                        val c = ring[i].data
                        val n = minOf(length, c.size - off)
                        System.arraycopy(c, off, buffer, offset, n)
                        off += n
                        if (off >= c.size) { abs++; off = 0 }
                        lastAbs = abs; lastOff = off
                        return n
                    }
                    if (ended) return C.RESULT_END_OF_INPUT
                    try { lock.wait(15000) } catch (e: InterruptedException) { throw java.io.InterruptedIOException() }
                    if ((abs - firstAbs).toInt() >= ring.size && !ended && myGen == gen) {
                        // 15 s keine Daten: als Netzfehler melden (Player versucht es erneut)
                        throw java.io.IOException("SyncTap: keine Daten")
                    }
                }
            }
        }

        override fun getUri(): Uri? = uri
        override fun close() { uri = null }
    }

    /** Leitet „synctap://“ an den Vorrat, alles andere an die normale Quelle */
    class Factory(private val normal: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = Router(normal.createDataSource())
    }

    private class Router(private val normal: DataSource) : DataSource {
        private var cur: DataSource? = null
        private val listeners = ArrayList<androidx.media3.datasource.TransferListener>()
        override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
            listeners.add(transferListener); normal.addTransferListener(transferListener)
        }
        override fun open(dataSpec: DataSpec): Long {
            val d: DataSource = if (dataSpec.uri.scheme == "synctap") Source() else normal
            cur = d
            return d.open(dataSpec)
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = cur?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        override fun getUri(): Uri? = cur?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = cur?.responseHeaders ?: emptyMap()
        override fun close() { try { cur?.close() } finally { cur = null } }
    }
}
