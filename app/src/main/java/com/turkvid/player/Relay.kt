package com.turkvid.player

import android.util.Base64
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.UUID
import kotlin.concurrent.thread

// Chromecast özel başlık (User-Agent, Referer) gönderemez. Bu küçük sunucu yayını telefon üzerinden,
// oynatıcının başlıklarıyla alıp TV'ye aktarır. Adresteki rastgele anahtarı bilmeyen kullanamaz.
class Relay(private val headers: Map<String, String>) {
    private val token = UUID.randomUUID().toString()
    private val server = ServerSocket(0)
    private val host = NetworkInterface.getNetworkInterfaces().toList()
        .sortedByDescending { it.name.startsWith("wlan") }
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .first { it is Inet4Address && it.isSiteLocalAddress }.hostAddress

    init {
        thread { while (!server.isClosed) runCatching { server.accept() }.onSuccess { s -> thread { runCatching { serve(s) } } } }
    }

    fun stop() = runCatching { server.close() }

    fun address(url: String) = "http://$host:${server.localPort}/$token/" +
        Base64.encodeToString(url.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    // Yönlendirmeler burada izlenir (http <-> https dahil).
    private fun open(start: String, range: String?): HttpURLConnection {
        var url = URL(start)
        var hop = 0
        while (true) {
            val c = url.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000
            c.readTimeout = 20000
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.setRequestProperty("Accept-Encoding", "identity")
            if (range != null) c.setRequestProperty("Range", range)
            val next = if (c.responseCode in 300..399) c.getHeaderField("Location") else null
            if (next == null || ++hop > 5) return c
            c.disconnect()
            url = URL(url, next)
        }
    }

    // Yayının türü adresten anlaşılmadığı için ilk satırına bakılır.
    fun typeOf(url: String): String {
        val c = open(url, null)
        try {
            val start = ByteArray(7)
            val n = c.inputStream.read(start)
            if (n > 0 && String(start, 0, n).startsWith("#EXT")) return "application/x-mpegURL"
            return c.contentType?.substringBefore(';')?.takeIf { it.startsWith("video/") } ?: "video/mp4"
        } finally { c.disconnect() }
    }

    private fun serve(socket: Socket) = socket.use { s ->
        val input = s.getInputStream().bufferedReader()
        val request = input.readLine()?.split(' ') ?: return@use
        var range: String? = null
        while (true) {
            val line = input.readLine()
            if (line.isNullOrEmpty()) break
            if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
        }
        val out = s.getOutputStream()
        fun head(status: String, extra: String) = out.write(("HTTP/1.1 $status\r\nAccess-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Headers: *\r\nAccess-Control-Expose-Headers: *\r\nConnection: close\r\n$extra\r\n").toByteArray())
        if (request[0] == "OPTIONS") return@use head("204 No Content", "")
        val path = request.getOrNull(1)?.removePrefix("/$token/")
        if (path == null || path == request[1]) return@use head("404 Not Found", "")
        val c = open(String(Base64.decode(path, Base64.URL_SAFE)), range)
        try {
            val code = c.responseCode
            if (code >= 400) return@use head("$code Error", "")
            val body = c.inputStream.buffered()
            body.mark(8)
            val start = ByteArray(7)
            val n = body.read(start)
            body.reset()
            if (n > 0 && String(start, 0, n).startsWith("#EXT")) {
                // Liste içindeki bütün adresler de bu sunucudan geçecek biçimde değiştirilir.
                val base = c.url
                fun via(u: String) = address(URL(base, u).toString())
                val list = body.bufferedReader().readText().lineSequence().joinToString("\n") { line ->
                    if (line.startsWith("#")) Regex("URI=\"([^\"]+)\"").replace(line) { "URI=\"${via(it.groupValues[1])}\"" }
                    else if (line.isBlank()) line else via(line.trim())
                }.toByteArray()
                head("200 OK", "Content-Type: application/x-mpegURL\r\nContent-Length: ${list.size}\r\n")
                out.write(list)
            } else {
                // Bazı sunucular video parçasını yanlış türle verir; TS paketi ilk bayttan tanınır.
                val type = if (n > 0 && start[0] == 0x47.toByte()) "video/mp2t" else c.contentType ?: "video/mp4"
                var extra = "Content-Type: $type\r\nAccept-Ranges: bytes\r\n"
                c.getHeaderField("Content-Length")?.let { extra += "Content-Length: $it\r\n" }
                c.getHeaderField("Content-Range")?.let { extra += "Content-Range: $it\r\n" }
                head(if (code == 206) "206 Partial Content" else "200 OK", extra)
                if (request[0] != "HEAD") body.copyTo(out, 1 shl 16)
            }
        } finally { c.disconnect() }
    }
}
