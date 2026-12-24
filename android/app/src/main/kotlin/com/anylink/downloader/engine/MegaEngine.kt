package com.anylink.downloader.engine

import com.anylink.downloader.model.PlaylistEntry
import com.anylink.downloader.model.ProbeResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM MEGA.nz client implementing:
 * - Single-file & legacy share links (/file/<h>#<k>, /#!<h>!<k>)
 * - Recursive multi-folder shares (/folder/<h>#<k>, /#F!<h>!<k>, /folder/<h>#<k>/folder/<sub>, /file/<node>)
 * - AES-128-ECB node key & AES-128-CBC attribute decryption
 * - Seekable/resumable AES-128-CTR decryption at arbitrary byte offsets
 */
object MegaEngine {
    private val jsonParser = Json { ignoreUnknownKeys = true }
    private val jsonMedia = "application/json".toMediaType()
    private val reqSeq = AtomicInteger(1)
    private const val API_ENDPOINT = "https://g.api.mega.co.nz/cs"

    internal sealed class MegaLink {
        data class FileShare(val fileHandle: String, val keyB64: String) : MegaLink()
        data class FolderShare(
            val folderHandle: String,
            val masterKeyB64: String,
            val targetNodeHandle: String? = null,
            val targetIsFile: Boolean = false,
        ) : MegaLink()
    }

    internal data class MegaSpec(
        val isFolderNode: Boolean,
        val primaryHandle: String,
        val nodeHandle: String?,
        val keyBytes: ByteArray,
    )

    internal data class MegaDownloadInfo(
        val cdnUrl: String,
        val fileSize: Long,
        val fileName: String,
        val aesKey: ByteArray,
        val nonce: ByteArray,
    )

    fun isMegaUrl(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return host == "mega.nz" || host.endsWith(".mega.nz") || host == "mega.co.nz" || host.endsWith(".mega.co.nz")
    }

    internal fun base64UrlDecode(raw: String): ByteArray {
        val clean = raw.trim()
            .replace('-', '+')
            .replace('_', '/')
            .replace("\n", "")
            .replace("\r", "")
        val pad = (4 - (clean.length % 4)) % 4
        return Base64.getDecoder().decode(clean + "=".repeat(pad))
    }

    internal fun base64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    internal fun parseMegaUrl(rawUrl: String): MegaLink? {
        val trimmed = rawUrl.trim()
        // New format: https://mega.nz/file/<handle>#<key>
        Regex("""mega\.(?:co\.)?nz/file/([A-Za-z0-9_-]+)#([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(trimmed)?.let { m ->
                return MegaLink.FileShare(m.groupValues[1], m.groupValues[2])
            }
        // New folder format with optional /file/<node> or /folder/<sub>:
        // https://mega.nz/folder/<handle>#<key>[/(file|folder)/<target>]
        Regex(
            """mega\.(?:co\.)?nz/folder/([A-Za-z0-9_-]+)#([A-Za-z0-9_-]+)(?:/(file|folder)/([A-Za-z0-9_-]+))?""",
            RegexOption.IGNORE_CASE,
        ).find(trimmed)?.let { m ->
            val targetType = m.groupValues.getOrNull(3).orEmpty().lowercase()
            val targetId = m.groupValues.getOrNull(4)?.takeIf { it.isNotBlank() }
            return MegaLink.FolderShare(
                folderHandle = m.groupValues[1],
                masterKeyB64 = m.groupValues[2],
                targetNodeHandle = targetId,
                targetIsFile = targetType == "file",
            )
        }
        // Legacy file format: https://mega.nz/#!<handle>!<key>
        Regex("""mega\.(?:co\.)?nz/#!([A-Za-z0-9_-]+)!([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(trimmed)?.let { m ->
                return MegaLink.FileShare(m.groupValues[1], m.groupValues[2])
            }
        // Legacy folder format: https://mega.nz/#F!<handle>!<key>[!<target>]
        Regex("""mega\.(?:co\.)?nz/#F!([A-Za-z0-9_-]+)!([A-Za-z0-9_-]+)(?:!([A-Za-z0-9_-]+))?""", RegexOption.IGNORE_CASE)
            .find(trimmed)?.let { m ->
                return MegaLink.FolderShare(
                    folderHandle = m.groupValues[1],
                    masterKeyB64 = m.groupValues[2],
                    targetNodeHandle = m.groupValues.getOrNull(3)?.takeIf { it.isNotBlank() },
                    targetIsFile = false,
                )
            }
        return null
    }

    internal fun encodeFileSpec(fileHandle: String, key32B64: String): String =
        "f:$fileHandle:$key32B64"

    internal fun encodeFolderNodeSpec(folderHandle: String, nodeHandle: String, key32B64: String): String =
        "n:$folderHandle:$nodeHandle:$key32B64"

    internal fun parseMegaSpec(spec: String): MegaSpec? {
        val parts = spec.split(':')
        return when {
            parts.size == 3 && parts[0] == "f" -> {
                val key = runCatching { base64UrlDecode(parts[2]) }.getOrNull() ?: return null
                if (key.size < 32) return null
                MegaSpec(isFolderNode = false, primaryHandle = parts[1], nodeHandle = null, keyBytes = key.copyOf(32))
            }
            parts.size == 4 && parts[0] == "n" -> {
                val key = runCatching { base64UrlDecode(parts[3]) }.getOrNull() ?: return null
                if (key.size < 32) return null
                MegaSpec(isFolderNode = true, primaryHandle = parts[1], nodeHandle = parts[2], keyBytes = key.copyOf(32))
            }
            else -> null
        }
    }

    /**
     * Splits a decrypted 32-byte MEGA file key into (16-byte AES key, 8-byte CTR nonce).
     */
    internal fun unpackFileKey(key32: ByteArray): Pair<ByteArray, ByteArray> {
        require(key32.size >= 32) { "MEGA file key must be 32 bytes" }
        val aesKey = ByteArray(16) { i -> (key32[i].toInt() xor key32[i + 16].toInt()).toByte() }
        val nonce = key32.copyOfRange(16, 24)
        return aesKey to nonce
    }

    internal fun decryptNodeKey(encryptedKey: ByteArray, masterKey16: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(masterKey16.copyOf(16), "AES"))
        return cipher.doFinal(encryptedKey)
    }

    internal fun decryptAttributes(encryptedAttr: ByteArray, aesKey16: ByteArray): String? {
        if (encryptedAttr.size < 16 || encryptedAttr.size % 16 != 0) return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey16.copyOf(16), "AES"), IvParameterSpec(ByteArray(16)))
            val plain = cipher.doFinal(encryptedAttr)
            val txt = String(plain, Charsets.UTF_8).trimEnd('\u0000', ' ', '\t', '\r', '\n')
            if (!txt.startsWith("MEGA{")) return@runCatching null
            val jsonStr = txt.removePrefix("MEGA")
            val obj = jsonParser.parseToJsonElement(jsonStr).jsonObject
            obj["n"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /**
     * Creates an AES-128-CTR decryption cipher positioned cleanly at any arbitrary byteOffset
     * (supports HTTP Range mid-file resume and ExoPlayer seeking).
     */
    internal fun createCtrCipher(aesKey16: ByteArray, nonce8: ByteArray, byteOffset: Long = 0L): Cipher {
        val safeOffset = byteOffset.coerceAtLeast(0L)
        val blockIndex = safeOffset / 16L
        val blockRemainder = (safeOffset % 16L).toInt()
        val iv = ByteArray(16)
        System.arraycopy(nonce8, 0, iv, 0, 8)
        for (i in 0 until 8) {
            iv[15 - i] = ((blockIndex ushr (i * 8)) and 0xFFL).toByte()
        }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey16.copyOf(16), "AES"), IvParameterSpec(iv))
        if (blockRemainder > 0) {
            // Advance keystream to match exact sub-block offset
            cipher.update(ByteArray(blockRemainder))
        }
        return cipher
    }

    private fun friendlyMegaError(code: Int): String = when (code) {
        -2 -> "Invalid MEGA link or decryption key"
        -3 -> "MEGA servers are busy — please try again shortly"
        -4 -> "MEGA rate limit reached — please wait a moment and retry"
        -9 -> "MEGA file or folder was deleted or does not exist"
        -11 -> "Access denied by MEGA for this link"
        -14 -> "Invalid MEGA decryption key"
        -16 -> "MEGA link has been blocked or removed"
        -17 -> "MEGA transfer quota exceeded — pause and resume later or switch network"
        -18 -> "MEGA file is temporarily unavailable — retry shortly"
        else -> "MEGA API error (code $code)"
    }

    private fun callMegaApi(payload: JsonArray, folderHandle: String? = null): JsonElement {
        val id = reqSeq.incrementAndGet()
        val apiUrl = buildString {
            append("$API_ENDPOINT?id=$id")
            if (!folderHandle.isNullOrBlank()) append("&n=$folderHandle")
        }
        val req = Request.Builder()
            .url(apiUrl)
            .post(payload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", HostResolvers.USER_AGENT)
            .header("Content-Type", "application/json")
            .build()
        HostResolvers.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("MEGA HTTP ${resp.code}")
            }
            val raw = resp.body?.string().orEmpty().trim()
            val elem = jsonParser.parseToJsonElement(raw)
            if (elem is JsonPrimitive && elem.intOrNull != null && elem.intOrNull!! < 0) {
                throw IOException(friendlyMegaError(elem.intOrNull!!))
            }
            if (elem is JsonArray && elem.isNotEmpty()) {
                val first = elem[0]
                if (first is JsonPrimitive && first.intOrNull != null && first.intOrNull!! < 0) {
                    throw IOException(friendlyMegaError(first.intOrNull!!))
                }
                if (first is JsonObject && (first["e"]?.jsonPrimitive?.intOrNull ?: 0) < 0) {
                    throw IOException(friendlyMegaError(first["e"]!!.jsonPrimitive.intOrNull!!))
                }
                return first
            }
            throw IOException("Unexpected MEGA API response")
        }
    }

    fun resolveMega(rawUrl: String): ProbeResult {
        val link = parseMegaUrl(rawUrl)
            ?: throw IllegalStateException("Invalid MEGA link format. Make sure the full link including #key is pasted.")

        return when (link) {
            is MegaLink.FileShare -> resolveSingleFile(rawUrl, link)
            is MegaLink.FolderShare -> resolveFolderShare(rawUrl, link)
        }
    }

    private fun resolveSingleFile(rawUrl: String, link: MegaLink.FileShare): ProbeResult {
        val rawKey = runCatching { base64UrlDecode(link.keyB64) }.getOrNull()
            ?: throw IllegalStateException("Invalid MEGA file key")
        if (rawKey.size < 32) {
            throw IllegalStateException("MEGA file key is incomplete — copy the full link including #key")
        }
        val (aesKey, _) = unpackFileKey(rawKey)
        val payload = buildJsonArray {
            add(
                buildJsonObject {
                    put("a", JsonPrimitive("g"))
                    put("g", JsonPrimitive(1))
                    put("p", JsonPrimitive(link.fileHandle))
                }
            )
        }
        val obj = callMegaApi(payload).jsonObject
        val size = obj["s"]?.jsonPrimitive?.longOrNull ?: 0L
        val atB64 = obj["at"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val fname = runCatching { decryptAttributes(base64UrlDecode(atB64), aesKey) }.getOrNull()
            ?.let { HostResolvers.sanitizeFilename(it, "mega_file") }
            ?: "mega_${link.fileHandle}"
        val spec = encodeFileSpec(link.fileHandle, base64UrlEncode(rawKey.copyOf(32)))
        val ext = fname.substringAfterLast('.', "").lowercase()
        val isVideo = ext in setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "ts", "3gp", "flv")
        val isAudio = ext in setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
        return ProbeResult(
            kind = if (isVideo || isAudio) "video" else "direct",
            url = rawUrl,
            sourceUrl = rawUrl,
            title = fname.substringBeforeLast('.'),
            filename = fname,
            filesize = size.takeIf { it > 0L },
            extractor = "MEGA",
            supportsResume = true,
            directUrl = null,
            megaSpec = spec,
        )
    }

    private data class MegaNode(
        val handle: String,
        val parent: String,
        val type: Int,
        val size: Long,
        val name: String,
        val rawFileKey: ByteArray?,
    )

    private fun resolveFolderShare(rawUrl: String, link: MegaLink.FolderShare): ProbeResult {
        val masterKey = runCatching { base64UrlDecode(link.masterKeyB64) }.getOrNull()
            ?: throw IllegalStateException("Invalid MEGA folder key")
        if (masterKey.size < 16) {
            throw IllegalStateException("MEGA folder key is incomplete — copy the full link including #key")
        }
        val masterKey16 = masterKey.copyOf(16)
        val payload = buildJsonArray {
            add(
                buildJsonObject {
                    put("a", JsonPrimitive("f"))
                    put("c", JsonPrimitive(1))
                    put("r", JsonPrimitive(1))
                    put("ca", JsonPrimitive(1))
                }
            )
        }
        val respObj = callMegaApi(payload, folderHandle = link.folderHandle).jsonObject
        val nodesArr = respObj["f"]?.jsonArray
            ?: throw IllegalStateException("MEGA folder returned no file listing")

        val nodeMap = linkedMapOf<String, MegaNode>()
        var rootFolderHandle: String? = null
        for (el in nodesArr) {
            val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
            val handle = obj["h"]?.jsonPrimitive?.contentOrNull ?: continue
            val parent = obj["p"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val type = obj["t"]?.jsonPrimitive?.intOrNull ?: continue
            if (type != 0 && type != 1) continue
            val size = obj["s"]?.jsonPrimitive?.longOrNull ?: 0L
            val encKeyB64 = obj["k"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .split('/')
                .mapNotNull { seg -> seg.substringAfter(':', "").takeIf { it.isNotBlank() } }
                .firstOrNull { candidate ->
                    val decoded = runCatching { base64UrlDecode(candidate) }.getOrNull()
                    decoded != null && (decoded.size == 16 || decoded.size == 32)
                } ?: continue
            val encKeyBytes = runCatching { base64UrlDecode(encKeyB64) }.getOrNull() ?: continue
            val decKey = runCatching { decryptNodeKey(encKeyBytes, masterKey16) }.getOrNull() ?: continue
            val attrAesKey = if (type == 0 && decKey.size >= 32) {
                unpackFileKey(decKey).first
            } else {
                decKey.copyOf(16)
            }
            val atB64 = obj["a"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val name = runCatching { decryptAttributes(base64UrlDecode(atB64), attrAesKey) }.getOrNull()
                ?.let { HostResolvers.sanitizeFilename(it, if (type == 1) "folder" else "mega_file") }
                ?: if (type == 1) "Folder" else "mega_$handle"

            if (type == 1 && rootFolderHandle == null) {
                rootFolderHandle = handle
            }
            nodeMap[handle] = MegaNode(
                handle = handle,
                parent = parent,
                type = type,
                size = size,
                name = name,
                rawFileKey = if (type == 0 && decKey.size >= 32) decKey.copyOf(32) else null,
            )
        }

        // Compute relative folder path for any node, optionally anchored to a targeted subfolder handle
        val anchorHandle = if (link.targetNodeHandle != null && !link.targetIsFile && nodeMap[link.targetNodeHandle]?.type == 1) {
            link.targetNodeHandle
        } else {
            rootFolderHandle
        }

        fun isDescendantOf(node: MegaNode, ancestor: String): Boolean {
            var cur: String? = node.handle
            var steps = 0
            while (!cur.isNullOrBlank() && steps < 25) {
                if (cur == ancestor) return true
                cur = nodeMap[cur]?.parent
                steps++
            }
            return false
        }

        fun folderPathFor(fileNode: MegaNode): String {
            val parts = mutableListOf<String>()
            var cur = fileNode.parent
            var steps = 0
            while (cur.isNotBlank() && cur != anchorHandle && steps < 25) {
                val pNode = nodeMap[cur] ?: break
                parts.add(pNode.name)
                cur = pNode.parent
                steps++
            }
            return parts.reversed().joinToString("/")
        }

        val allFiles = nodeMap.values.filter { node ->
            node.type == 0 && node.rawFileKey != null && when {
                link.targetIsFile && link.targetNodeHandle != null -> node.handle == link.targetNodeHandle
                link.targetNodeHandle != null && !link.targetIsFile && anchorHandle != null -> isDescendantOf(node, anchorHandle)
                else -> true
            }
        }
        if (allFiles.isEmpty()) {
            throw IllegalStateException("No downloadable files found inside this MEGA folder")
        }

        val entries = allFiles.map { fn ->
            val relFolder = if (link.targetIsFile) "" else folderPathFor(fn)
            val keyB64 = base64UrlEncode(fn.rawFileKey!!)
            val spec = encodeFolderNodeSpec(link.folderHandle, fn.handle, keyB64)
            PlaylistEntry(
                id = fn.handle,
                title = fn.name,
                url = "https://mega.nz/folder/${link.folderHandle}#${link.masterKeyB64}/file/${fn.handle}",
                filesize = fn.size.takeIf { it > 0L },
                isDirect = false,
                folderPath = relFolder,
                megaSpec = spec,
            )
        }.sortedWith(compareBy({ it.folderPath.lowercase() }, { it.title.lowercase() }))

        val rootTitle = anchorHandle?.let { nodeMap[it]?.name }?.takeIf { it.isNotBlank() } ?: "MEGA Folder"
        val first = entries.first()
        if (entries.size == 1) {
            val ext = first.title.substringAfterLast('.', "").lowercase()
            val isPlayable = ext in setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "ts", "3gp", "flv", "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
            return ProbeResult(
                kind = if (isPlayable) "video" else "direct",
                url = first.url,
                sourceUrl = rawUrl,
                title = first.title.substringBeforeLast('.'),
                filename = first.title,
                filesize = first.filesize,
                extractor = "MEGA",
                supportsResume = true,
                megaSpec = first.megaSpec,
            )
        }

        val totalSize = entries.mapNotNull { it.filesize }.takeIf { it.isNotEmpty() }?.sum()
        val distinctFolders = entries.map { it.folderPath }.filter { it.isNotBlank() }.distinct().size
        val summaryTitle = if (distinctFolders > 0) {
            "$rootTitle ($distinctFolders folders · ${entries.size} files)"
        } else {
            "$rootTitle (${entries.size} files)"
        }
        return ProbeResult(
            kind = "direct",
            url = rawUrl,
            sourceUrl = rawUrl,
            title = summaryTitle,
            filename = first.title,
            filesize = totalSize,
            extractor = "MEGA",
            isPlaylist = true,
            playlistEntries = entries,
            supportsResume = true,
            megaSpec = first.megaSpec,
        )
    }

    internal fun fetchDownloadInfo(specRaw: String): MegaDownloadInfo {
        val spec = parseMegaSpec(specRaw)
            ?: throw IOException("Invalid MEGA download reference")
        val (aesKey, nonce) = unpackFileKey(spec.keyBytes)
        val payload = buildJsonArray {
            add(
                buildJsonObject {
                    put("a", JsonPrimitive("g"))
                    put("g", JsonPrimitive(1))
                    if (spec.isFolderNode && !spec.nodeHandle.isNullOrBlank()) {
                        put("n", JsonPrimitive(spec.nodeHandle))
                    } else {
                        put("p", JsonPrimitive(spec.primaryHandle))
                    }
                }
            )
        }
        val obj = callMegaApi(payload, folderHandle = if (spec.isFolderNode) spec.primaryHandle else null).jsonObject
        val cdnUrl = obj["g"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
            ?: throw IOException("MEGA did not return a download URL (quota or link restriction)")
        val size = obj["s"]?.jsonPrimitive?.longOrNull ?: 0L
        val atB64 = obj["at"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val fname = runCatching { decryptAttributes(base64UrlDecode(atB64), aesKey) }.getOrNull()
            ?.let { HostResolvers.sanitizeFilename(it, "mega_file") }
            ?: "mega_file"
        return MegaDownloadInfo(
            cdnUrl = cdnUrl,
            fileSize = size,
            fileName = fname,
            aesKey = aesKey,
            nonce = nonce,
        )
    }
}

/**
 * Local 127.0.0.1 HTTP Range proxy that decrypts MEGA AES-128-CTR streams on the fly,
 * enabling smooth ExoPlayer inline playback and seeking without downloading full files first.
 */
object MegaStreamProxy {
    private var serverSocket: ServerSocket? = null
    private var workerPool: ExecutorService? = null
    private val running = AtomicBoolean(false)
    @Volatile
    private var activeInfo: MegaEngine.MegaDownloadInfo? = null

    @Synchronized
    fun stop() {
        running.set(false)
        activeInfo = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
    }

    fun startProxy(megaSpec: String): String {
        stop()
        val info = MegaEngine.fetchDownloadInfo(megaSpec)
        activeInfo = info
        val srv = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = srv.localPort
        val pool = Executors.newCachedThreadPool()
        serverSocket = srv
        workerPool = pool
        running.set(true)

        pool.execute {
            while (running.get() && !srv.isClosed) {
                val sock = runCatching { srv.accept() }.getOrNull() ?: break
                pool.execute { handleClient(sock) }
            }
        }
        val safeExt = info.fileName.substringAfterLast('.', "mp4").lowercase().ifBlank { "mp4" }
        return "http://127.0.0.1:$port/mega_stream.$safeExt"
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            val info = activeInfo ?: return
            val reader = sock.getInputStream().bufferedReader()
            val reqLine = reader.readLine() ?: return
            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(':').trim()
                }
            }
            val total = info.fileSize
            var start = 0L
            var end = if (total > 0L) total - 1L else -1L
            var isPartial = false
            if (!rangeHeader.isNullOrBlank() && total > 0L) {
                val m = Regex("""bytes=(\d*)-(\d*)""").find(rangeHeader)
                if (m != null) {
                    val sStr = m.groupValues[1]
                    val eStr = m.groupValues[2]
                    if (sStr.isNotEmpty()) {
                        start = sStr.toLongOrNull()?.coerceIn(0L, total - 1L) ?: 0L
                        end = eStr.toLongOrNull()?.coerceIn(start, total - 1L) ?: (total - 1L)
                        isPartial = true
                    }
                }
            }
            val contentLen = if (end >= start && total > 0L) (end - start + 1L) else -1L
            val isHead = reqLine.startsWith("HEAD ", ignoreCase = true)
            val ext = info.fileName.substringAfterLast('.', "mp4").lowercase()
            val mime = when (ext) {
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "mp3" -> "audio/mpeg"
                "m4a", "aac" -> "audio/mp4"
                "ogg", "opus" -> "audio/ogg"
                "wav" -> "audio/wav"
                "flac" -> "audio/flac"
                else -> "video/mp4"
            }

            val out = sock.getOutputStream()
            val hdr = buildString {
                if (isPartial) append("HTTP/1.1 206 Partial Content\r\n") else append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: $mime\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (contentLen >= 0L) append("Content-Length: $contentLen\r\n")
                if (isPartial && total > 0L) append("Content-Range: bytes $start-$end/$total\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(hdr.toByteArray(Charsets.US_ASCII))
            if (isHead) {
                out.flush()
                return
            }

            val reqB = Request.Builder()
                .url(info.cdnUrl)
                .header("User-Agent", HostResolvers.USER_AGENT)
            if (isPartial && end >= start) {
                reqB.header("Range", "bytes=$start-$end")
            } else if (start > 0L) {
                reqB.header("Range", "bytes=$start-")
            }
            runCatching {
                HostResolvers.httpClient.newCall(reqB.build()).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) return@use
                    val inp = resp.body?.byteStream() ?: return@use
                    val cipher = MegaEngine.createCtrCipher(info.aesKey, info.nonce, start)
                    val buf = ByteArray(128 * 1024)
                    while (running.get()) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        val dec = cipher.update(buf, 0, n)
                        if (dec != null && dec.isNotEmpty()) {
                            out.write(dec)
                        }
                    }
                    val fin = cipher.doFinal()
                    if (fin != null && fin.isNotEmpty()) out.write(fin)
                    out.flush()
                }
            }
        }
    }
}
