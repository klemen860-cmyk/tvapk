package com.turkvid.player

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Canlı TV yayın akışı (XMLTV, düz veya .gz).
class Epg(private val dir: File) {
    class Show(val start: Long, val stop: Long, val title: String) {
        private fun hm(t: Long) = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(t))
        fun text() = "${hm(start)}–${hm(stop)}  $title"
        fun percent() = ((System.currentTimeMillis() - start) * 100 / (stop - start)).toInt().coerceIn(0, 100)
    }
    private class Data(val keys: Map<String, String>, val shows: Map<String, List<Show>>)
    @Volatile private var data = Data(mapOf(), mapOf())
    @Volatile private var wantedId = 0

    fun schedule(url: String): List<Show> {
        val d = data
        val now = System.currentTimeMillis()
        return d.shows[d.keys[url]].orEmpty().filter { it.stop > now }
    }
    fun now(url: String) = schedule(url).firstOrNull()?.takeIf { it.start <= System.currentTimeMillis() }

    // Arka planda çağrılır. Önce saklanan akış gösterilir; 12 saatten eskiyse yeniden indirilir.
    @Synchronized
    fun load(id: Int, list: File, live: Set<String>, manual: String, fallback: String?, changed: () -> Unit) {
        if (wantedId != id) return
        // Önce elle girilen adres(ler), sonra M3U başındakiler (M3U'da yoksa Xtream sunucusununki).
        val listed = headerSources(list).ifEmpty { listOfNotNull(fallback) }
        val sources = (manual.split(',') + listed).map { it.trim() }.filter { it != "" }.distinct()
        if (sources.isEmpty()) {
            data = Data(mapOf(), mapOf())
            changed()
            return
        }
        val cache = File(dir, "epg_$id.txt")
        val stamp = "S\t${sources.hashCode()}"
        val saved = runCatching { read(cache, stamp) }.getOrNull()
        if (saved != null && wantedId == id) { data = saved; changed() }
        // Liste güncellendiyse (dosyası akıştan yeniyse) 12 saat beklenmez, akış hemen yeniden indirilir.
        if (saved != null && cache.lastModified() >= list.lastModified() &&
            System.currentTimeMillis() - cache.lastModified() < 12 * 3600_000L) return
        // Adresler sırayla denenir; sonrakiler yalnız henüz eşleşmeyen kanalları tamamlar.
        val all = channels(list, live)
        val keys = HashMap<String, String>()
        val shows = HashMap<String, List<Show>>()
        var failed = false
        for ((i, source) in sources.withIndex()) {
            val left = all.filterKeys { it !in keys }
            if (left.isEmpty()) break
            // Bir adres açılmazsa diğerleri yine yüklenir.
            val part = runCatching { download(source, left) }.onFailure { failed = true }.getOrNull() ?: continue
            // Farklı kaynaklardaki aynı kanal kimlikleri karışmasın diye sıra numarası eklenir.
            part.keys.forEach { (url, key) -> keys[url] = "$i|$key" }
            part.shows.forEach { (key, value) -> shows["$i|$key"] = value }
        }
        val fresh = Data(keys, shows)
        if (fresh.shows.isEmpty()) return
        cache.bufferedWriter().use { w ->
            w.write("$stamp\n")
            fresh.keys.forEach { (url, key) -> w.write("U\t$url\t$key\n") }
            fresh.shows.forEach { (key, shows) ->
                shows.forEach { w.write("P\t$key\t${it.start}\t${it.stop}\t${it.title}\n") }
            }
        }
        // Eksik kalan akış 12 saat beklemeden bir sonraki açılışta yeniden denenir.
        if (failed) cache.setLastModified(0)
        if (wantedId == id) { data = fresh; changed() }
    }

    // M3U başındaki (ilk #EXTINF'ten önceki) url-tvg / x-tvg-url / tvg-url adresleri.
    private fun headerSources(list: File): List<String> {
        val attribute = Regex("(?:url-tvg|x-tvg-url|tvg-url)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"']+))", RegexOption.IGNORE_CASE)
        return list.useLines { lines ->
            lines.takeWhile { !it.trimStart().startsWith("#EXTINF") }
                .flatMap { attribute.findAll(it) }
                .flatMap { m -> m.groupValues.drop(1).joinToString("").split(',') }
                .map { it.trim() }.filter { it != "" }.toList()
        }
    }

    fun select(id: Int) {
        if (wantedId != id) data = Data(mapOf(), mapOf())
        wantedId = id
    }

    private fun read(file: File, stamp: String): Data {
        val keys = HashMap<String, String>()
        val shows = HashMap<String, ArrayList<Show>>()
        file.useLines { lines ->
            lines.forEachIndexed { i, line ->
                val p = line.split('\t')
                if (i == 0) check(line == stamp)
                else if (p[0] == "U") keys[p[1]] = p[2]
                else shows.getOrPut(p[1]) { ArrayList() }.add(Show(p[2].toLong(), p[3].toLong(), p[4]))
                Unit
            }
        }
        return Data(keys, shows)
    }

    // "TR: Kanal D FHD" ile "kanal d" aynı sayılır.
    private fun norm(s: String) = s.replace('İ', 'i').replace('I', 'i').lowercase(Locale.ROOT).replace('ı', 'i')
        .replace(Regex("^\\s*tr\\s*[:|\\-]"), "")
        .replace(Regex("\\b(4k|uhd|fhd|hd|sd|hevc|h265|1080p|720p)\\b"), "")
        .filter { it.isLetterOrDigit() || it == '+' }

    // Her canlı adres için eşleşme adayları: tvg-id, tvg-name, kanal adı.
    private fun channels(list: File, live: Set<String>): Map<String, List<String>> {
        val out = HashMap<String, List<String>>()
        var info = ""
        list.useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line.startsWith("#EXTINF")) info = line
                else if (line in live) {
                    fun attr(k: String) = Regex("$k=\"([^\"]*)\"").find(info)?.groupValues?.get(1).orEmpty()
                    out[line] = listOf(attr("tvg-id"), attr("tvg-name"), info.substringAfterLast(','))
                        .map { norm(it) }.filter { it != "" }
                }
            }
        }
        return out
    }

    private fun download(source: String, channels: Map<String, List<String>>): Data {
        var address = if (source.contains("://")) source else "http://$source"
        var connection: HttpURLConnection
        var hops = 0
        while (true) {
            connection = URL(address).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", UA)
            connection.connectTimeout = 30000
            connection.readTimeout = 120000
            if (connection.responseCode !in listOf(301, 302, 303, 307, 308)) break
            check(++hops < 10)
            address = URL(URL(address), connection.getHeaderField("Location")).toString()
        }
        val raw = connection.inputStream.buffered()
        raw.mark(2)
        val gzip = raw.read() == 0x1f && raw.read() == 0x8b
        raw.reset()
        (if (gzip) java.util.zip.GZIPInputStream(raw) else raw).use { return parse(it, channels) }
    }

    private fun parse(input: java.io.InputStream, channels: Map<String, List<String>>): Data {
        val wanted = channels.values.flatten().toHashSet()
        val ids = HashMap<String, MutableList<String>>()     // XMLTV kanal kimliği -> eşleşen adaylar
        val shows = HashMap<String, ArrayList<Show>>()
        val from = System.currentTimeMillis() - 3 * 3600_000L
        val until = System.currentTimeMillis() + 36 * 3600_000L
        val zoned = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.ROOT)
        val local = SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT)
        fun time(s: String?) = s?.let { (if (it.length > 14) zoned else local).parse(it)?.time }
        val x = Xml.newPullParser()
        x.setInput(input, null)
        var channel = ""
        var start = 0L
        var stop = 0L
        while (x.next() != XmlPullParser.END_DOCUMENT) {
            if (x.eventType != XmlPullParser.START_TAG) continue
            when (x.name) {
                "channel" -> {
                    channel = x.getAttributeValue(null, "id").orEmpty()
                    val n = norm(channel)
                    if (n in wanted) ids.getOrPut(channel) { ArrayList() }.add(n)
                }
                "display-name" -> {
                    val n = norm(x.nextText())
                    if (n in wanted) ids.getOrPut(channel) { ArrayList() }.add(n)
                }
                "programme" -> {
                    channel = x.getAttributeValue(null, "channel").orEmpty()
                    start = time(x.getAttributeValue(null, "start")) ?: 0L
                    stop = time(x.getAttributeValue(null, "stop")) ?: 0L
                }
                "title" -> {
                    if (channel !in ids || stop <= maxOf(from, start) || start > until) continue
                    val title = x.nextText().replace(Regex("\\s+"), " ").trim()
                    val list = shows.getOrPut(channel) { ArrayList() }
                    if (list.lastOrNull()?.start != start) list.add(Show(start, stop, title))
                }
            }
        }
        val byKey = HashMap<String, String>()
        ids.forEach { (id, names) -> if (id in shows) names.forEach { byKey.putIfAbsent(it, id) } }
        val keys = HashMap<String, String>()
        channels.forEach { (url, c) -> c.firstNotNullOfOrNull { byKey[it] }?.let { keys[url] = it } }
        shows.values.forEach { l -> l.sortBy { it.start } }
        return Data(keys, shows.filterKeys { it in keys.values })
    }
}
