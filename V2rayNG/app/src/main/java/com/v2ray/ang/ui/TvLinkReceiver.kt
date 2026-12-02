package com.v2ray.ang.ui

import java.io.BufferedInputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Cyperio on Android TV: typing a subscription link with a remote is hard, so while the setup screen
 * is open the TV serves one small page on the local network. The TV shows its address as a QR code;
 * the customer opens it on their phone (same Wi-Fi), pastes the link and taps Send, and the TV
 * activates it. Only that page answers, only under a random path, and only while setup is open.
 */
class TvLinkReceiver(private val onLink: (String) -> Unit) {
    private var server: ServerSocket? = null
    private val token = buildString {
        val chars = "abcdefghjkmnpqrstuvwxyz23456789"
        val random = SecureRandom()
        repeat(6) { append(chars[random.nextInt(chars.length)]) }
    }

    /** The address to show (http://192.168.x.y:8686/abc123), or null without a local network. */
    var address: String? = null
        private set

    fun start(): String? {
        stop()
        val ip = localIp() ?: return null
        val socket = (listOf(8686, 8687, 8688, 0)).firstNotNullOfOrNull { port ->
            try {
                ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) }
            } catch (_: Exception) {
                null
            }
        } ?: return null
        server = socket
        address = "http://$ip:${socket.localPort}/$token"
        thread(name = "cyperio-tv-link", isDaemon = true) {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { serve(client) }
            }
        }
        return address
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        address = null
    }

    private fun serve(client: Socket) = client.use { s ->
        try {
            s.soTimeout = 15_000
            val input = BufferedInputStream(s.getInputStream())
            val requestLine = readLine(input) ?: return
            var length = 0
            while (true) {
                val header = readLine(input) ?: return
                if (header.isEmpty()) break
                if (header.startsWith("content-length:", ignoreCase = true)) {
                    length = header.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0).orEmpty()
            val path = parts.getOrNull(1).orEmpty().substringBefore('?')
            when {
                path != "/$token" -> respond(s, 404, "text/plain", "Not found")
                method == "GET" -> respond(s, 200, "text/html", page(sent = null))
                method == "POST" && length in 1..8192 -> {
                    val body = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val n = input.read(body, read, length - read)
                        if (n < 0) break
                        read += n
                    }
                    val link = String(body, 0, read, Charsets.UTF_8).split('&')
                        .firstOrNull { it.startsWith("link=") }
                        ?.let { URLDecoder.decode(it.removePrefix("link="), "UTF-8").trim() }
                        .orEmpty()
                    val ok = Regex("https://[^\\s\"'<>]+").containsMatchIn(link)
                    if (ok) onLink(link)
                    respond(s, 200, "text/html", page(sent = ok))
                }
                else -> respond(s, 400, "text/plain", "Bad request")
            }
        } catch (_: Exception) {
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 4096) return null
            sb.append(c.toChar())
        }
    }

    private fun respond(s: Socket, code: Int, type: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val status = when (code) { 200 -> "OK"; 404 -> "Not Found"; else -> "Bad Request" }
        val head = "HTTP/1.1 $code $status\r\nContent-Type: $type; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        s.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() }
    }

    /** English and Persian on one page: the phone's language is unknown. */
    private fun page(sent: Boolean?): String {
        val message = when (sent) {
            true -> "<p class=ok>Sent. Look at your TV.<br><span dir=rtl>ارسال شد. به تلویزیون نگاه کنید.</span></p>"
            false -> "<p class=err>That is not a subscription link (it starts with https).<br>" +
                "<span dir=rtl>این لینک اشتراک نیست. لینک با https شروع می‌شود.</span></p>"
            null -> ""
        }
        return """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Cyperio TV</title>
<style>body{margin:0;font-family:system-ui,sans-serif;background:#0F172A;color:#F1F5F9;padding:24px}
h1{font-size:22px;margin:0 0 6px}p{color:#94A3B8;line-height:1.5}
textarea{width:100%;box-sizing:border-box;height:110px;border-radius:12px;border:1px solid #334155;
background:#1E293B;color:#F1F5F9;padding:12px;font-size:15px}
button{width:100%;margin-top:12px;height:52px;border:0;border-radius:12px;background:#14B8A6;
color:#042F2E;font-size:17px;font-weight:700}.ok{color:#5EEAD4}.err{color:#F87171}</style></head>
<body><h1>Cyperio TV</h1>
<p>Paste your Cyperio subscription link and tap Send. It goes to your TV.<br>
<span dir="rtl">لینک اشتراک Cyperio را اینجا بچسبانید و «ارسال» را بزنید تا روی تلویزیون فعال شود.</span></p>
$message
<form method="post"><textarea name="link" placeholder="https://..." dir="ltr" required></textarea>
<button type="submit">Send / ارسال</button></form></body></html>"""
    }

    private fun localIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual && !it.name.startsWith("tun") }
            .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }
}
