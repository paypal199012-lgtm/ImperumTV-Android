package tv.imperum.app

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL

/**
 * TEST „Auf Fernseher“: Sender per DLNA (UPnP AV) an einen Fernseher im WLAN schicken.
 * Der Fernseher holt sich den Sender dann selbst – das Handy ist frei.
 */
object TvCast {
    class Device(val id: String, val name: String, val control: URL)

    private val devices = java.util.concurrent.ConcurrentHashMap<String, Device>()
    @Volatile private var scanning = false

    /** Sucht Fernseher; Ergebnis als JSON-Liste [{id,name}] */
    fun scan(ctx: Context, ip: String, done: (String) -> Unit) {
        if (scanning) return
        scanning = true
        Thread {
            val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mlock = try { wifi?.createMulticastLock("tvcast")?.apply { setReferenceCounted(false); acquire() } } catch (e: Throwable) { null }
            try {
                val locs = ssdp(ip)
                val threads = locs.map { loc -> Thread { describe(loc)?.let { devices[it.id] = it } }.apply { start() } }
                threads.forEach { it.join(5000) }
            } catch (e: Throwable) {
            } finally {
                try { mlock?.release() } catch (e: Throwable) { }
                scanning = false
            }
            val arr = JSONArray()
            devices.values.sortedBy { it.name }.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name)) }
            done(arr.toString())
        }.start()
    }

    private fun localIp(): Inet4Address? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("eth")) }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress }
    } catch (e: Throwable) { null }

    private fun ssdp(extra: String): Set<String> {
        val locs = HashSet<String>()
        val sock = DatagramSocket()
        try {
            sock.soTimeout = 200
            fun send(ip: String, st: String) {
                val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\nUSER-AGENT: Android UPnP/1.1 ImperumTV/1.0\r\n\r\n"
                val b = msg.toByteArray()
                try { sock.send(DatagramPacket(b, b.size, InetAddress.getByName(ip), 1900)) } catch (e: Throwable) { }
            }
            fun receive(ms: Long) {
                val end = System.currentTimeMillis() + ms
                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < end) {
                    val p = DatagramPacket(buf, buf.size)
                    try { sock.receive(p) } catch (e: Throwable) { continue }
                    val text = String(p.data, 0, p.length)
                    for (line in text.split("\r\n")) {
                        val i = line.indexOf(':')
                        if (i > 0 && line.substring(0, i).trim().equals("location", true)) locs.add(line.substring(i + 1).trim())
                    }
                }
            }
            val st1 = "urn:schemas-upnp-org:device:MediaRenderer:1"
            val st2 = "urn:schemas-upnp-org:service:AVTransport:1"
            send("239.255.255.250", st1); send("239.255.255.250", st2)
            if (extra.isNotBlank()) { send(extra, st1); send(extra, st2); send(extra, "ssdp:all") }
            localIp()?.address?.let { me ->
                for (i in 1..254) {
                    if (i == (me[3].toInt() and 0xFF)) continue
                    send("${me[0].toInt() and 0xFF}.${me[1].toInt() and 0xFF}.${me[2].toInt() and 0xFF}.$i", st1)
                    if (i % 32 == 0) receive(50)
                }
            }
            receive(3000)
        } finally { sock.close() }
        return locs
    }

    private fun tag(s: String, t: String): String? {
        val a = s.indexOf("<$t>"); if (a < 0) return null
        val b = s.indexOf("</$t>", a); if (b < 0) return null
        return s.substring(a + t.length + 2, b).trim()
    }

    private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun describe(loc: String): Device? = try {
        val u = URL(loc)
        val c = u.openConnection() as HttpURLConnection
        c.connectTimeout = 3000; c.readTimeout = 4000
        val xml = c.inputStream.bufferedReader().use { it.readText() }
        c.disconnect()
        var control: String? = null
        var from = 0
        while (true) {
            val s = xml.indexOf("<service>", from); if (s < 0) break
            val e = xml.indexOf("</service>", s); if (e < 0) break
            val block = xml.substring(s, e)
            if (block.contains("AVTransport")) { control = tag(block, "controlURL"); break }
            from = e + 10
        }
        if (control == null) null else {
            val base = tag(xml, "URLBase")?.let { try { URL(it) } catch (e: Throwable) { null } } ?: u
            Device(loc, unescape(tag(xml, "friendlyName") ?: (u.host ?: "Fernseher")), URL(base, control))
        }
    } catch (e: Throwable) { null }

    /** Rückgabe: Fehlermeldung oder null = ok */
    private fun soap(dev: Device, action: String, args: String): String? = try {
        val c = dev.control.openConnection() as HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 8000
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        c.setRequestProperty("SOAPACTION", "\"urn:schemas-upnp-org:service:AVTransport:1#$action\"")
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID>$args</u:$action></s:Body></s:Envelope>"
        c.outputStream.use { it.write(body.toByteArray()) }
        val code = c.responseCode
        val res = if (code == 200) null else {
            val t = try { c.errorStream?.bufferedReader()?.use { it.readText() } ?: "" } catch (e: Throwable) { "" }
            "HTTP $code" + (tag(t, "errorDescription")?.let { " – $it" } ?: "")
        }
        c.disconnect()
        res
    } catch (e: Throwable) { e.message ?: "Fehler" }

    private fun mime(url: String): String {
        val l = url.lowercase().substringBefore('?')
        return when {
            l.endsWith(".mp4") || l.endsWith(".m4v") -> "video/mp4"
            l.endsWith(".mkv") -> "video/x-matroska"
            l.endsWith(".avi") -> "video/x-msvideo"
            l.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            else -> "video/mpeg"
        }
    }

    /** Sender an den Fernseher schicken; done(ok, Name des Fernsehers bzw. Fehlermeldung) */
    fun play(id: String, url: String, title: String, done: (Boolean, String) -> Unit) {
        val dev = devices[id] ?: run { done(false, "Fernseher nicht mehr gefunden"); return }
        Thread {
            val meta = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"0\" parentID=\"-1\" restricted=\"1\"><dc:title>${esc(title)}</dc:title><upnp:class>object.item.videoItem</upnp:class><res protocolInfo=\"http-get:*:${mime(url)}:*\">${esc(url)}</res></item></DIDL-Lite>"
            soap(dev, "Stop", "")
            var err = soap(dev, "SetAVTransportURI", "<CurrentURI>${esc(url)}</CurrentURI><CurrentURIMetaData>${esc(meta)}</CurrentURIMetaData>")
            if (err != null) err = soap(dev, "SetAVTransportURI", "<CurrentURI>${esc(url)}</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>")
            if (err == null) err = soap(dev, "Play", "<Speed>1</Speed>")
            done(err == null, err ?: dev.name)
        }.start()
    }

    fun stop(id: String) {
        val dev = devices[id] ?: return
        Thread { soap(dev, "Stop", "") }.start()
    }
}
