package tv.imperum.app

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Live-Update: die Oberfläche (app.js) ohne neue APK aktualisieren.
 *
 * - Der Workflow „Live-Update veröffentlichen“ legt app.js + live.json in das GitHub-Release CHANNEL.
 * - Die App prüft nach dem Start im Hintergrund, lädt eine neuere app.js und nimmt sie beim NÄCHSTEN Start.
 * - Sicherheitsnetz: meldet sich die neue Oberfläche nicht innerhalb von 25 s als „läuft“ (liveOk),
 *   oder zweimal nach einem Start nicht, fliegt sie raus – dann gilt wieder die eingebaute app.js.
 * - Nur von github.com (HTTPS) und nur, wenn die Prüfsumme stimmt. Wer dort veröffentlichen darf,
 *   kann ohnehin auch eine neue APK bauen – das Vertrauen ist dasselbe wie bei normalen Updates.
 * - „base“ = kleinste APK-Version, zu der die app.js passt (sonst fehlen Befehle des Players).
 */
object LiveUpdate {
    /** Kanal: "live" = alle Kunden (Testversionen bauen mit "live-test", siehe Workflow „Live-Update veröffentlichen“) */
    const val CHANNEL = "live"
    /** Höchstes Live-Update, das in dieser APK schon fest eingebaut ist: ältere/gleiche Live-Fassungen nicht mehr verwenden
     *  (sonst würde eine alte heruntergeladene Oberfläche die neuere eingebaute überdecken). Bei jeder APK anpassen. */
    const val BUILT_IN = 141
    private const val BASE = "https://github.com/paypal199012-lgtm/ImperumTV-Android/releases/download/"
    private const val PREFS = "imptv_live"

    @Volatile var active = 0          // Live-Version, die gerade läuft (0 = eingebaute app.js)
        private set
    @Volatile var file: File? = null  // Datei, die statt der eingebauten app.js geladen wird
        private set
    @Volatile var css: File? = null   // Datei, die statt der eingebauten style.css geladen wird (Farben, Design)
        private set
    @Volatile private var checking = false

    private fun dir(ctx: Context) = File(ctx.filesDir, "live").apply { mkdirs() }

    fun nativeVersion(ctx: Context): Int = try {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else info.versionCode
    } catch (e: Throwable) { 0 }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = ins.read(buf); if (n <= 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun clear(ctx: Context) {
        val d = dir(ctx)
        listOf("app.js", "style.css", "meta.json", "next.js", "next.css", "next.json").forEach { File(d, it).delete() }
        active = 0; file = null; css = null
    }

    /** Beim Start, VOR dem Laden der Oberfläche: welche app.js gilt? */
    fun prepare(ctx: Context): File? {
        active = 0; file = null; css = null
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        try {
            val d = dir(ctx)
            // Heruntergeladene neue Fassung übernehmen
            val nj = File(d, "next.js"); val nm = File(d, "next.json")
            if (nj.exists() && nm.exists()) {
                File(d, "app.js").delete(); File(d, "style.css").delete(); File(d, "meta.json").delete()
                nj.renameTo(File(d, "app.js")); nm.renameTo(File(d, "meta.json"))
                File(d, "next.css").let { if (it.exists()) it.renameTo(File(d, "style.css")) }
                p.edit().putBoolean("pending", false).putInt("fails", 0).apply()
            }
            val js = File(d, "app.js"); val mf = File(d, "meta.json")
            if (!js.exists() || !mf.exists()) return null
            val m = JSONObject(mf.readText())
            val v = m.optInt("v"); val base = m.optInt("base"); val sha = m.optString("sha256")
            if (v <= BUILT_IN || base > nativeVersion(ctx) || sha.isEmpty() || sha256(js) != sha) { clear(ctx); return null }
            val cssSha = m.optString("sha256css"); val cf = File(d, "style.css")
            if (cssSha.isNotEmpty() && (!cf.exists() || sha256(cf) != cssSha)) { clear(ctx); return null }
            // Letzter Start mit dieser Fassung hat sich nicht als „läuft“ gemeldet?
            var fails = p.getInt("fails", 0)
            if (p.getBoolean("pending", false)) fails++
            if (fails >= 2) { rollBack(ctx, v, "2 Starts ohne Rückmeldung"); return null }
            p.edit().putBoolean("pending", true).putInt("fails", fails).apply()
            active = v; file = js; css = if (cssSha.isNotEmpty()) cf else null
            return js
        } catch (e: Throwable) {
            clear(ctx); return null
        }
    }

    /** Neue Fassung läuft nicht: wegwerfen, diese Nummer nie wieder laden */
    fun rollBack(ctx: Context, v: Int, why: String) {
        clear(ctx)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("pending", false).putInt("fails", 0).putInt("bad", v).putString("badWhy", why).apply()
    }

    /** Die Oberfläche läuft (von app.js gemeldet) */
    fun ok(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("pending", false).putInt("fails", 0).apply()
    }

    /** Schon geladene, noch nicht aktive Fassung (0 = keine) */
    fun nextVersion(ctx: Context): Int = try { JSONObject(File(dir(ctx), "next.json").readText()).optInt("v") } catch (e: Throwable) { 0 }

    fun isPending(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("pending", false)

    /** Zuletzt zurückgenommene Fassung (für den Fehlerbericht), danach vergessen */
    fun takeRollback(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val why = p.getString("badWhy", "") ?: ""
        if (why.isEmpty()) return ""
        p.edit().remove("badWhy").apply()
        return "Live-Update ${p.getInt("bad", 0)} zurückgenommen: $why"
    }

    private fun fetch(url: String, max: Int): ByteArray {
        var u = URL(url)
        for (hop in 0 until 5) {
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 10_000; c.readTimeout = 20_000
            c.setRequestProperty("User-Agent", "ImperumTV-Live")
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw Exception("Weiterleitung ohne Ziel")
                c.disconnect()
                u = URL(u, loc)
                // nur zu GitHub
                if (u.protocol != "https" || !(u.host == "github.com" || u.host.endsWith(".githubusercontent.com"))) throw Exception("fremdes Ziel")
                continue
            }
            if (code != 200) { c.disconnect(); throw Exception("HTTP $code") }
            c.inputStream.use { ins ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf); if (n <= 0) break
                    out.write(buf, 0, n)
                    if (out.size() > max) throw Exception("zu groß")
                }
                return out.toByteArray()
            }
        }
        throw Exception("zu viele Weiterleitungen")
    }

    /**
     * Im Hintergrund: gibt es eine neuere Fassung? Dann laden (gilt ab dem nächsten Start).
     * Rückgabe: kurzer Text fürs Protokoll ("" = nichts passiert).
     */
    fun check(ctx: Context, deviceId: String): String {
        if (checking) return ""
        checking = true
        try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val m = JSONObject(String(fetch(BASE + CHANNEL + "/live.json", 64 * 1024)))
            val v = m.optInt("v")
            val d = dir(ctx)
            val have = maxOf(BUILT_IN, active, try { JSONObject(File(d, "next.json").readText()).optInt("v") } catch (e: Throwable) { 0 })
            if (v <= 0 || v <= have || v == p.getInt("bad", 0) || v <= p.getInt("seenOff", 0)) return ""
            // Live-Update zurückgezogen: wieder die eingebaute Oberfläche (ab dem nächsten Start)
            if (m.optBoolean("off")) {
                listOf("app.js", "style.css", "meta.json", "next.js", "next.css", "next.json").forEach { File(d, it).delete() }
                p.edit().putInt("seenOff", v).apply()
                return "Live-Update zurückgezogen ($v)"
            }
            val base = m.optInt("base")
            if (base > nativeVersion(ctx)) return ""
            // Nur ein Teil der Geräte? (fest pro Gerät, damit es nicht hin und her springt)
            val pct = m.optInt("pct", 100)
            if (pct < 100 && (deviceId.hashCode() and 0x7fffffff) % 100 >= pct) return ""
            val sha = m.optString("sha256")
            val data = fetch(BASE + CHANNEL + "/app.js", 20 * 1024 * 1024)
            val got = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            if (sha.isEmpty() || got != sha) return "Live-Update $v: Prüfsumme falsch – nicht übernommen"
            // Farben/Design (style.css) – nur wenn mitgeschickt
            val cssSha = m.optString("sha256css")
            var cssData: ByteArray? = null
            if (cssSha.isNotEmpty()) {
                cssData = fetch(BASE + CHANNEL + "/style.css", 8 * 1024 * 1024)
                val gc = MessageDigest.getInstance("SHA-256").digest(cssData).joinToString("") { "%02x".format(it) }
                if (gc != cssSha) return "Live-Update $v: Prüfsumme (Design) falsch – nicht übernommen"
            }
            File(d, "next.json").delete()
            File(d, "next.js").writeBytes(data)
            if (cssData != null) File(d, "next.css").writeBytes(cssData) else File(d, "next.css").delete()
            File(d, "next.json").writeText(JSONObject().put("v", v).put("base", base).put("sha256", sha).put("sha256css", cssSha).toString())
            return "Live-Update $v geladen – gilt ab dem nächsten Start"
        } catch (e: Throwable) {
            return ""
        } finally {
            checking = false
        }
    }
}
