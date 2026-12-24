package com.anylink.downloader.engine

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local 127.0.0.1 HTTP proxy for TeraBox HLS playlists.
 * Handles both complete authenticated VOD playlists (#EXT-X-ENDLIST) and
 * rolling chunked guest playlists without colliding segment byte ranges.
 */
object TeraBoxHlsProxy {
    private val mirrorHosts = listOf(
        "https://dm.1024tera.com",
        "https://www.1024terabox.com",
        "https://www.terabox.app",
        "https://dm.terabox.app",
        "https://www.1024tera.com",
    )

    private var serverSocket: ServerSocket? = null
    private var workerPool: ExecutorService? = null
    private val running = AtomicBoolean(false)
    private var vodPlaylist: ByteArray = ByteArray(0)
    private val segmentUrls = ConcurrentHashMap<Int, String>()
    private var activeHeaders: Map<String, String> = emptyMap()
    private var activePlaylistHost: String = ""

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
        segmentUrls.clear()
        vodPlaylist = ByteArray(0)
    }

    /**
     * Produces a unique stable identity per TeraBox segment URL (combining path + byte range
     * when present) so distinct chunks inside the same `_NN_ts` file never collide.
     */
    internal fun segmentUniqueKey(absUrl: String): String {
        val parsed = absUrl.toHttpUrlOrNull() ?: return absUrl
        val path = parsed.encodedPath
        val range = parsed.queryParameter("range").orEmpty()
        return if (range.isNotEmpty()) "$path|$range" else absUrl.substringBefore('?')
    }

    internal fun expandFullTsRangeUrl(rawUrl: String): String {
        val u = rawUrl.toHttpUrlOrNull() ?: return rawUrl
        val tsSize = u.queryParameter("ts_size")?.toLongOrNull() ?: return rawUrl
        if (tsSize <= 0L) return rawUrl
        return u.newBuilder()
            .setQueryParameter("range", "0-${tsSize - 1}")
            .setQueryParameter("len", tsSize.toString())
            .build()
            .toString()
    }

    fun startVodPlaylistProxy(
        streamingUrl: String,
        headers: Map<String, String>,
    ): String {
        stop()

        val extinfRegex = Regex("""#EXTINF:([\d.]+)""")
        val parsed = streamingUrl.toHttpUrlOrNull()
        val qualityTypes = listOf(
            "M3U8_AUTO_1080",
            "M3U8_AUTO_720",
            "M3U8_AUTO_480",
            "M3U8_FLV_264_480",
            "M3U8_AUTO_360",
            "M3U8_AUTO_240",
        )
        val mirrorUrls = buildList {
            add(streamingUrl)
            if (parsed != null) {
                for (q in qualityTypes) {
                    val altQ = parsed.newBuilder().setQueryParameter("type", q).build().toString()
                    if (altQ !in this) add(altQ)
                }
                for (m in mirrorHosts) {
                    val mUrl = m.toHttpUrlOrNull() ?: continue
                    val alt = parsed.newBuilder().scheme(mUrl.scheme).host(mUrl.host).build().toString()
                    if (alt !in this) add(alt)
                }
            }
        }

        val collected = linkedMapOf<String, Pair<String, Double>>()
        var workingMirrorUrl = streamingUrl
        var noNewStreak = 0
        var sawEndlist = false

        for (poll in 0 until 20) {
            val pollTarget = if (poll == 0) mirrorUrls[0] else workingMirrorUrl
            var m3u8 = fetchM3u8Text(pollTarget, headers)
                ?: if (poll == 0 || poll < 3) {
                    var found: String? = null
                    for (alt in mirrorUrls) {
                        val t = fetchM3u8Text(alt, headers)
                        if (t != null) {
                            workingMirrorUrl = alt
                            found = t
                            break
                        }
                    }
                    found
                } else null

            if (m3u8 == null) {
                noNewStreak++
                if (collected.isNotEmpty() && noNewStreak >= 3) break
                Thread.sleep(220)
                continue
            }

            // Unwrap master variant playlist if upstream returned #EXT-X-STREAM-INF
            if ("#EXT-X-STREAM-INF" in m3u8) {
                val subLine = m3u8.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() && !it.startsWith("#") }
                if (!subLine.isNullOrBlank()) {
                    val subAbs = workingMirrorUrl.toHttpUrlOrNull()?.resolve(subLine)?.toString() ?: subLine
                    val subTxt = fetchM3u8Text(subAbs, headers)
                    if (subTxt != null) {
                        workingMirrorUrl = subAbs
                        m3u8 = subTxt
                    }
                }
            }

            val beforeCount = collected.size
            var nextDur = 10.0
            for (raw in m3u8.lines()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#EXT-X-ENDLIST", ignoreCase = true)) {
                    sawEndlist = true
                    continue
                }
                if (line.startsWith("#EXTINF", ignoreCase = true)) {
                    nextDur = extinfRegex.find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 10.0
                    continue
                }
                if (line.startsWith("#")) continue
                val absUrl = workingMirrorUrl.toHttpUrlOrNull()?.resolve(line)?.toString() ?: line
                val key = segmentUniqueKey(absUrl)
                collected.putIfAbsent(key, absUrl to nextDur)
                nextDur = 10.0
            }

            if (sawEndlist && collected.isNotEmpty()) break
            if (collected.size > beforeCount) noNewStreak = 0 else noNewStreak++
            if (noNewStreak >= 4 && collected.isNotEmpty()) break
            Thread.sleep(220)
        }

        if (collected.isEmpty()) {
            throw IllegalStateException("TeraBox stream did not return playable HLS video segments — try Download instead.")
        }

        val sb = StringBuilder()
        val maxDur = (collected.values.maxOfOrNull { it.second }?.toInt() ?: 10).coerceAtLeast(1)
        sb.append("#EXTM3U\n")
        sb.append("#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-PLAYLIST-TYPE:VOD\n")
        sb.append("#EXT-X-TARGETDURATION:${maxDur + 2}\n")
        sb.append("#EXT-X-MEDIA-SEQUENCE:0\n")

        segmentUrls.clear()
        collected.values.forEachIndexed { orderIdx, pair ->
            segmentUrls[orderIdx] = pair.first
            sb.append(String.format("#EXTINF:%.3f,\n", pair.second))
            sb.append("/seg?idx=$orderIdx\n")
        }
        sb.append("#EXT-X-ENDLIST\n")

        vodPlaylist = sb.toString().toByteArray(Charsets.UTF_8)
        activeHeaders = headers
        activePlaylistHost = workingMirrorUrl.toHttpUrlOrNull()?.host?.lowercase().orEmpty()

        val srv = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port = srv.localPort
        serverSocket = srv
        val pool = Executors.newCachedThreadPool()
        workerPool = pool
        running.set(true)

        Thread {
            while (running.get() && !srv.isClosed) {
                val client = runCatching { srv.accept() }.getOrNull() ?: break
                pool.execute { handleClient(client) }
            }
        }.start()

        return "http://127.0.0.1:$port/playlist.m3u8"
    }

    private fun fetchM3u8Text(url: String, headers: Map<String, String>): String? {
        return runCatching {
            val reqB = Request.Builder().url(url).header("User-Agent", HostResolvers.USER_AGENT)
            headers.forEach { (k, v) -> if (v.isNotBlank()) reqB.header(k, v) }
            HostResolvers.httpClient.newCall(reqB.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                if (body.trimStart().startsWith("#EXTM3U")) body else null
            }
        }.getOrNull()
    }

    private fun candidateSegmentUrls(baseSegUrl: String): List<String> {
        val u = baseSegUrl.toHttpUrlOrNull() ?: return listOf(baseSegUrl)
        val isTb = HostResolvers.isTeraBoxUrl(baseSegUrl)
        if (!isTb) return listOf(baseSegUrl)
        return buildList {
            add(baseSegUrl)
            for (m in mirrorHosts) {
                val mh = m.toHttpUrlOrNull() ?: continue
                val alt = u.newBuilder().scheme(mh.scheme).host(mh.host).build().toString()
                if (alt !in this) add(alt)
            }
        }
    }

    private fun handleClient(sock: java.net.Socket) {
        sock.use { s ->
            runCatching {
                val reader = s.getInputStream().bufferedReader()
                val reqLine = reader.readLine() ?: return@runCatching
                while (true) {
                    val h = reader.readLine()
                    if (h.isNullOrEmpty()) break
                }
                val path = reqLine.split(" ").getOrNull(1).orEmpty()
                val out = s.getOutputStream()

                if (path.startsWith("/playlist.m3u8")) {
                    val data = vodPlaylist
                    out.write(
                        ("HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/vnd.apple.mpegurl\r\n" +
                            "Content-Length: ${data.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray()
                    )
                    out.write(data)
                    out.flush()
                    return@runCatching
                }

                if (path.startsWith("/seg")) {
                    val idx = path.substringAfter("idx=", "").substringBefore("&").toIntOrNull()
                    val remoteUrl = idx?.let { segmentUrls[it] }
                    if (remoteUrl == null) {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        out.flush()
                        return@runCatching
                    }

                    val candidates = candidateSegmentUrls(remoteUrl)
                    var streamed = false
                    for (cand in candidates.take(4)) {
                        val candHost = cand.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
                        val samePlaylistHost = activePlaylistHost.isNotBlank() && candHost == activePlaylistHost
                        val reqB = Request.Builder().url(cand).header("User-Agent", HostResolvers.USER_AGENT)
                        // Never send TeraBox session cookies to non-TeraBox external video CDN nodes,
                        // while preserving cookies/headers for same-host non-TeraBox HLS streams.
                        if (HostResolvers.isTeraBoxUrl(cand) || samePlaylistHost) {
                            HostResolvers.withOriginIfNeeded(activeHeaders).forEach { (k, v) -> if (v.isNotBlank()) reqB.header(k, v) }
                        } else {
                            activeHeaders["User-Agent"]?.let { reqB.header("User-Agent", it) }
                            activeHeaders["Referer"]?.let { reqB.header("Referer", it) }
                        }
                        val ok = runCatching {
                            HostResolvers.turboHttpClient.newCall(reqB.build()).execute().use { resp ->
                                if (!resp.isSuccessful) return@use false
                                val len = resp.body?.contentLength() ?: -1L
                                val hdr = buildString {
                                    append("HTTP/1.1 200 OK\r\n")
                                    append("Content-Type: video/mp2t\r\n")
                                    if (len >= 0) append("Content-Length: $len\r\n")
                                    append("Connection: close\r\n\r\n")
                                }
                                out.write(hdr.toByteArray())
                                resp.body?.byteStream()?.use { inp ->
                                    val buf = ByteArray(128 * 1024)
                                    while (true) {
                                        val n = inp.read(buf)
                                        if (n <= 0) break
                                        out.write(buf, 0, n)
                                    }
                                }
                                out.flush()
                                true
                            }
                        }.getOrDefault(false)
                        if (ok) {
                            streamed = true
                            break
                        }
                    }
                    if (!streamed) {
                        runCatching {
                            out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
                            out.flush()
                        }
                    }
                }
            }
        }
    }
}
