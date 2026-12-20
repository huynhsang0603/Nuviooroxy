package com.nuvio.tv.ui.screens.player

import android.util.LruCache
import kotlinx.coroutines.*
import okhttp3.*
import java.io.*
import java.net.*
import java.util.concurrent.*

object LocalHlsPool {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val isLowRamDevice: Boolean by lazy {
        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        maxHeapMb <= 192L
    }

    private val client = OkHttpClient.Builder()
        .dns(com.nuvio.tv.core.network.IPv4FirstDns())
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = if (isLowRamDevice) 2 else 3 })
        .connectionPool(ConnectionPool(3, 30, TimeUnit.SECONDS))
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val cache = object : LruCache<String, ByteArray>(
        if (isLowRamDevice) 5 * 1024 * 1024 else 10 * 1024 * 1024
    ) {
        override fun sizeOf(k: String, v: ByteArray) = v.size
    }

    private val inflight = ConcurrentHashMap<String, CompletableDeferred<ByteArray?>>()

    private var srv: ServerSocket? = null
    private var port = 0
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    @Synchronized
    private fun ensureStarted(): Int {
        if (srv != null && !srv!!.isClosed && port > 0) return port
        val socket = ServerSocket(0)
        srv = socket
        port = socket.localPort

        scope.launch {
            while (!socket.isClosed) {
                try {
                    val clientSock = socket.accept()
                    launch { handleClient(clientSock) }
                } catch (_: Exception) {
                    break
                }
            }
        }
        return port
    }

       private fun isEveningPeak(): Boolean {
        val cal = java.util.Calendar.getInstance()
        val minutes = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        return minutes >= 18 * 60 + 30 // Bật từ 18:30 đến 23:59
    }

    fun wrapUrl(m3u8Url: String, referer: String): String {
        if (!isEveningPeak()) return m3u8Url
        val localPort = ensureStarted()
        val encU = URLEncoder.encode(m3u8Url, "UTF-8")
        val encR = URLEncoder.encode(referer, "UTF-8")
        return "http://127.0.0.1:$localPort/m3u8?u=$encU&r=$encR"
    }

    
    fun wrapUrl(m3u8Url: String, referer: String): String {
        val localPort = ensureStarted()
        val encU = URLEncoder.encode(m3u8Url, "UTF-8")
        val encR = URLEncoder.encode(referer, "UTF-8")
        return "http://127.0.0.1:$localPort/m3u8?u=$encU&r=$encR"
    }

    fun clear() {
        inflight.values.forEach { it.cancel() }
        inflight.clear()
        cache.evictAll()
    }

    private fun handleClient(sock: Socket) {
        sock.use { s ->
            try {
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return

                val pathAndQuery = parts[1]
                val params = parseQuery(pathAndQuery.substringAfter("?", ""))
                val targetUrl = params["u"] ?: return
                val referer = params["r"] ?: "https://vsmov.com"

                if (pathAndQuery.startsWith("/m3u8")) {
                    serveM3u8(s, targetUrl, referer)
                } else if (pathAndQuery.startsWith("/seg")) {
                    serveSegment(s, targetUrl, referer)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun serveM3u8(sock: Socket, m3u8Url: String, referer: String) {
        val bytes = fetchBytes(m3u8Url, referer)
        if (bytes == null) {
            sendEmpty(sock, 502)
            return
        }

        val text = String(bytes, Charsets.UTF_8)
        val baseUrl = m3u8Url.substringBeforeLast("/") + "/"
        val originUrl = Regex("https?://[^/]+").find(m3u8Url)?.value ?: ""
        val encR = URLEncoder.encode(referer, "UTF-8")
        val segmentUrls = mutableListOf<String>()

        val rewritten = text.lines().joinToString("\n") { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) {
                rawLine
            } else {
                val absUrl = when {
                    line.startsWith("http", ignoreCase = true) -> line
                    line.startsWith("/") -> "$originUrl$line"
                    else -> "$baseUrl$line"
                }
                val encU = URLEncoder.encode(absUrl, "UTF-8")
                if (absUrl.contains(".m3u8", ignoreCase = true)) {
                    "http://127.0.0.1:$port/m3u8?u=$encU&r=$encR"
                } else {
                    segmentUrls.add(absUrl)
                    "http://127.0.0.1:$port/seg?u=$encU&r=$encR"
                }
            }
        }

        if (segmentUrls.isNotEmpty()) {
            prefetchList(segmentUrls.take(if (isLowRamDevice) 1 else 2), referer)        }

        val outBytes = rewritten.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/vnd.apple.mpegurl\r\n" +
            "Content-Length: ${outBytes.size}\r\n" +
            "Connection: close\r\n\r\n"

        val out = sock.getOutputStream()
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(outBytes)
        out.flush()
    }

    private suspend fun fetchOrJoin(target: String, ref: String): ByteArray? {
        cache.get(target)?.let { return it }
        val promise = CompletableDeferred<ByteArray?>()
        inflight.putIfAbsent(target, promise)?.let { return it.await() }
        return try {
            fetchBytes(target, ref)?.also { cache.put(target, it) }.also { promise.complete(it) }
        } finally {
            inflight.remove(target)
        }
    }

        private fun serveSegment(sock: Socket, segUrl: String, referer: String) {
        val isJump = cache.get(segUrl) == null && !inflight.containsKey(segUrl)
        if (isJump) {
            inflight.keys.filter { it != segUrl }.forEach { inflight.remove(it)?.cancel() }
            client.dispatcher.cancelAll()
        }
        prefetchNextByPattern(segUrl, if (isLowRamDevice) 1 else 2, referer)


        val data = runBlocking { fetchOrJoin(segUrl, referer) }
        if (data == null) {
            sendEmpty(sock, 502)
            return
        }

        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: video/mp2t\r\n" +
            "Content-Length: ${data.size}\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Connection: close\r\n\r\n"

        val out = sock.getOutputStream()
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(data)
        out.flush()
        cache.remove(segUrl)
    }

private fun trimFakeHeader(buf: ByteArray): ByteArray {
    if (buf.size < 376 || buf[0] == 0x47.toByte()) return buf
    for (idx in 1 until minOf(buf.size - 188, 4096)) {
        if (buf[idx] == 0x47.toByte() && buf[idx + 188] == 0x47.toByte()) {
            return buf.copyOfRange(idx, buf.size)
        }
    }
    return buf
}

        
    private fun prefetchNextByPattern(currentUrl: String, count: Int, referer: String) {
        val match = Regex("""(\d+)(\.(?:ts|png|jpg).*)$""", RegexOption.IGNORE_CASE).find(currentUrl) ?: return
        val numStr = match.groupValues[1]
        val suffix = match.groupValues[2]
        val prefix = currentUrl.substring(0, match.range.first)
        val currentNum = numStr.toLongOrNull() ?: return

        val nextUrls = (1..count).map { offset ->
            val nextNumStr = (currentNum + offset).toString().padStart(numStr.length, '0')
            "$prefix$nextNumStr$suffix"
        }
        prefetchList(nextUrls, referer)
    }

    private fun prefetchList(urls: List<String>, referer: String) {
        for (url in urls) {
            if (cache.get(url) != null || inflight.containsKey(url)) continue
            scope.launch {
                fetchOrJoin(url, referer)
            }
        }
    }

    private fun fetchBytes(url: String, referer: String): ByteArray? {
        val origin = Regex("https?://[^/]+").find(referer)?.value ?: "https://vsmov.com"
        repeat(2) { attempt ->
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", UA)
                    .header("Accept", "*/*")
                    .header("Origin", origin)
                    .header("Referer", if (referer.endsWith("/")) referer else "$referer/")
                    .build()
                client.newCall(req).execute().use { res ->
                    if (res.isSuccessful) return res.body?.bytes()
                }
            } catch (_: Exception) {
            }
            if (attempt == 0) Thread.sleep(300L)
        }
        return null
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        return query.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                k to v
            } else null
        }.toMap()
    }

private fun cleanTsBytes(data: ByteArray): ByteArray {
    if (data.size < 376 || data[0] == 0x47.toByte()) return data
    for (pos in 1 until minOf(data.size - 188, 4096)) {
        if (data[pos] == 0x47.toByte() && data[pos + 188] == 0x47.toByte()) {
            return data.copyOfRange(pos, data.size)
        }
    }
    return data
}

    
    private fun sendEmpty(sock: Socket, code: Int) {
        try {
            val resp = "HTTP/1.1 $code Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
        } catch (_: Exception) {
        }
    }
}
