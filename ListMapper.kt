package tv.imperum.app

import android.util.JsonReader
import android.util.JsonToken
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Writer

/**
 * Große Listen des Anbieters (Sender, Filme, Serien) im Android-Teil lesen, statt in der Oberfläche.
 *
 * Die Antwort des Anbieters wird Stück für Stück gelesen (nie komplett im Speicher) und auf die
 * wenigen Angaben gekürzt, die die App anzeigt. Heraus kommt eine kleine Liste in Zeilen
 * (je Zeile ein JSON-Feld mit bis zu [CHUNK] Einträgen), die die Oberfläche häppchenweise einliest.
 *
 * Die Umrechnung entspricht genau mapList() in app.js:
 *   live:   [id, num, name, logo, catId, epg] oder [id, num, name, logo, catId, epg, "weitere,catIds"] (+ Archiv-Tage, wenn Nachschauen geht)
 *   movie:  [id, name, logo, catId, ext, year|null, rating, added, genre]
 *   series: [id, name, logo, catId, year|null, rating, added, genre]
 */
object ListMapper {
    private const val CHUNK = 2000

    class NotJson(val prefix: String) : Exception("not json")

    private val LIVE_KEYS = setOf("stream_id", "name", "stream_icon", "category_id", "epg_channel_id", "category_ids", "tv_archive", "tv_archive_duration")
    private val MOVIE_KEYS = setOf("stream_id", "name", "stream_icon", "category_id", "container_extension",
        "year", "release_date", "releaseDate", "rating", "rating_5based", "added", "genre")
    private val SERIES_KEYS = setOf("series_id", "name", "cover", "category_id", "releaseDate", "release_date",
        "year", "rating", "rating_5based", "last_modified", "genre", "plot")

    private val YEAR = Regex("(19|20)\\d{2}")
    private val HORROR = Regex("(zombie|vampir|werw[oö]lf|werewol|d[äa]mon|demon|exorz|exorcis|spuk|besessen|possess|untote|undead|poltergeist|okkult|occult|haunt|horror)", RegexOption.IGNORE_CASE)
    // Anime: in der Beschreibung „Anime“ oder „Manga“ (wie mapList in app.js)
    private val ANIME = Regex("(^|[^a-z])(anime|manga)([^a-z]|$)", RegexOption.IGNORE_CASE)
    private val YEAR_BRACKET = Regex("[(\\[](19|20)\\d{2}[)\\]]")
    private val YEAR_END = Regex("[ ._-](19|20)\\d{2}\\z")
    private val INT_FLOAT = Regex("^-?\\d+\\.0+$")
    private val FLOAT_START = Regex("^[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?")

    /** Ausgabepuffer, der seinen Inhalt ohne zweite Kopie zum Lesen hergibt (toByteArray() würde alles noch einmal kopieren) */
    private class OutBuf(size: Int) : ByteArrayOutputStream(size) {
        fun view(): java.io.ByteArrayInputStream = java.io.ByteArrayInputStream(buf, 0, count)
    }

    /** Liest die Anbieter-Antwort und liefert die kleine Liste als UTF-8 zum Lesen – ohne zweite Kopie im Speicher.
     *  Der Puffer wird danach nicht mehr verändert; er wird frei, sobald die Oberfläche fertig gelesen hat. */
    fun map(raw: InputStream, encoding: String, kind: String): java.io.ByteArrayInputStream {
        val cs = try { java.nio.charset.Charset.forName(encoding) } catch (e: Throwable) { Charsets.UTF_8 }
        val input = BufferedInputStream(raw, 64 * 1024)
        // Byte-Order-Mark am Anfang überspringen (manche Server schicken eins)
        input.mark(8)
        val bom = ByteArray(3)
        val got = input.read(bom, 0, 3)
        input.reset()
        if (got == 3 && bom[0] == 0xEF.toByte() && bom[1] == 0xBB.toByte() && bom[2] == 0xBF.toByte()) input.skip(3)

        val keys = when (kind) { "movie" -> MOVIE_KEYS; "series" -> SERIES_KEYS; else -> LIVE_KEYS }
        val bytes = OutBuf(256 * 1024)
        val out = OutputStreamWriter(bytes, Charsets.UTF_8).buffered(64 * 1024)
        val reader = JsonReader(InputStreamReader(input, cs))
        reader.isLenient = true
        try {
            // Keine Liste (Fehlerseite, Objekt …): Ausnahme → die Oberfläche liest es selbst und meldet den Fehler wie bisher
            if (reader.peek() != JsonToken.BEGIN_ARRAY) throw NotJson("")
            reader.beginArray()
            var index = 0
            var inLine = 0
            val fields = HashMap<String, String?>(16)
            while (reader.hasNext()) {
                index++
                if (reader.peek() != JsonToken.BEGIN_OBJECT) { reader.skipValue(); continue }
                fields.clear()
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    if (name == "category_ids" && name in keys) fields[name] = readIdList(reader)
                    else if (name == "category_id" && reader.peek() == JsonToken.BEGIN_ARRAY) {
                        // Manche Server liefern category_id als Liste: erste = Kategorie, alle = weitere Kategorien
                        val ids = readIdList(reader)
                        fields[name] = ids?.substringBefore(',')
                        if (kind == "live" && fields["category_ids"] == null) fields["category_ids"] = ids
                    }
                    else if (name in keys) fields[name] = readValue(reader) else reader.skipValue()
                }
                reader.endObject()
                if (!writeItem(out, kind, fields, index, inLine == 0)) continue
                inLine++
                if (inLine >= CHUNK) { out.write("]\n"); inLine = 0 }
            }
            if (inLine > 0) out.write("]\n")
            out.flush()
            return bytes.view()
        } finally {
            try { reader.close() } catch (e: Throwable) { }
        }
    }

    /** Wert so lesen, wie ihn String(v) in JavaScript liefern würde (null = fehlt/null). */
    private fun readValue(r: JsonReader): String? = when (r.peek()) {
        JsonToken.STRING -> r.nextString()
        JsonToken.NUMBER -> { val s = r.nextString(); if (INT_FLOAT.matches(s)) s.substringBefore('.') else s }
        JsonToken.BOOLEAN -> r.nextBoolean().toString()
        JsonToken.NULL -> { r.nextNull(); null }
        else -> { r.skipValue(); null }
    }

    /** category_ids: [12, 45] → "12,45" (Sender in mehreren Kategorien) */
    private fun readIdList(r: JsonReader): String? {
        if (r.peek() != JsonToken.BEGIN_ARRAY) { r.skipValue(); return null }
        val sb = StringBuilder()
        r.beginArray()
        while (r.hasNext()) {
            val v = readValue(r)
            if (!v.isNullOrBlank() && sb.length < 200) { if (sb.isNotEmpty()) sb.append(','); sb.append(v.trim()) }
        }
        r.endArray()
        return if (sb.isEmpty()) null else sb.toString()
    }

    private fun str(v: String?): String {
        if (v == null) return ""
        val s = v.trim()
        return if (s == "0" || s.equals("null", ignoreCase = true) || s == "N/A") "" else s
    }

    private fun firstYear(text: String): Int? = YEAR.find(text)?.value?.toIntOrNull()

    private fun yearFromName(name: String): Int? {
        val m = YEAR_BRACKET.find(name) ?: YEAR_END.find(name) ?: return null
        return firstYear(m.value)
    }

    /** parseInt(v, 10) wie in JavaScript (null = NaN) */
    private fun jsInt(v: String?): Long? {
        if (v == null) return null
        var i = 0
        val s = v
        while (i < s.length && s[i].isWhitespace()) i++
        var neg = false
        if (i < s.length && (s[i] == '+' || s[i] == '-')) { neg = s[i] == '-'; i++ }
        val start = i
        while (i < s.length && s[i] in '0'..'9') i++
        if (i == start) return null
        val digits = s.substring(start, i).take(18)
        val n = digits.toLongOrNull() ?: return null
        return if (neg) -n else n
    }

    /** parseFloat(v) wie in JavaScript (NaN, wenn keine Zahl am Anfang steht) */
    private fun jsFloat(v: String?): Double {
        if (v == null) return Double.NaN
        val s = v.trimStart()
        val m = FLOAT_START.find(s) ?: return Double.NaN
        return m.value.toDoubleOrNull() ?: Double.NaN
    }

    private fun rating(r: String?, r5: String?): Double {
        var v = jsFloat(r)
        if (v > 10 && v <= 100) v /= 10
        if (!(v > 0) || v > 10) v = jsFloat(r5) * 2
        if (!(v > 0) || v > 10) return 0.0
        return Math.round(v * 10) / 10.0
    }

    private fun writeItem(out: Writer, kind: String, f: Map<String, String?>, index: Int, firstInLine: Boolean): Boolean {
        val idRaw = if (kind == "series") f["series_id"] else f["stream_id"]
        val id = jsInt(idRaw) ?: return false
        val idText = idRaw ?: "undefined"
        val cat = f["category_id"] ?: ""
        out.write(if (firstInLine) "[[" else ",[")
        out.write(id.toString())
        when (kind) {
            "live" -> {
                out.write(","); out.write(index.toString())
                out.write(","); quote(out, str(f["name"]).ifEmpty { "Sender $idText" })
                out.write(","); quote(out, str(f["stream_icon"]))
                out.write(","); quote(out, cat)
                out.write(","); quote(out, str(f["epg_channel_id"]))
                // Weitere Kategorien (nur wenn es mehr als die eine gibt)
                val ids = f["category_ids"]
                val moreCats = ids != null && (ids.contains(',') || cat.isEmpty())
                // Nachschauen (Catch-up): Tage, die der Anbieter aufzeichnet (Feld 8; Feld 7 dann leer, wenn keine weiteren Kategorien)
                val ta = str(f["tv_archive"])
                val arch = if (ta == "1" || ta == "true") (jsInt(f["tv_archive_duration"]) ?: 0L) else 0L
                if (moreCats || arch > 0) { out.write(","); quote(out, if (moreCats) ids!! else "") }
                if (arch > 0) { out.write(","); out.write(arch.toString()) }
            }
            "movie" -> {
                val name = str(f["name"]).ifEmpty { "Film $idText" }
                val year = firstYear(str(f["year"])) ?: firstYear(str(f["release_date"])) ?: firstYear(str(f["releaseDate"])) ?: yearFromName(name)
                out.write(","); quote(out, name)
                out.write(","); quote(out, str(f["stream_icon"]))
                out.write(","); quote(out, cat)
                out.write(","); quote(out, str(f["container_extension"]).ifEmpty { "mp4" })
                out.write(","); out.write(year?.toString() ?: "null")
                out.write(","); out.write(num(rating(f["rating"], f["rating_5based"])))
                out.write(","); out.write((jsInt(f["added"]) ?: 0L).toString())
                out.write(","); quote(out, str(f["genre"]).take(80))
            }
            else -> {
                val name = str(f["name"]).ifEmpty { "Serie $idText" }
                val year = firstYear(str(f["releaseDate"])) ?: firstYear(str(f["release_date"])) ?: firstYear(str(f["year"])) ?: yearFromName(name)
                out.write(","); quote(out, name)
                out.write(","); quote(out, str(f["cover"]))
                out.write(","); quote(out, cat)
                out.write(","); out.write(year?.toString() ?: "null")
                out.write(","); out.write(num(rating(f["rating"], f["rating_5based"])))
                out.write(","); out.write((jsInt(f["last_modified"]) ?: 0L).toString())
                // Horror steht bei Serien selten im Genre: an der Beschreibung erkennen (wie mapList in app.js)
                val plot = str(f["plot"])
                val horror = HORROR.containsMatchIn(plot)
                val anime = ANIME.containsMatchIn(plot)
                out.write(","); quote(out, str(f["genre"]).take(80) + (if (horror) " horror" else "") + (if (anime) " anime" else ""))
            }
        }
        out.write("]")
        return true
    }

    private fun num(d: Double): String = if (d == Math.floor(d)) d.toLong().toString() else d.toString()

    private fun quote(out: Writer, s: String) {
        out.write('"'.code)
        for (c in s) {
            when {
                c == '"' -> out.write("\\\"")
                c == '\\' -> out.write("\\\\")
                c == '\n' -> out.write("\\n")
                c == '\r' -> out.write("\\r")
                c == '\t' -> out.write("\\t")
                c < ' ' || c == ' ' || c == ' ' -> out.write(String.format("\\u%04x", c.code))
                else -> out.write(c.code)
            }
        }
        out.write('"'.code)
    }
}
