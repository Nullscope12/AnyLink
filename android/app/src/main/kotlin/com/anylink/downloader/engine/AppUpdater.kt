package com.anylink.downloader.engine

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.anylink.downloader.MainActivity
import com.anylink.downloader.R
import com.anylink.downloader.service.UpdateCheckJobService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

data class AppUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String = "",
    val notes: String = "",
    val mirrorUrls: List<String> = emptyList(),
)

object AppUpdater {
    const val UPDATE_MANIFEST_URL =
        "https://github.com/Nullscope12/AnyLink/releases/latest/download/update.json"
    private const val GITHUB_LATEST_API_URL =
        "https://api.github.com/repos/Nullscope12/AnyLink/releases/latest"
    private const val CHANNEL_ID = "anylink_updates"
    private const val NOTIFICATION_ID = 8766
    private const val JOB_ID = 8766
    private const val PREFS_NAME = "anylink_updater"
    private const val KEY_NOTIFIED_VERSION = "notified_version_code"

    private val jsonParser = Json { ignoreUnknownKeys = true }

    private val _availableUpdate = MutableStateFlow<AppUpdateInfo?>(null)
    val availableUpdate: StateFlow<AppUpdateInfo?> = _availableUpdate.asStateFlow()

    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Float?>(null)
    val downloadProgress: StateFlow<Float?> = _downloadProgress.asStateFlow()

    private val _downloadSpeedBps = MutableStateFlow(0.0)
    val downloadSpeedBps: StateFlow<Double> = _downloadSpeedBps.asStateFlow()

    private val _readyApkFile = MutableStateFlow<File?>(null)
    val readyApkFile: StateFlow<File?> = _readyApkFile.asStateFlow()

    @Volatile
    var waitingForInstallPermission = false

    fun getInstalledVersion(context: Context): Pair<Long, String> {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = PackageInfoCompat.getLongVersionCode(info)
            val name = info.versionName ?: "1.0.0"
            code to name
        }.getOrDefault(1L to "1.0.0")
    }

    fun schedulePeriodicChecks(context: Context) {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val existing = scheduler.getPendingJob(JOB_ID)
        if (existing != null) return
        val job = JobInfo.Builder(
            JOB_ID,
            ComponentName(context.applicationContext, UpdateCheckJobService::class.java),
        )
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(6L * 60L * 60L * 1000L) // Every 6 hours
            .setPersisted(true)
            .build()
        runCatching { scheduler.schedule(job) }
    }

    internal fun parseManifestJson(
        rawJson: String,
        supportedAbis: List<String> = Build.SUPPORTED_ABIS?.toList().orEmpty(),
    ): AppUpdateInfo? {
        val obj = runCatching { jsonParser.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return null
        val code = obj["versionCode"]?.jsonPrimitive?.intOrNull ?: return null
        val name = obj["versionName"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "$code"

        var selectedUrl: String? = null
        var selectedSha = ""
        val mirrors = LinkedHashSet<String>()
        val apksObj = runCatching { obj["apks"]?.jsonObject }.getOrNull()
        if (apksObj != null) {
            val matched = supportedAbis.firstNotNullOfOrNull { abi ->
                runCatching { apksObj[abi]?.jsonObject }.getOrNull()?.takeIf {
                    it["url"]?.jsonPrimitive?.contentOrNull?.startsWith("http") == true
                }
            }
            if (matched != null) {
                selectedUrl = matched["url"]?.jsonPrimitive?.contentOrNull
                selectedSha = matched["sha256"]?.jsonPrimitive?.contentOrNull.orEmpty()
                runCatching { matched["mirrors"]?.jsonArray }.getOrNull()?.forEach { el ->
                    el.jsonPrimitive.contentOrNull?.takeIf { it.startsWith("http") }?.let { mirrors.add(it) }
                }
            }
        }
        runCatching { obj["mirrors"]?.jsonArray }.getOrNull()?.forEach { el ->
            el.jsonPrimitive.contentOrNull?.takeIf { it.startsWith("http") }?.let { mirrors.add(it) }
        }

        val apkUrl = selectedUrl
            ?: obj["apkUrl"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
            ?: return null
        val sha = if (selectedSha.isNotBlank()) selectedSha else obj["sha256"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val notes = obj["notes"]?.jsonPrimitive?.contentOrNull.orEmpty()
        mirrors.remove(apkUrl)
        return AppUpdateInfo(
            versionCode = code,
            versionName = name,
            apkUrl = apkUrl,
            sha256 = sha,
            notes = notes,
            mirrorUrls = mirrors.toList(),
        )
    }

    suspend fun checkForUpdate(
        context: Context,
        notifyIfAvailable: Boolean = true,
        manualCheck: Boolean = false,
    ): AppUpdateInfo? = withContext(Dispatchers.IO) {
        if (_checking.value && !manualCheck) return@withContext _availableUpdate.value
        _checking.value = true
        try {
            val (installedCode, _) = getInstalledVersion(context)
            val remote = fetchRemoteManifest()
            if (remote != null && remote.versionCode.toLong() > installedCode) {
                _availableUpdate.value = remote
                if (notifyIfAvailable) {
                    maybePostUpdateNotification(context, remote)
                }
                remote
            } else {
                if (manualCheck) _availableUpdate.value = null
                null
            }
        } catch (exc: Exception) {
            if (manualCheck) throw exc
            null
        } finally {
            _checking.value = false
        }
    }

    private fun fetchRemoteManifest(): AppUpdateInfo? {
        // 1. Fresh metadata via GitHub Releases REST API (avoids CDN 302 cache lag on releases/latest)
        runCatching {
            val req = Request.Builder()
                .url(GITHUB_LATEST_API_URL)
                .header("User-Agent", HostResolvers.USER_AGENT)
                .header("Accept", "application/vnd.github+json")
                .header("Cache-Control", "no-cache")
                .build()
            HostResolvers.httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val rel = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    val assets = rel["assets"]?.jsonArray.orEmpty()
                    val manifestAssetUrl = assets.firstNotNullOfOrNull { el ->
                        val a = runCatching { el.jsonObject }.getOrNull() ?: return@firstNotNullOfOrNull null
                        if (a["name"]?.jsonPrimitive?.contentOrNull == "update.json") {
                            a["browser_download_url"]?.jsonPrimitive?.contentOrNull
                        } else null
                    }
                    if (!manifestAssetUrl.isNullOrBlank()) {
                        val mReq = Request.Builder()
                            .url(manifestAssetUrl)
                            .header("User-Agent", HostResolvers.USER_AGENT)
                            .header("Cache-Control", "no-cache")
                            .build()
                        HostResolvers.httpClient.newCall(mReq).execute().use { mr ->
                            if (mr.isSuccessful) {
                                parseManifestJson(mr.body?.string().orEmpty())?.let { return it }
                            }
                        }
                    }
                }
            }
        }

        // 2. Fallback to direct static asset URL
        return runCatching {
            val req = Request.Builder()
                .url(UPDATE_MANIFEST_URL)
                .header("User-Agent", HostResolvers.USER_AGENT)
                .header("Cache-Control", "no-cache")
                .build()
            HostResolvers.httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    parseManifestJson(resp.body?.string().orEmpty())
                } else null
            }
        }.getOrNull()
    }

    suspend fun downloadAndPrepareApk(context: Context, info: AppUpdateInfo): File = withContext(Dispatchers.IO) {
        val updatesDir = File(context.filesDir, "updates").apply { mkdirs() }
        val targetPartsName = ".ota_parts_${info.versionCode}_${info.sha256.take(8).ifBlank { "x" }}"
        // Clean stale APKs / old-version partial directories while preserving resumable parts for THIS version
        updatesDir.listFiles()?.forEach { old ->
            if (old.isDirectory && old.name != targetPartsName) old.deleteRecursively()
            else if (old.isFile && (old.name.endsWith(".apk") || old.name.endsWith(".tmp"))) old.delete()
        }
        val destFile = File(updatesDir, "AnyLink-v${info.versionName}.apk")
        _downloadProgress.value = 0f
        _downloadSpeedBps.value = 0.0
        try {
            val candidates = (listOf(info.apkUrl) + info.mirrorUrls).distinct()
            var lastErr: Exception? = null
            var ok = false
            for (cand in candidates) {
                try {
                    downloadApkInternal(
                        rawUrl = cand,
                        destFile = destFile,
                        expectedSha256 = info.sha256,
                        partsDirName = targetPartsName,
                    )
                    ok = true
                    break
                } catch (exc: Exception) {
                    lastErr = exc
                    val msg = exc.message?.lowercase().orEmpty()
                    if ("mismatch" in msg) {
                        // Never keep corrupt chunks when SHA verification fails
                        File(updatesDir, targetPartsName).deleteRecursively()
                    }
                }
            }
            if (!ok) throw (lastErr ?: IOException("Failed to download update"))
            _downloadProgress.value = 1f
            _readyApkFile.value = destFile
            destFile
        } finally {
            _downloadProgress.value = null
            _downloadSpeedBps.value = 0.0
        }
    }

    internal suspend fun downloadApkInternal(
        rawUrl: String,
        destFile: File,
        expectedSha256: String,
        turboThreads: Int = 16,
        chunkSizeBytes: Long = 2L * 1024L * 1024L,
        partsDirName: String? = null,
    ) = withContext(Dispatchers.IO) {
        // Resolve CDN redirect once over IPv4-first HTTP/1.1 client + inspect Range support
        var finalUrl = rawUrl
        var totalSize = -1L
        var supportsRange = false
        runCatching {
            val probeReq = Request.Builder()
                .url(rawUrl)
                .header("User-Agent", HostResolvers.USER_AGENT)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=0-0")
                .build()
            HostResolvers.turboHttpClient.newCall(probeReq).execute().use { resp ->
                if (resp.isSuccessful || resp.code == 206) {
                    finalUrl = resp.request.url.toString()
                    val cr = resp.header("Content-Range")
                    totalSize = cr?.substringAfter('/', "")?.toLongOrNull()
                        ?: resp.header("Content-Length")?.toLongOrNull()
                        ?: -1L
                    supportsRange = resp.code == 206 || resp.header("Accept-Ranges").equals("bytes", ignoreCase = true)
                }
            }
        }

        if (supportsRange && totalSize >= 512L * 1024L && turboThreads > 1) {
            var curThreads = turboThreads.coerceIn(2, 16)
            while (curThreads >= 2) {
                try {
                    downloadTurboParallel(
                        url = finalUrl,
                        destFile = destFile,
                        totalSize = totalSize,
                        expectedSha256 = expectedSha256,
                        threads = curThreads,
                        chunkSizeBytes = chunkSizeBytes.coerceAtLeast(256L * 1024L),
                        partsDirName = partsDirName,
                    )
                    return@withContext
                } catch (exc: Exception) {
                    val msg = exc.message?.lowercase().orEmpty()
                    if ("mismatch" in msg) throw exc
                    if ("range http 200" in msg) break
                    val next = stepDownTurboThreads(curThreads)
                    if (next == curThreads) break
                    curThreads = next
                }
            }
        }

        downloadSingleStream(finalUrl, destFile, expectedSha256)
    }

    private suspend fun downloadTurboParallel(
        url: String,
        destFile: File,
        totalSize: Long,
        expectedSha256: String,
        threads: Int,
        chunkSizeBytes: Long,
        partsDirName: String? = null,
    ) = coroutineScope {
        val parent = destFile.parentFile ?: destFile.absoluteFile.parentFile
        val partDir = File(parent, partsDirName ?: ".ota_parts_${System.currentTimeMillis()}").apply {
            mkdirs()
        }
        val effectiveChunkSize = chunkSizeBytes.coerceAtMost(maxOf(256L * 1024L, totalSize / threads))
        val chunks = mutableListOf<Triple<Int, Long, Long>>()
        var offset = 0L
        var cIdx = 0
        while (offset < totalSize) {
            val end = minOf(offset + effectiveChunkSize - 1L, totalSize - 1L)
            chunks.add(Triple(cIdx, offset, end))
            offset = end + 1L
            cIdx++
        }

        val queue = ConcurrentLinkedQueue(chunks)
        val alreadyOnDisk = chunks.sumOf { (idx, start, end) ->
            val f = File(partDir, "chunk_$idx.tmp")
            if (f.exists()) f.length().coerceAtMost(end - start + 1L) else 0L
        }
        val downloadedBytes = AtomicLong(alreadyOnDisk)
        val sessionBytes = AtomicLong(0L)
        val speedTracker = SlidingSpeedTracker()
        var succeeded = false

        try {
            val reporter = launch {
                while (true) {
                    delay(250)
                    val curTotal = downloadedBytes.get().coerceAtMost(totalSize)
                    val spd = speedTracker.sample(sessionBytes.get())
                    _downloadSpeedBps.value = spd
                    _downloadProgress.value = (curTotal.toFloat() / totalSize.toFloat()).coerceIn(0f, 0.99f)
                }
            }

            try {
                // True HTTP/1.1 multi-socket work-stealing workers (fast sockets absorb extra 2MB chunks)
                (0 until minOf(threads, chunks.size)).map {
                    async(Dispatchers.IO) {
                        while (true) {
                            val item = queue.poll() ?: break
                            val (idx, start, end) = item
                            val partFile = File(partDir, "chunk_$idx.tmp")
                            val expectedLen = end - start + 1L
                            var attempt = 0
                            while (true) {
                                val have = if (partFile.exists()) partFile.length() else 0L
                                if (have >= expectedLen) break
                                val reqStart = start + have
                                try {
                                    val req = Request.Builder()
                                        .url(url)
                                        .header("User-Agent", HostResolvers.USER_AGENT)
                                        .header("Accept-Encoding", "identity")
                                        .header("Range", "bytes=$reqStart-$end")
                                        .build()
                                    HostResolvers.turboHttpClient.newCall(req).execute().use { resp ->
                                        if (resp.code != 206 && !(resp.code == 200 && reqStart == 0L && chunks.size == 1)) {
                                            throw IOException("Range HTTP ${resp.code} on chunk $idx")
                                        }
                                        val body = resp.body ?: throw IOException("Empty chunk body")
                                        java.io.FileOutputStream(partFile, have > 0L).use { fos ->
                                            val buf = ByteArray(256 * 1024)
                                            body.byteStream().use { inp ->
                                                while (true) {
                                                    val n = inp.read(buf)
                                                    if (n <= 0) break
                                                    fos.write(buf, 0, n)
                                                    downloadedBytes.addAndGet(n.toLong())
                                                    sessionBytes.addAndGet(n.toLong())
                                                }
                                            }
                                        }
                                    }
                                    if (partFile.length() >= expectedLen) break
                                } catch (e: Exception) {
                                    val em = e.message?.lowercase().orEmpty()
                                    if ("http 403" in em || "http 429" in em || "http 503" in em || "range http 200" in em) {
                                        throw e
                                    }
                                    attempt++
                                    if (attempt >= 4) throw e
                                    delay(350L * attempt)
                                }
                            }
                        }
                    }
                }.awaitAll()
            } finally {
                reporter.cancel()
            }

            // Assemble chunks sequentially & verify SHA-256
            _downloadSpeedBps.value = 0.0
            _downloadProgress.value = 0.99f
            val digest = MessageDigest.getInstance("SHA-256")
            destFile.outputStream().buffered(512 * 1024).use { out ->
                val buf = ByteArray(256 * 1024)
                chunks.forEach { (idx, _, _) ->
                    val pf = File(partDir, "chunk_$idx.tmp")
                    pf.inputStream().use { inp ->
                        while (true) {
                            val n = inp.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                        }
                    }
                }
            }
            if (expectedSha256.isNotBlank()) {
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha.equals(expectedSha256.trim(), ignoreCase = true)) {
                    destFile.delete()
                    throw IOException("Update verification failed (SHA-256 mismatch)")
                }
            }
            succeeded = true
        } finally {
            // Preserve partial chunks on transient network errors so next Retry resumes cleanly
            if (succeeded || partsDirName == null) {
                partDir.deleteRecursively()
            }
        }
    }

    private fun downloadSingleStream(
        url: String,
        destFile: File,
        expectedSha256: String,
    ) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", HostResolvers.USER_AGENT)
            .header("Accept-Encoding", "identity")
            .build()
        HostResolvers.turboHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Update server returned HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("Empty update response")
            val total = body.contentLength()
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            val startNs = System.nanoTime()
            val buf = ByteArray(256 * 1024)
            destFile.outputStream().buffered(512 * 1024).use { out ->
                body.byteStream().use { inp ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        received += n
                        val elapsed = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.2)
                        _downloadSpeedBps.value = received / elapsed
                        if (total > 0L) {
                            _downloadProgress.value = (received.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                        }
                    }
                }
            }
            if (expectedSha256.isNotBlank()) {
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha.equals(expectedSha256.trim(), ignoreCase = true)) {
                    destFile.delete()
                    throw IOException("Update verification failed (SHA-256 mismatch)")
                }
            }
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            waitingForInstallPermission = true
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(permIntent)
            return false
        }
        waitingForInstallPermission = false
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(installIntent)
        return true
    }

    fun dismissCurrentPrompt() {
        _availableUpdate.value = null
    }

    private fun maybePostUpdateNotification(context: Context, info: AppUpdateInfo) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastNotified = prefs.getInt(KEY_NOTIFIED_VERSION, 0)
        if (lastNotified >= info.versionCode) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AnyLink App Updates",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Notifies when a new AnyLink update is published"
        }
        nm.createNotificationChannel(channel)

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_UPDATE, true)
        }
        val pending = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val bodyText = info.notes.takeIf { it.isNotBlank() }
            ?: "Version ${info.versionName} is ready — tap to update."
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("AnyLink v${info.versionName} Available")
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pending)
            .build()

        nm.notify(NOTIFICATION_ID, notification)
        prefs.edit().putInt(KEY_NOTIFIED_VERSION, info.versionCode).apply()
    }

    const val EXTRA_OPEN_UPDATE = "open_update_dialog"
}
