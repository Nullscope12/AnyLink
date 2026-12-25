package com.anylink.downloader.engine

import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import com.anylink.downloader.model.AppSettings
import com.anylink.downloader.model.ChunkState
import com.anylink.downloader.model.DownloadJob
import com.anylink.downloader.model.DownloadMode
import com.anylink.downloader.model.JobStatus
import com.anylink.downloader.model.ProbeResult
import com.anylink.downloader.service.DownloadForegroundService
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

class DownloadManager(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val settingsFile = File(appContext.filesDir, "anylink_settings.json")
    private val jobsFile = File(appContext.filesDir, "anylink_jobs.json")
    private val jobsLock = Any()
    @Volatile
    private var lastJobsSaveMs = 0L

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _jobs = MutableStateFlow<List<DownloadJob>>(loadJobs())
    val jobs: StateFlow<List<DownloadJob>> = _jobs.asStateFlow()

    private val _networkOnline = MutableStateFlow(true)
    val networkOnline: StateFlow<Boolean> = _networkOnline.asStateFlow()

    @Volatile
    var sessionTeraboxNdus: String = ""

    private val activeTasks = ConcurrentHashMap<String, Job>()
    private val chunkMap = ConcurrentHashMap<String, List<ChunkState>>()
    private val networkPausedIds = ConcurrentHashMap.newKeySet<String>()
    private var concurrencySemaphore = Semaphore(_settings.value.maxConcurrent.coerceIn(1, 10))

    init {
        registerNetworkCallback()
    }

    private fun loadJobs(): List<DownloadJob> {
        return runCatching {
            if (!jobsFile.exists()) return emptyList()
            val decoded = json.decodeFromString(
                ListSerializer(DownloadJob.serializer()),
                jobsFile.readText(),
            )
            decoded.map { job ->
                if (job.isActive) {
                    job.copy(
                        status = JobStatus.PAUSED,
                        statusDetail = "Paused — tap Resume",
                        speedBps = 0.0,
                        etaSeconds = null,
                    )
                } else {
                    job
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistJobs(immediate: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!immediate && now - lastJobsSaveMs < 1200L) return
        lastJobsSaveMs = now
        val snapshot = _jobs.value.take(150)
        scope.launch {
            synchronized(jobsLock) {
                runCatching {
                    val tmp = File(jobsFile.parentFile, "${jobsFile.name}.tmp")
                    tmp.writeText(json.encodeToString(ListSerializer(DownloadJob.serializer()), snapshot))
                    tmp.renameTo(jobsFile)
                }
            }
        }
    }

    private fun loadSettings(): AppSettings {
        return runCatching {
            if (settingsFile.exists()) {
                val parsed = json.decodeFromString<AppSettings>(settingsFile.readText())
                val upgraded = when {
                    parsed.settingsVersion < 2 -> parsed.copy(
                        turboThreads = 16,
                        maxConcurrent = 5,
                        settingsVersion = 3,
                    )
                    parsed.settingsVersion < 3 -> parsed.copy(
                        maxConcurrent = if (parsed.maxConcurrent == 3) 5 else parsed.maxConcurrent,
                        settingsVersion = 3,
                    )
                    else -> parsed
                }
                if (upgraded != parsed) {
                    runCatching { settingsFile.writeText(json.encodeToString(AppSettings.serializer(), upgraded)) }
                }
                upgraded
            } else {
                AppSettings()
            }
        }.getOrDefault(AppSettings())
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value).let {
            it.copy(
                turboThreads = it.turboThreads.coerceIn(1, 16),
                maxConcurrent = it.maxConcurrent.coerceIn(1, 10),
                settingsVersion = 3,
            )
        }
        _settings.value = next
        concurrencySemaphore = Semaphore(next.maxConcurrent)
        runCatching {
            settingsFile.writeText(json.encodeToString(AppSettings.serializer(), next))
        }
    }

    private fun isNetworkOnlineNow(cm: ConnectivityManager): Boolean {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun triggerAutoResumePausedJobs() {
        if (!_settings.value.autoResumeOnNetwork || networkPausedIds.isEmpty()) return
        val toResume = networkPausedIds.toList()
        networkPausedIds.clear()
        scope.launch {
            delay(1000)
            toResume.forEach { id ->
                val job = _jobs.value.firstOrNull { it.id == id }
                if (job != null && job.status == JobStatus.PAUSED) {
                    resumeDownload(id)
                }
            }
        }
    }

    private fun registerNetworkCallback() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        _networkOnline.value = isNetworkOnlineNow(cm)

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                _networkOnline.value = true
                triggerAutoResumePausedJobs()
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val hasNet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                _networkOnline.value = hasNet
                if (hasNet) triggerAutoResumePausedJobs()
            }

            override fun onLost(network: Network) {
                val stillOnline = isNetworkOnlineNow(cm)
                _networkOnline.value = stillOnline
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(callback)
        }.onFailure {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            runCatching { cm.registerNetworkCallback(req, callback) }
        }
    }

    private fun isTransientNetworkError(exc: Throwable): Boolean {
        if (exc is SocketTimeoutException || exc is SocketException ||
            exc is UnknownHostException || exc is SSLException || exc is IOException
        ) {
            return true
        }
        val msg = exc.message?.lowercase().orEmpty()
        if (Regex("""http\s*(?:400|401|403|404|410|416|451)""").containsMatchIn(msg)) {
            return false
        }
        return listOf(
            "timed out", "timeout", "connection reset", "broken pipe",
            "unable to resolve host", "failed to connect", "network is unreachable",
            "unexpected end of stream", "connection abort", "socket", "eof",
            "ssl", "unable to download", "urlopen error", "reset by peer",
            "http 502", "http 504",
        ).any { it in msg }
    }

    fun getPublicDownloadRoot(): File {
        val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(base, "AnyLink")
        if (!dir.exists()) dir.mkdirs()
        return if (dir.canWrite() || dir.mkdirs()) {
            dir
        } else {
            File(appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "AnyLink").apply { mkdirs() }
        }
    }

    private fun subfolderForJob(mode: DownloadMode, filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase()
        return when {
            mode == DownloadMode.AUDIO_MP3 || ext in setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav") -> "Music"
            ext in setOf("jpg", "jpeg", "png", "webp", "gif") -> "Pictures"
            mode == DownloadMode.VIDEO || ext in setOf("mp4", "mkv", "webm", "mov", "avi", "m4v") -> "Videos"
            else -> "Files"
        }
    }

    private fun sanitizeSubFolderSegments(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split('/', '\\')
            .map { seg -> HostResolvers.sanitizeFilename(seg, "").trim() }
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .take(6)
    }

    private fun targetDirForJob(mode: DownloadMode, filename: String, subFolder: String? = null): File {
        val root = getPublicDownloadRoot()
        var dir = if (_settings.value.autoSortFolders) {
            File(root, subfolderForJob(mode, filename))
        } else {
            root
        }
        for (seg in sanitizeSubFolderSegments(subFolder)) {
            dir = File(dir, seg)
        }
        return dir.apply { mkdirs() }
    }

    private data class SaveOutputResult(
        val filepath: String?,
        val contentUri: String?,
        val filename: String,
        val locationLabel: String,
    )

    private fun findOrCreateSafSubdir(
        treeUri: Uri,
        parentDocUri: Uri,
        subName: String,
    ): Uri? {
        val resolver = appContext.contentResolver
        val parentDocId = DocumentsContract.getDocumentId(parentDocUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        runCatching {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val mime = cursor.getString(mimeIdx)
                    val name = cursor.getString(nameIdx)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR && name.equals(subName, ignoreCase = true)) {
                        val docId = cursor.getString(idIdx)
                        return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    }
                }
            }
        }
        return runCatching {
            DocumentsContract.createDocument(
                resolver,
                parentDocUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                subName,
            )
        }.getOrNull()
    }

    private fun saveStagedFileToDestination(
        stagedFile: File,
        mode: DownloadMode,
        desiredName: String,
        subFolder: String? = null,
    ): SaveOutputResult {
        val safeName = HostResolvers.sanitizeFilename(desiredName)
        val extraSegments = sanitizeSubFolderSegments(subFolder)
        val customTreeStr = _settings.value.customSaveTreeUri?.takeIf { it.isNotBlank() }
        if (customTreeStr != null) {
            val savedCustom = runCatching {
                val treeUri = Uri.parse(customTreeStr)
                val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                var targetDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
                val pathLabels = mutableListOf<String>()
                val subName = if (_settings.value.autoSortFolders) subfolderForJob(mode, safeName) else null
                if (!subName.isNullOrBlank()) {
                    targetDocUri = findOrCreateSafSubdir(treeUri, targetDocUri, subName) ?: targetDocUri
                    pathLabels.add(subName)
                }
                for (seg in extraSegments) {
                    val createdSub = findOrCreateSafSubdir(treeUri, targetDocUri, seg)
                    if (createdSub != null) {
                        targetDocUri = createdSub
                        pathLabels.add(seg)
                    }
                }
                val ext = safeName.substringAfterLast('.', "").lowercase()
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                val createdUri = DocumentsContract.createDocument(
                    appContext.contentResolver,
                    targetDocUri,
                    mime,
                    safeName,
                ) ?: throw IOException("Could not create document in selected folder")
                appContext.contentResolver.openOutputStream(createdUri)?.use { out ->
                    stagedFile.inputStream().use { inp ->
                        inp.copyTo(out, 128 * 1024)
                    }
                } ?: throw IOException("Could not open selected folder for writing")
                val baseLabel = _settings.value.customSaveLabel?.takeIf { it.isNotBlank() } ?: "Selected Folder"
                val locLabel = if (pathLabels.isNotEmpty()) "$baseLabel/${pathLabels.joinToString("/")}" else baseLabel
                SaveOutputResult(
                    filepath = null,
                    contentUri = createdUri.toString(),
                    filename = safeName,
                    locationLabel = locLabel,
                )
            }.getOrNull()
            if (savedCustom != null) return savedCustom
        }

        val targetDir = targetDirForJob(mode, safeName, subFolder)
        val finalDest = uniqueFile(targetDir, safeName)
        stagedFile.copyTo(finalDest, overwrite = true)
        notifyMediaScanner(finalDest)
        val locLabel = if (extraSegments.isNotEmpty()) extraSegments.joinToString("/") else targetDir.name
        return SaveOutputResult(
            filepath = finalDest.absolutePath,
            contentUri = null,
            filename = finalDest.name,
            locationLabel = locLabel,
        )
    }

    private fun uniqueFile(dir: File, filename: String): File {
        dir.mkdirs()
        val safe = HostResolvers.sanitizeFilename(filename)
        val candidate = File(dir, safe)
        if (!candidate.exists()) return candidate
        val stem = safe.substringBeforeLast('.', safe)
        val ext = if ('.' in safe) ".${safe.substringAfterLast('.')}" else ""
        var idx = 1
        while (true) {
            val alt = File(dir, "$stem ($idx)$ext")
            if (!alt.exists()) return alt
            idx++
        }
    }

    fun enqueueFromProbe(
        probe: ProbeResult,
        mode: DownloadMode,
        formatId: String? = null,
        customFilename: String? = null,
        mp3Bitrate: String = _settings.value.defaultMp3Bitrate,
        turboThreads: Int = _settings.value.turboThreads,
        trimStart: String? = null,
        trimEnd: String? = null,
        downloadSubtitles: Boolean = false,
        saveThumbnail: Boolean = false,
    ): DownloadJob {
        val baseName = customFilename?.takeIf { it.isNotBlank() } ?: probe.filename
        val adjustedFilename = when (mode) {
            DownloadMode.AUDIO_MP3 -> "${baseName.substringBeforeLast('.')}.mp3"
            DownloadMode.VIDEO -> if ('.' !in baseName) "$baseName.mp4" else baseName
            DownloadMode.DIRECT -> baseName
        }
        val existing = _jobs.value.firstOrNull {
            it.url == probe.url && it.mode == mode && (it.isActive || it.status == JobStatus.PAUSED)
        }
        if (existing != null) return existing

        val pickedHttpUrl = formatId?.takeIf { it.startsWith("http") && mode != DownloadMode.AUDIO_MP3 }
        val nonDefaultSelector = formatId != null && !formatId.startsWith("http") && formatId != "bestvideo+bestaudio/best"
        val resolvedJobUrl = pickedHttpUrl ?: probe.url
        val resolvedDirectUrl = pickedHttpUrl ?: if (nonDefaultSelector) null else probe.directUrl
        val pickedFormatSize = when {
            mode == DownloadMode.AUDIO_MP3 -> 0L
            !formatId.isNullOrBlank() -> probe.formats.firstOrNull { it.formatId == formatId }?.filesize ?: if (nonDefaultSelector) 0L else (probe.filesize ?: 0L)
            else -> probe.filesize ?: 0L
        }
        val saveDir = targetDirForJob(mode, adjustedFilename)
        val id = UUID.randomUUID().toString().replace("-", "").take(10)
        val job = DownloadJob(
            id = id,
            url = resolvedJobUrl,
            title = probe.title,
            filename = adjustedFilename,
            mode = mode,
            formatId = formatId,
            mp3Bitrate = mp3Bitrate,
            status = JobStatus.QUEUED,
            statusDetail = "Queued",
            totalBytes = pickedFormatSize,
            saveDir = saveDir.absolutePath,
            thumbnail = probe.thumbnail,
            engine = probe.extractor,
            supportsResume = probe.supportsResume,
            turboThreads = turboThreads.coerceIn(1, 16),
            trimStart = trimStart?.takeIf { it.isNotBlank() },
            trimEnd = trimEnd?.takeIf { it.isNotBlank() },
            downloadSubtitles = downloadSubtitles,
            saveThumbnail = saveThumbnail,
            directUrl = resolvedDirectUrl,
            alternateStreamUrl = probe.alternateStreamUrl,
            requestHeaders = probe.requestHeaders,
            megaSpec = probe.megaSpec,
        )
        _jobs.update { listOf(job) + it }
        persistJobs(immediate = true)
        launchJob(job.id)
        syncForegroundService()
        return job
    }

    fun enqueueUrlQuick(
        url: String,
        mode: DownloadMode = DownloadMode.VIDEO,
        customTitle: String? = null,
        directUrl: String? = null,
        alternateStreamUrl: String? = null,
        formatId: String? = null,
        mp3Bitrate: String = _settings.value.defaultMp3Bitrate,
        filesize: Long? = null,
        thumbnail: String? = null,
        engine: String = "auto",
        requestHeaders: Map<String, String> = emptyMap(),
        megaSpec: String? = null,
        subFolder: String? = null,
    ): DownloadJob {
        val cleanUrl = url.trim()
        val existing = _jobs.value.firstOrNull {
            it.url == cleanUrl && it.mode == mode && (it.isActive || it.status == JobStatus.PAUSED)
        }
        if (existing != null) return existing

        val guessedName = HostResolvers.extractFilenameFromHeaders(directUrl ?: cleanUrl, null, null)
        val rawName = customTitle?.takeIf { it.isNotBlank() }?.let { HostResolvers.sanitizeFilename(it) }
            ?: guessedName
        val finalName = when (mode) {
            DownloadMode.AUDIO_MP3 -> "${rawName.substringBeforeLast('.')}.mp3"
            DownloadMode.VIDEO -> if ('.' !in rawName) "$rawName.mp4" else rawName
            DownloadMode.DIRECT -> rawName
        }
        val id = UUID.randomUUID().toString().replace("-", "").take(10)
        val job = DownloadJob(
            id = id,
            url = cleanUrl,
            title = customTitle?.takeIf { it.isNotBlank() }?.substringBeforeLast('.') ?: guessedName.substringBeforeLast('.'),
            filename = finalName,
            mode = mode,
            formatId = formatId,
            mp3Bitrate = mp3Bitrate,
            status = JobStatus.QUEUED,
            statusDetail = if (directUrl != null || megaSpec != null || engine != "auto") "Queued" else "Analyzing & starting...",
            totalBytes = filesize ?: 0L,
            saveDir = targetDirForJob(mode, finalName, subFolder).absolutePath,
            thumbnail = thumbnail,
            engine = engine,
            supportsResume = directUrl != null || megaSpec != null,
            turboThreads = _settings.value.turboThreads.coerceIn(1, 16),
            directUrl = directUrl,
            alternateStreamUrl = alternateStreamUrl,
            requestHeaders = requestHeaders,
            megaSpec = megaSpec,
            subFolder = subFolder?.takeIf { it.isNotBlank() },
        )
        _jobs.update { listOf(job) + it }
        persistJobs(immediate = true)
        launchJob(job.id)
        syncForegroundService()
        return job
    }

    private fun launchJob(jobId: String) {
        activeTasks[jobId]?.cancel()
        val task = scope.launch {
            concurrencySemaphore.withPermit {
                executeJob(jobId)
            }
        }
        activeTasks[jobId] = task
    }

    private suspend fun executeJob(jobId: String) {
        var attempt = 0
        while (true) {
            val current = getJob(jobId) ?: return
            if (current.status == JobStatus.PAUSED || current.status == JobStatus.CANCELLED) return

            try {
                // Auto-probe if no directUrl / engine resolved yet (or if job points at a multi-server cloud host page)
                var job = current
                val needsCloudReprobe = job.directUrl == null && job.megaSpec == null && job.engine.lowercase() in setOf(
                    "hubcloud", "hubdrive", "4khdhub", "vidbox", "mediafire", "gdflix", "filepress", "vcloud", "fastdl",
                )
                if (job.directUrl == null && job.megaSpec == null && (job.engine == "auto" || needsCloudReprobe)) {
                    updateJob(jobId) { it.copy(status = JobStatus.PROBING, statusDetail = "Resolving media stream...") }
                    val probe = LinkEngine.probeUrl(appContext, job.url, sessionTeraboxNdus)
                    val firstEntry = probe.playlistEntries.firstOrNull()
                    val nextMode = if (probe.kind == "direct" && job.mode == DownloadMode.VIDEO) {
                        DownloadMode.DIRECT
                    } else {
                        job.mode
                    }
                    val adjName = when (nextMode) {
                        DownloadMode.AUDIO_MP3 -> "${probe.filename.substringBeforeLast('.')}.mp3"
                        else -> probe.filename
                    }
                    val entrySub = firstEntry?.folderPath?.takeIf { it.isNotBlank() } ?: job.subFolder
                    val targetDir = targetDirForJob(nextMode, adjName, entrySub)
                    job = updateJobAndGet(jobId) {
                        it.copy(
                            url = if (probe.kind == "video" && probe.url.startsWith("http")) probe.url else it.url,
                            title = if (probe.isPlaylist && firstEntry != null) firstEntry.title.substringBeforeLast('.') else probe.title,
                            filename = adjName,
                            mode = nextMode,
                            totalBytes = (if (probe.isPlaylist && firstEntry?.filesize != null) firstEntry.filesize else probe.filesize) ?: it.totalBytes,
                            thumbnail = probe.thumbnail ?: it.thumbnail,
                            engine = probe.extractor,
                            supportsResume = probe.supportsResume,
                            directUrl = probe.directUrl,
                            alternateStreamUrl = probe.alternateStreamUrl,
                            requestHeaders = probe.requestHeaders,
                            megaSpec = probe.megaSpec ?: firstEntry?.megaSpec,
                            subFolder = entrySub,
                            saveDir = targetDir.absolutePath,
                        )
                    } ?: return
                    val isMirrorPicker = probe.extractor.lowercase() in setOf(
                        "hubcloud", "hubdrive", "4khdhub", "gdflix", "filepress", "vcloud", "fastdl", "vidbox",
                    )
                    if (probe.isPlaylist && probe.kind == "direct" && probe.playlistEntries.size > 1 && !isMirrorPicker) {
                        probe.playlistEntries.drop(1).forEach { entry ->
                            enqueueUrlQuick(
                                url = entry.url,
                                mode = if (job.mode == DownloadMode.AUDIO_MP3) DownloadMode.AUDIO_MP3 else DownloadMode.DIRECT,
                                customTitle = entry.title,
                                directUrl = if (entry.isDirect) entry.url else null,
                                alternateStreamUrl = entry.alternateStreamUrl,
                                filesize = entry.filesize,
                                thumbnail = entry.thumbnail,
                                engine = when {
                                    entry.megaSpec != null -> "MEGA"
                                    entry.isDirect -> probe.extractor
                                    else -> "auto"
                                },
                                requestHeaders = entry.requestHeaders.ifEmpty { probe.requestHeaders },
                                megaSpec = entry.megaSpec,
                                subFolder = entry.folderPath.takeIf { it.isNotBlank() },
                            )
                        }
                    }
                }

                val lowerJobUrl = job.url.lowercase()
                val isKnownStreamEngine = job.engine in setOf("html_extractor", "webview_sniffer", "voe", "dailymotion", "Stream")
                val inspectedStreamKind = if (job.mode != DownloadMode.AUDIO_MP3 &&
                    job.directUrl.isNullOrBlank() &&
                    job.megaSpec.isNullOrBlank() &&
                    job.trimStart.isNullOrBlank() &&
                    job.trimEnd.isNullOrBlank() &&
                    isKnownStreamEngine &&
                    ".m3u8" !in lowerJobUrl
                ) {
                    HostResolvers.inspectStreamUrl(job.url, job.requestHeaders).kind
                } else null
                val isParallelHlsEligible = job.mode != DownloadMode.AUDIO_MP3 &&
                    job.trimStart.isNullOrBlank() &&
                    job.trimEnd.isNullOrBlank() &&
                    (
                        (job.engine == "TeraBox" && ("share/streaming" in lowerJobUrl || "api/streaming" in lowerJobUrl || "m3u8_auto" in lowerJobUrl)) ||
                            (".m3u8" in lowerJobUrl && job.directUrl.isNullOrBlank()) ||
                            inspectedStreamKind == HostResolvers.StreamKind.HLS
                        )

                if (!job.megaSpec.isNullOrBlank()) {
                    runMegaDownload(job)
                } else if (job.mode != DownloadMode.AUDIO_MP3 &&
                    !job.directUrl.isNullOrBlank() &&
                    job.trimStart.isNullOrBlank() &&
                    job.trimEnd.isNullOrBlank()
                ) {
                    try {
                        runDirectResumableDownload(job)
                    } catch (directExc: Exception) {
                        if (directExc is CancellationException) throw directExc
                        val altHls = job.alternateStreamUrl?.takeIf { it.startsWith("http") }
                        if (job.engine == "TeraBox" && altHls != null) {
                            updateJob(jobId) {
                                it.copy(statusDetail = "Switching TeraBox stream downloader...")
                            }
                            runHlsParallelDownload(job.copy(url = altHls))
                        } else {
                            throw directExc
                        }
                    }
                } else if (isParallelHlsEligible) {
                    runHlsParallelDownload(job)
                } else {
                    runYtDlpDownload(job)
                }
                break
            } catch (_: CancellationException) {
                // Normal pause or cancel
                break
            } catch (exc: Exception) {
                val latestState = getJob(jobId)
                if (latestState == null || latestState.status == JobStatus.PAUSED || latestState.status == JobStatus.CANCELLED) {
                    // Interrupted because user tapped Pause or Cancel — preserve PAUSED / CANCELLED state
                    break
                }
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (cm != null) _networkOnline.value = isNetworkOnlineNow(cm)

                if (isTransientNetworkError(exc) && _settings.value.autoResumeOnNetwork) {
                    // If network interface switched (Wi-Fi -> Mobile Data) and is already online, retry smoothly from saved bytes
                    if (_networkOnline.value && attempt < 4) {
                        attempt++
                        updateJob(jobId) {
                            it.copy(
                                status = JobStatus.DOWNLOADING,
                                statusDetail = "Network switched — resuming from saved progress (retry $attempt/4)...",
                                speedBps = 0.0,
                            )
                        }
                        delay(1500L * attempt)
                        continue
                    }
                    // Otherwise wait in paused-by-network state until ConnectivityManager fires onAvailable
                    networkPausedIds.add(jobId)
                    updateJob(jobId) {
                        it.copy(
                            status = JobStatus.PAUSED,
                            statusDetail = "Paused (waiting for network) — will auto-resume",
                            speedBps = 0.0,
                            etaSeconds = null,
                        )
                    }
                    break
                } else {
                    updateJob(jobId) {
                        it.copy(
                            status = JobStatus.FAILED,
                            statusDetail = "Failed",
                            error = exc.message ?: "Download failed",
                            speedBps = 0.0,
                            etaSeconds = null,
                        )
                    }
                    break
                }
            }
        }
        activeTasks.remove(jobId)
        syncForegroundService()
    }

    private suspend fun runHlsParallelDownload(job: DownloadJob) {
        val jobId = job.id
        val isTb = job.engine == "TeraBox" || HostResolvers.isTeraBoxUrl(job.url)
        val segDir = File(appContext.cacheDir, "tb_seg_$jobId").apply { mkdirs() }
        val known = linkedMapOf<String, String>()
        val tbMirrors = listOf(
            "https://dm.1024tera.com",
            "https://www.1024terabox.com",
            "https://www.terabox.app",
            "https://dm.terabox.app",
            "https://www.1024tera.com",
        )
        val parsedPlaylist = job.url.toHttpUrlOrNull()
        val playlistCandidates = buildList {
            add(job.url)
            if (parsedPlaylist != null && isTb) {
                for (q in listOf("M3U8_AUTO_1080", "M3U8_AUTO_720", "M3U8_AUTO_480", "M3U8_FLV_264_480", "M3U8_AUTO_360", "M3U8_AUTO_240")) {
                    val altQ = parsedPlaylist.newBuilder().setQueryParameter("type", q).build().toString()
                    if (altQ !in this) add(altQ)
                }
                for (m in tbMirrors) {
                    val mu = m.toHttpUrlOrNull() ?: continue
                    val altM = parsedPlaylist.newBuilder().scheme(mu.scheme).host(mu.host).build().toString()
                    if (altM !in this) add(altM)
                }
            }
        }

        updateJob(jobId) {
            it.copy(status = JobStatus.DOWNLOADING, statusDetail = "Fetching stream playlist...")
        }

        var activePlaylistUrl = job.url
        var noNewStreak = 0
        var requiresFallbackEngine = false
        val maxPolls = if (isTb) 24 else 1
        for (pollIdx in 0 until maxPolls) {
            val curState = getJob(jobId)
            if (curState == null || curState.status == JobStatus.PAUSED || curState.status == JobStatus.CANCELLED) {
                throw CancellationException("Stopped")
            }
            var m3u8 = ""
            val tryUrls = if (pollIdx == 0) playlistCandidates else listOf(activePlaylistUrl)
            for (cand in tryUrls) {
                val reqB = Request.Builder().url(cand)
                HostResolvers.withOriginIfNeeded(job.requestHeaders).forEach { (k, v) -> if (v.isNotBlank()) reqB.header(k, v) }
                val txt = runCatching {
                    HostResolvers.httpClient.newCall(reqB.build()).execute().use { r ->
                        if (!r.isSuccessful) "" else r.body?.string().orEmpty()
                    }
                }.getOrDefault("")
                if (txt.trimStart().startsWith("#EXTM3U")) {
                    m3u8 = txt
                    activePlaylistUrl = cand
                    break
                }
            }
            if (!m3u8.trimStart().startsWith("#EXTM3U")) break

            // Handle master playlists (#EXT-X-STREAM-INF), selecting highest bandwidth variant
            if ("#EXT-X-STREAM-INF" in m3u8) {
                val lines = m3u8.lines().map { it.trim() }
                var bestBw = -1L
                var bestSubLine: String? = null
                var i = 0
                while (i < lines.size) {
                    val l = lines[i]
                    if (l.startsWith("#EXT-X-STREAM-INF")) {
                        val bw = Regex("""BANDWIDTH=(\d+)""").find(l)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                        val nextUri = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                        if (!nextUri.isNullOrBlank() && bw >= bestBw) {
                            bestBw = bw
                            bestSubLine = nextUri
                        }
                    }
                    i++
                }
                val chosenSub = bestSubLine ?: lines.lastOrNull { it.isNotEmpty() && !it.startsWith("#") }
                if (!chosenSub.isNullOrBlank()) {
                    val subAbs = activePlaylistUrl.toHttpUrlOrNull()?.resolve(chosenSub)?.toString() ?: chosenSub
                    activePlaylistUrl = subAbs
                    val reqSub = Request.Builder().url(subAbs)
                    HostResolvers.withOriginIfNeeded(job.requestHeaders).forEach { (k, v) -> if (v.isNotBlank()) reqSub.header(k, v) }
                    val subTxt = runCatching {
                        HostResolvers.httpClient.newCall(reqSub.build()).execute().use { sr ->
                            if (sr.isSuccessful) sr.body?.string().orEmpty() else ""
                        }
                    }.getOrDefault("")
                    if (subTxt.trimStart().startsWith("#EXTM3U")) m3u8 = subTxt
                }
            }

            if (("#EXT-X-KEY" in m3u8 && "METHOD=NONE" !in m3u8) || "#EXT-X-MAP" in m3u8 || "#EXT-X-BYTERANGE" in m3u8) {
                requiresFallbackEngine = true
                break
            }

            val before = known.size
            for (raw in m3u8.lines()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val absUrl = activePlaylistUrl.toHttpUrlOrNull()?.resolve(line)?.toString() ?: line
                val segKey = if (isTb) TeraBoxHlsProxy.segmentUniqueKey(absUrl) else absUrl
                known.putIfAbsent(segKey, absUrl)
            }
            if (known.size > before) noNewStreak = 0 else noNewStreak++
            updateJob(jobId) {
                it.copy(statusDetail = "Discovering stream segments (${known.size})...")
            }
            if ("#EXT-X-ENDLIST" in m3u8 && known.isNotEmpty()) break
            if (!isTb || (noNewStreak >= 3 && known.isNotEmpty())) break
            delay(280)
        }

        if (requiresFallbackEngine || known.isEmpty()) {
            segDir.deleteRecursively()
            runYtDlpDownload(job)
            return
        }

        val workers = job.turboThreads.coerceIn(4, 16)
        val orderedUrls = known.values.mapIndexed { idx, u -> idx to u }
        val totalSegs = orderedUrls.size
        val segFilesMap = ConcurrentHashMap<Int, File>()
        val inFlightBytes = AtomicLong(0L)
        val doneSegs = AtomicInteger(0)
        val segSem = Semaphore(workers)
        val speedTracker = SlidingSpeedTracker()
        val lockedInitialTotal = job.totalBytes.takeIf { it > 0L } ?: 0L

        val hlsProgressReporter = scope.launch {
            while (true) {
                delay(400)
                val jobNow = getJob(jobId) ?: break
                if (jobNow.status != JobStatus.DOWNLOADING) break
                val dlTotal = inFlightBytes.get()
                val completed = doneSegs.get()
                val speed = speedTracker.sample(dlTotal)
                val stableTotal = if (lockedInitialTotal > 0L) maxOf(lockedInitialTotal, dlTotal) else 0L
                val pct = if (totalSegs > 0) {
                    val segFrac = completed.toFloat() / totalSegs.toFloat()
                    val byteFrac = if (stableTotal > 0L) (dlTotal.toFloat() / stableTotal.toFloat()) else segFrac
                    (maxOf(segFrac, byteFrac * 0.94f) * 92f).coerceIn(1f, 95f)
                } else 0f
                val eta = if (stableTotal > dlTotal && speed > 100.0) {
                    ((stableTotal - dlTotal) / speed).toLong()
                } else null
                updateJob(jobId) {
                    it.copy(
                        downloadedBytes = dlTotal,
                        totalBytes = stableTotal,
                        progress = pct,
                        speedBps = speed,
                        etaSeconds = eta,
                        statusDetail = "Streaming ${workers}x · chunk $completed/$totalSegs",
                    )
                }
                syncForegroundService()
            }
        }

        try {
            coroutineScope {
                orderedUrls.map { (segIdx, segUrl) ->
                    async(Dispatchers.IO) {
                        segSem.withPermit {
                            val curState = getJob(jobId)
                            if (curState == null || curState.status == JobStatus.PAUSED || curState.status == JobStatus.CANCELLED) {
                                throw CancellationException("Stopped")
                            }
                            val segFile = File(segDir, String.format("seg_%05d.ts", segIdx))
                            if (!segFile.exists() || segFile.length() < 512L) {
                                val parsedSeg = segUrl.toHttpUrlOrNull()
                                val segCandidates = buildList {
                                    add(segUrl)
                                    if (parsedSeg != null && isTb && HostResolvers.isTeraBoxUrl(segUrl)) {
                                        for (m in tbMirrors.take(3)) {
                                            val mu = m.toHttpUrlOrNull() ?: continue
                                            val alt = parsedSeg.newBuilder().scheme(mu.scheme).host(mu.host).build().toString()
                                            if (alt !in this) add(alt)
                                        }
                                    }
                                }
                                var lastErr: Exception? = null
                                var saved = false
                                for (candSeg in segCandidates) {
                                    val tmpSeg = File(segDir, String.format("seg_%05d.ts.tmp", segIdx))
                                    var attemptBytes = 0L
                                    for (attemptIdx in 0..1) {
                                        val ok = try {
                                            val segIsTb = HostResolvers.isTeraBoxUrl(candSeg)
                                            val reqB = Request.Builder().url(candSeg)
                                            val hdrs = HostResolvers.withOriginIfNeeded(job.requestHeaders)
                                            hdrs.forEach { (k, v) ->
                                                if (v.isNotBlank() && (segIsTb || !isTb || !k.equals("Cookie", ignoreCase = true))) {
                                                    reqB.header(k, v)
                                                }
                                            }
                                            HostResolvers.turboHttpClient.newCall(reqB.build()).execute().use { sr ->
                                                if (!sr.isSuccessful) throw IOException("Segment HTTP ${sr.code}")
                                                val buf = ByteArray(256 * 1024)
                                                tmpSeg.outputStream().buffered(512 * 1024).use { out ->
                                                    val inp = sr.body?.byteStream() ?: throw IOException("Empty segment body")
                                                    while (true) {
                                                        val st = getJob(jobId)
                                                        if (st == null || st.status == JobStatus.PAUSED || st.status == JobStatus.CANCELLED) {
                                                            throw CancellationException("Stopped")
                                                        }
                                                        val n = inp.read(buf)
                                                        if (n <= 0) break
                                                        out.write(buf, 0, n)
                                                        attemptBytes += n
                                                        inFlightBytes.addAndGet(n.toLong())
                                                    }
                                                }
                                                if (tmpSeg.length() < 64L) throw IOException("Empty segment")
                                                if (segFile.exists()) segFile.delete()
                                                tmpSeg.renameTo(segFile)
                                                true
                                            }
                                        } catch (e: CancellationException) {
                                            inFlightBytes.addAndGet(-attemptBytes)
                                            runCatching { tmpSeg.delete() }
                                            throw e
                                        } catch (e: Exception) {
                                            inFlightBytes.addAndGet(-attemptBytes)
                                            attemptBytes = 0L
                                            runCatching { tmpSeg.delete() }
                                            lastErr = e
                                            if (attemptIdx == 0) {
                                                delay(300L)
                                            }
                                            false
                                        }
                                        if (ok) {
                                            saved = true
                                            break
                                        }
                                    }
                                    if (saved) break
                                }
                                if (!saved) throw (lastErr ?: IOException("Failed downloading stream segment"))
                            } else {
                                inFlightBytes.addAndGet(segFile.length())
                            }
                            segFilesMap[segIdx] = segFile
                            doneSegs.incrementAndGet()
                        }
                    }
                }.awaitAll()
            }
        } finally {
            hlsProgressReporter.cancel()
        }
        val segFiles = orderedUrls.mapNotNull { segFilesMap[it.first] }

        // Serve a tiny local .ts/m3u8 stream over loopback so yt-dlp's bundled ffmpeg cleanly remuxes to MP4
        val mergedTs = File(segDir, "combined.ts")
        mergedTs.outputStream().buffered(256 * 1024).use { out ->
            val buf = ByteArray(128 * 1024)
            segFiles.forEach { sf ->
                sf.inputStream().use { inp ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
        }
        val localPlaylist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:600\n#EXTINF:600.0,\ncombined.ts\n#EXT-X-ENDLIST\n"
        val srv = ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        val localPort = srv.localPort
        val httpJob = scope.launch {
            while (!srv.isClosed) {
                val sock = runCatching { srv.accept() }.getOrNull() ?: break
                launch {
                    sock.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        val reqLine = reader.readLine() ?: ""
                        while (true) {
                            val h = reader.readLine()
                            if (h.isNullOrEmpty()) break
                        }
                        val out = s.getOutputStream()
                        if ("master.m3u8" in reqLine) {
                            val bytes = localPlaylist.toByteArray()
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray())
                            out.write(bytes)
                        } else {
                            val len = mergedTs.length()
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: $len\r\n\r\n".toByteArray())
                            mergedTs.inputStream().use { it.copyTo(out) }
                        }
                        out.flush()
                    }
                }
            }
        }
        try {
            runYtDlpDownload(
                job = job.copy(
                    url = "http://127.0.0.1:$localPort/master.m3u8",
                    formatId = null,
                    totalBytes = mergedTs.length(),
                    requestHeaders = emptyMap(),
                ),
                isLocalRemux = true,
            )
        } finally {
            runCatching { srv.close() }
            httpJob.cancel()
            segDir.deleteRecursively()
        }
    }

    private suspend fun runMegaDownload(job: DownloadJob, threadCap: Int? = null) {
        val jobId = job.id
        val spec = job.megaSpec ?: throw IOException("Missing MEGA download key")
        updateJob(jobId) {
            it.copy(status = JobStatus.PROBING, statusDetail = "Contacting MEGA servers...")
        }
        val info = MegaEngine.fetchDownloadInfo(spec)
        val totalSize = if (info.fileSize > 0L) info.fileSize else job.totalBytes
        val safeName = HostResolvers.sanitizeFilename(job.filename.ifBlank { info.fileName })
        val tempDir = File(appContext.cacheDir, "mega_$jobId").apply { mkdirs() }

        val forceSingleThread = threadCap == 1
        val existingChunks = if (threadCap != null) null else chunkMap[jobId]
        val diskPartsCount = if (threadCap != null) 0 else {
            tempDir.listFiles()?.count { it.name.startsWith("part_") && it.name.endsWith(".tmp") } ?: 0
        }
        val threads = if (!forceSingleThread && totalSize >= 2L * 1024L * 1024L) {
            if (diskPartsCount > 1) diskPartsCount else (threadCap ?: job.turboThreads).coerceIn(1, 6)
        } else {
            1
        }

        val chunks: List<ChunkState> = if (existingChunks != null && existingChunks.isNotEmpty()) {
            existingChunks
        } else if (threads > 1 && totalSize > 0L) {
            val partSize = totalSize / threads
            (0 until threads).map { i ->
                val start = i * partSize
                val end = if (i == threads - 1) totalSize - 1 else (start + partSize - 1)
                val partFile = File(tempDir, "part_$i.tmp")
                val existingLen = if (partFile.exists()) partFile.length() else 0L
                ChunkState(
                    index = i,
                    start = start,
                    end = end,
                    current = (start + existingLen).coerceAtMost(end + 1),
                    partPath = partFile.absolutePath,
                )
            }
        } else {
            val partFile = File(tempDir, "part_0.tmp")
            val existingLen = if (partFile.exists()) partFile.length() else 0L
            listOf(
                ChunkState(
                    index = 0,
                    start = 0L,
                    end = if (totalSize > 0L) totalSize - 1 else Long.MAX_VALUE / 2,
                    current = if (totalSize > 0L) existingLen.coerceAtMost(totalSize) else existingLen,
                    partPath = partFile.absolutePath,
                )
            )
        }
        chunkMap[jobId] = chunks
        val initialDl = chunks.sumOf { it.downloaded }

        updateJob(jobId) {
            it.copy(
                status = JobStatus.DOWNLOADING,
                statusDetail = when {
                    initialDl > 0L && chunks.size > 1 -> "Resuming MEGA Turbo (${chunks.size}x)..."
                    initialDl > 0L -> "Resuming MEGA download..."
                    chunks.size > 1 -> "MEGA Turbo ${chunks.size}x streams"
                    else -> "Downloading & decrypting..."
                },
                totalBytes = totalSize,
                downloadedBytes = initialDl,
                supportsResume = true,
            )
        }

        val sessionBytes = AtomicLong(0L)
        val speedTracker = SlidingSpeedTracker()
        val progressReporter = scope.launch {
            while (true) {
                delay(400)
                val jobNow = getJob(jobId) ?: break
                if (jobNow.status != JobStatus.DOWNLOADING) break
                val dl = chunks.sumOf { it.downloaded }
                val speed = speedTracker.sample(sessionBytes.get())
                val stableTotal = if (totalSize > 0L) maxOf(totalSize, dl) else 0L
                val pct = if (stableTotal > 0L) ((dl * 100.0) / stableTotal).toFloat().coerceIn(0f, 100f) else 0f
                val eta = if (stableTotal > dl && speed > 100.0) ((stableTotal - dl) / speed).toLong() else null
                updateJob(jobId) {
                    it.copy(
                        downloadedBytes = dl,
                        totalBytes = stableTotal,
                        progress = pct,
                        speedBps = speed,
                        etaSeconds = eta,
                    )
                }
                syncForegroundService()
            }
        }

        try {
            coroutineScope {
                chunks.filter { !it.done }.map { chunk ->
                    async(Dispatchers.IO) {
                        downloadMegaChunk(jobId, info, chunk, totalSize > 0L, sessionBytes)
                    }
                }.awaitAll()
            }
        } catch (exc: Exception) {
            progressReporter.cancel()
            val msg = exc.message?.lowercase().orEmpty()
            if (threads > 1 &&
                (msg.contains("403") || msg.contains("416") || msg.contains("429") || msg.contains("503") || msg.contains("509") || msg.contains("quota"))
            ) {
                val nextCap = if (msg.contains("416") || msg.contains("509") || msg.contains("quota")) 1 else stepDownTurboThreads(threads)
                chunkMap.remove(jobId)
                tempDir.deleteRecursively()
                updateJob(jobId) {
                    it.copy(
                        downloadedBytes = 0L,
                        statusDetail = if (nextCap == 1) "Switching MEGA to single-stream..." else "Adjusting MEGA to ${nextCap}x streams...",
                    )
                }
                runMegaDownload(job.copy(downloadedBytes = 0L), threadCap = nextCap)
                return
            }
            throw exc
        } finally {
            progressReporter.cancel()
        }

        updateJob(jobId) {
            it.copy(
                status = JobStatus.CONVERTING,
                statusDetail = "Finalizing file...",
                progress = 99f,
                speedBps = 0.0,
                etaSeconds = 0L,
            )
        }

        val useCustomFolder = !_settings.value.customSaveTreeUri.isNullOrBlank()
        val finalLen: Long
        val savedOut: SaveOutputResult
        if (useCustomFolder) {
            val stagedFile = File(tempDir, "assembled_$safeName")
            stagedFile.outputStream().buffered(512 * 1024).use { out ->
                val buf = ByteArray(256 * 1024)
                chunks.sortedBy { it.index }.forEach { ch ->
                    val f = File(ch.partPath)
                    if (f.exists()) {
                        f.inputStream().use { inp ->
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
            }
            finalLen = stagedFile.length()
            savedOut = saveStagedFileToDestination(stagedFile, job.mode, safeName, job.subFolder)
        } else {
            val targetDir = File(job.saveDir).takeIf { it.exists() || it.mkdirs() }
                ?: targetDirForJob(job.mode, safeName, job.subFolder)
            val finalDest = uniqueFile(targetDir, safeName)
            finalDest.outputStream().buffered(512 * 1024).use { out ->
                val buf = ByteArray(256 * 1024)
                chunks.sortedBy { it.index }.forEach { ch ->
                    val f = File(ch.partPath)
                    if (f.exists()) {
                        f.inputStream().use { inp ->
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
            }
            notifyMediaScanner(finalDest)
            finalLen = finalDest.length()
            val locLabel = job.subFolder?.takeIf { it.isNotBlank() } ?: targetDir.name
            savedOut = SaveOutputResult(
                filepath = finalDest.absolutePath,
                contentUri = null,
                filename = finalDest.name,
                locationLabel = locLabel,
            )
        }

        chunkMap.remove(jobId)
        tempDir.deleteRecursively()

        val completed = updateJobAndGet(jobId) {
            it.copy(
                status = JobStatus.COMPLETED,
                statusDetail = "Saved to ${savedOut.locationLabel}",
                filename = savedOut.filename,
                progress = 100f,
                downloadedBytes = finalLen,
                totalBytes = finalLen,
                speedBps = 0.0,
                etaSeconds = null,
                filepath = savedOut.filepath,
                contentUri = savedOut.contentUri,
            )
        }
        persistJobs(immediate = true)
        if (completed != null) DownloadForegroundService.notifyCompleted(appContext, completed)
    }

    private fun downloadMegaChunk(
        jobId: String,
        info: MegaEngine.MegaDownloadInfo,
        chunk: ChunkState,
        knownTotal: Boolean,
        sessionBytes: AtomicLong,
    ) {
        val partFile = File(chunk.partPath)
        partFile.parentFile?.mkdirs()
        var lastErr: Exception? = null
        for (retry in 0..2) {
            val existingLen = if (partFile.exists()) partFile.length() else 0L
            chunk.current = chunk.start + existingLen
            if (knownTotal && chunk.current > chunk.end) return

            val reqB = Request.Builder()
                .url(info.cdnUrl)
                .header("User-Agent", HostResolvers.USER_AGENT)
            if (knownTotal) {
                reqB.header("Range", "bytes=${chunk.current}-${chunk.end}")
            } else if (chunk.current > 0L) {
                reqB.header("Range", "bytes=${chunk.current}-")
            }

            try {
                HostResolvers.turboHttpClient.newCall(reqB.build()).execute().use { resp ->
                    if (resp.code == 509) {
                        throw IOException("MEGA transfer quota exceeded — pause and resume later or switch network")
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IOException("MEGA download HTTP ${resp.code}")
                    }
                    if (knownTotal && chunk.start > 0L && resp.code == 200) {
                        throw IOException("MEGA server ignored Range header (416)")
                    }
                    val startOffset = if (resp.code == 206) chunk.current else chunk.start
                    if (resp.code == 200 && chunk.current > chunk.start) {
                        chunk.current = chunk.start
                    }
                    val body = resp.body ?: throw IOException("Empty MEGA response body")
                    val cipher = MegaEngine.createCtrCipher(info.aesKey, info.nonce, startOffset)
                    RandomAccessFile(partFile, "rw").use { raf ->
                        if (resp.code == 200 && chunk.start == 0L) raf.setLength(0L)
                        raf.seek(chunk.current - chunk.start)
                        val readBuf = ByteArray(256 * 1024)
                        val writeBuf = ByteArray(512 * 1024)
                        var writePos = 0
                        body.byteStream().use { inp ->
                            try {
                                while (true) {
                                    val st = getJob(jobId)
                                    if (st == null || st.status == JobStatus.PAUSED || st.status == JobStatus.CANCELLED) {
                                        throw CancellationException("Stopped")
                                    }
                                    val n = inp.read(readBuf)
                                    if (n <= 0) break
                                    val dec = cipher.update(readBuf, 0, n)
                                    if (dec != null && dec.isNotEmpty()) {
                                        if (writePos + dec.size > writeBuf.size) {
                                            if (writePos > 0) {
                                                raf.write(writeBuf, 0, writePos)
                                                writePos = 0
                                            }
                                        }
                                        if (dec.size >= writeBuf.size) {
                                            raf.write(dec)
                                        } else {
                                            System.arraycopy(dec, 0, writeBuf, writePos, dec.size)
                                            writePos += dec.size
                                        }
                                        chunk.current += dec.size
                                        sessionBytes.addAndGet(dec.size.toLong())
                                    }
                                    val limitKbps = _settings.value.speedLimitKbps
                                    if (limitKbps > 0) {
                                        val bytesPerMs = (limitKbps * 1024.0) / 1000.0
                                        val sleepMs = (n / bytesPerMs).toLong().coerceIn(0L, 250L)
                                        if (sleepMs > 0L) Thread.sleep(sleepMs)
                                    }
                                }
                                val tail = cipher.doFinal()
                                if (tail != null && tail.isNotEmpty()) {
                                    if (writePos > 0) {
                                        raf.write(writeBuf, 0, writePos)
                                        writePos = 0
                                    }
                                    raf.write(tail)
                                    chunk.current += tail.size
                                    sessionBytes.addAndGet(tail.size.toLong())
                                }
                            } finally {
                                if (writePos > 0) {
                                    runCatching { raf.write(writeBuf, 0, writePos) }
                                }
                            }
                        }
                    }
                }
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (exc: Exception) {
                lastErr = exc
                val m = exc.message?.lowercase().orEmpty()
                val nonRetryable = listOf("403", "404", "416", "429", "503", "509", "quota").any { it in m }
                if (nonRetryable || retry >= 2) throw exc
                Thread.sleep(350L * (retry + 1) * (retry + 1))
            }
        }
        throw (lastErr ?: IOException("MEGA chunk failed"))
    }

    private suspend fun runDirectResumableDownload(initialJob: DownloadJob, threadCap: Int? = null) {
        val jobId = initialJob.id
        var sourceUrl = initialJob.directUrl ?: initialJob.url
        var reqHeaders = HostResolvers.withOriginIfNeeded(initialJob.requestHeaders)
        if (initialJob.engine == "TeraBox") {
            val resolvedCdn = HostResolvers.resolveTeraBoxDownloadSource(sourceUrl, reqHeaders)
            sourceUrl = resolvedCdn.first
            reqHeaders = HostResolvers.withOriginIfNeeded(resolvedCdn.second)
        }
        val saveDir = File(initialJob.saveDir).apply { mkdirs() }
        val tempDir = File(appContext.cacheDir, "part_$jobId").apply { mkdirs() }

        // Re-check range & length if missing or unverified
        var totalSize = initialJob.totalBytes
        var supportsResume = initialJob.supportsResume
        if (totalSize <= 0L || !supportsResume || initialJob.engine == "TeraBox") {
            HostResolvers.probeDirectUrlSync(sourceUrl, reqHeaders)?.let { p ->
                totalSize = p.filesize ?: totalSize
                supportsResume = p.supportsResume
                updateJob(jobId) {
                    it.copy(totalBytes = totalSize, supportsResume = supportsResume)
                }
            }
        }

        val forceSingleThread = threadCap == 1
        val existingChunks = if (threadCap != null) null else chunkMap[jobId]
        val diskPartsCount = if (threadCap != null) 0 else {
            tempDir.listFiles()?.count { it.name.startsWith("part_") && it.name.endsWith(".tmp") } ?: 0
        }
        val threads = if (!forceSingleThread && supportsResume && totalSize >= 512L * 1024L) {
            if (diskPartsCount > 1) diskPartsCount else optimalTurboThreads(sourceUrl, totalSize, threadCap ?: initialJob.turboThreads)
        } else {
            1
        }

        val chunks: List<ChunkState> = if (existingChunks != null && existingChunks.isNotEmpty()) {
            existingChunks
        } else if (threads > 1 && totalSize > 0L) {
            val partSize = totalSize / threads
            (0 until threads).map { i ->
                val start = i * partSize
                val end = if (i == threads - 1) totalSize - 1 else (start + partSize - 1)
                ChunkState(
                    index = i,
                    start = start,
                    end = end,
                    current = start,
                    partPath = File(tempDir, "part_$i.tmp").absolutePath,
                )
            }
        } else {
            listOf(
                ChunkState(
                    index = 0,
                    start = 0L,
                    end = if (totalSize > 0L) totalSize - 1 else Long.MAX_VALUE / 2,
                    current = initialJob.downloadedBytes,
                    partPath = File(tempDir, "part_0.tmp").absolutePath,
                )
            )
        }
        chunkMap[jobId] = chunks

        updateJob(jobId) {
            it.copy(
                status = JobStatus.DOWNLOADING,
                statusDetail = if (chunks.size > 1) "Turbo ${chunks.size}x streams" else "Downloading...",
                supportsResume = supportsResume,
            )
        }

        val sessionBytes = AtomicLong(0L)
        val speedTracker = SlidingSpeedTracker()
        val lockedTotalSize = totalSize

        // Progress reporter coroutine using sliding-window + EMA speed smoothing
        val progressReporter = scope.launch {
            while (true) {
                delay(400)
                val jobNow = getJob(jobId) ?: break
                if (jobNow.status != JobStatus.DOWNLOADING) break
                val dl = chunks.sumOf { it.downloaded }
                val speed = speedTracker.sample(sessionBytes.get())
                val stableTotal = if (lockedTotalSize > 0L) maxOf(lockedTotalSize, dl) else 0L
                val pct = if (stableTotal > 0L) ((dl * 100.0) / stableTotal).toFloat().coerceIn(0f, 100f) else 0f
                val eta = if (stableTotal > dl && speed > 100.0) ((stableTotal - dl) / speed).toLong() else null
                updateJob(jobId) {
                    it.copy(
                        downloadedBytes = dl,
                        totalBytes = stableTotal,
                        progress = pct,
                        speedBps = speed,
                        etaSeconds = eta,
                    )
                }
                syncForegroundService()
            }
        }

        try {
            coroutineScope {
                chunks.filter { !it.done }.map { chunk ->
                    async(Dispatchers.IO) {
                        downloadChunk(jobId, sourceUrl, reqHeaders, chunk, totalSize > 0L, sessionBytes)
                    }
                }.awaitAll()
            }
        } catch (exc: Exception) {
            progressReporter.cancel()
            val msg = exc.message?.lowercase().orEmpty()
            if (threads > 1 &&
                (msg.contains("403") || msg.contains("416") || msg.contains("429") || msg.contains("503") || msg.contains("range"))
            ) {
                val nextCap = if (msg.contains("416") || msg.contains("range")) 1 else stepDownTurboThreads(threads)
                chunkMap.remove(jobId)
                tempDir.deleteRecursively()
                updateJob(jobId) {
                    it.copy(
                        downloadedBytes = 0L,
                        supportsResume = nextCap > 1,
                        statusDetail = if (nextCap == 1) "Switching to single-stream..." else "Throttled — adjusting to ${nextCap}x streams...",
                    )
                }
                runDirectResumableDownload(
                    initialJob.copy(downloadedBytes = 0L, supportsResume = nextCap > 1),
                    threadCap = nextCap,
                )
                return
            }
            throw exc
        } finally {
            progressReporter.cancel()
        }

        // Assemble final file cleanly, then move into selected folder (or default Downloads/AnyLink)
        updateJob(jobId) {
            it.copy(
                status = JobStatus.CONVERTING,
                statusDetail = "Finalizing file...",
                progress = 99f,
                speedBps = 0.0,
                etaSeconds = 0L,
            )
        }

        val safeName = HostResolvers.sanitizeFilename(initialJob.filename)
        val useCustomFolder = !_settings.value.customSaveTreeUri.isNullOrBlank()
        val finalLen: Long
        val savedOut: SaveOutputResult
        if (useCustomFolder) {
            val stagedFile = File(tempDir, "assembled_$safeName")
            stagedFile.outputStream().buffered(512 * 1024).use { out ->
                val buf = ByteArray(256 * 1024)
                chunks.sortedBy { it.index }.forEach { ch ->
                    val f = File(ch.partPath)
                    if (f.exists()) {
                        f.inputStream().use { inp ->
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
            }
            finalLen = stagedFile.length()
            savedOut = saveStagedFileToDestination(stagedFile, initialJob.mode, safeName, initialJob.subFolder)
        } else {
            val targetDir = File(initialJob.saveDir).takeIf { it.exists() || it.mkdirs() }
                ?: targetDirForJob(initialJob.mode, safeName, initialJob.subFolder)
            val finalDest = uniqueFile(targetDir, safeName)
            finalDest.outputStream().buffered(512 * 1024).use { out ->
                val buf = ByteArray(256 * 1024)
                chunks.sortedBy { it.index }.forEach { ch ->
                    val f = File(ch.partPath)
                    if (f.exists()) {
                        f.inputStream().use { inp ->
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
            }
            notifyMediaScanner(finalDest)
            finalLen = finalDest.length()
            savedOut = SaveOutputResult(
                filepath = finalDest.absolutePath,
                contentUri = null,
                filename = finalDest.name,
                locationLabel = targetDir.name,
            )
        }

        chunkMap.remove(jobId)
        tempDir.deleteRecursively()

        val completed = updateJobAndGet(jobId) {
            it.copy(
                status = JobStatus.COMPLETED,
                statusDetail = "Saved to ${savedOut.locationLabel}",
                filename = savedOut.filename,
                progress = 100f,
                downloadedBytes = finalLen,
                totalBytes = finalLen,
                speedBps = 0.0,
                etaSeconds = null,
                filepath = savedOut.filepath,
                contentUri = savedOut.contentUri,
            )
        }
        persistJobs(immediate = true)
        if (completed != null) DownloadForegroundService.notifyCompleted(appContext, completed)
    }

    private fun downloadChunk(
        jobId: String,
        sourceUrl: String,
        headers: Map<String, String>,
        chunk: ChunkState,
        knownTotal: Boolean,
        sessionBytes: AtomicLong,
    ) {
        val partFile = File(chunk.partPath)
        partFile.parentFile?.mkdirs()
        var lastErr: Exception? = null
        for (retry in 0..2) {
            val existingLen = if (partFile.exists()) partFile.length() else 0L
            chunk.current = chunk.start + existingLen
            if (knownTotal && chunk.current > chunk.end) return

            val reqBuilder = Request.Builder().url(sourceUrl)
            HostResolvers.withOriginIfNeeded(headers).forEach { (k, v) ->
                if (v.isNotBlank()) reqBuilder.header(k, v)
            }
            if (knownTotal) {
                reqBuilder.header("Range", "bytes=${chunk.current}-${chunk.end}")
            } else if (chunk.current > 0L) {
                reqBuilder.header("Range", "bytes=${chunk.current}-")
            }

            try {
                HostResolvers.turboHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IOException("HTTP ${resp.code} while downloading chunk")
                    }
                    if (knownTotal && chunk.start > 0L && resp.code == 200) {
                        throw IOException("Server ignored Range header (416)")
                    }
                    if (resp.code == 200 && chunk.current > chunk.start) {
                        // Server ignored Range header; restart chunk cleanly
                        chunk.current = chunk.start
                    }
                    val body = resp.body ?: throw IOException("Empty response body")
                    RandomAccessFile(partFile, "rw").use { raf ->
                        if (resp.code == 200 && chunk.start == 0L) raf.setLength(0L)
                        raf.seek(chunk.current - chunk.start)
                        val readBuf = ByteArray(256 * 1024)
                        val writeBuf = ByteArray(512 * 1024)
                        var writePos = 0
                        body.byteStream().use { stream ->
                            try {
                                while (true) {
                                    val jobState = getJob(jobId)
                                    if (jobState == null || jobState.status == JobStatus.PAUSED || jobState.status == JobStatus.CANCELLED) {
                                        throw CancellationException("Stopped")
                                    }
                                    val n = stream.read(readBuf)
                                    if (n <= 0) break
                                    if (writePos + n > writeBuf.size) {
                                        if (writePos > 0) {
                                            raf.write(writeBuf, 0, writePos)
                                            writePos = 0
                                        }
                                    }
                                    if (n >= writeBuf.size) {
                                        raf.write(readBuf, 0, n)
                                    } else {
                                        System.arraycopy(readBuf, 0, writeBuf, writePos, n)
                                        writePos += n
                                    }
                                    chunk.current += n
                                    sessionBytes.addAndGet(n.toLong())

                                    val limitKbps = _settings.value.speedLimitKbps
                                    if (limitKbps > 0) {
                                        val bytesPerMs = (limitKbps * 1024.0) / 1000.0
                                        val sleepMs = (n / bytesPerMs).toLong().coerceIn(0L, 250L)
                                        if (sleepMs > 0L) Thread.sleep(sleepMs)
                                    }
                                }
                            } finally {
                                if (writePos > 0) {
                                    runCatching { raf.write(writeBuf, 0, writePos) }
                                }
                            }
                        }
                    }
                }
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (exc: Exception) {
                lastErr = exc
                val m = exc.message?.lowercase().orEmpty()
                val nonRetryable = listOf("403", "404", "416", "429", "503", "range").any { it in m }
                if (nonRetryable || retry >= 2) throw exc
                Thread.sleep(350L * (retry + 1) * (retry + 1))
            }
        }
        throw (lastErr ?: IOException("Chunk download failed"))
    }

    private suspend fun runYtDlpDownload(job: DownloadJob, isLocalRemux: Boolean = false) {
        LinkEngine.ensureInitialized(appContext)
        val jobId = job.id
        val saveDir = File(job.saveDir).apply { mkdirs() }
        val workDir = File(appContext.cacheDir, "yt_$jobId").apply { mkdirs() }
        val stem = HostResolvers.sanitizeFilename(job.filename.substringBeforeLast('.'), "media")
        val outputTemplate = File(workDir, "$stem.%(ext)s").absolutePath
        val isYt = LinkEngine.isYouTubeVideoUrl(job.url) || job.url.contains("youtube.com", ignoreCase = true) || job.url.contains("youtu.be", ignoreCase = true)

        val req = YoutubeDLRequest(job.url).apply {
            addOption("--no-playlist")
            addOption("--continue")
            addOption("--no-check-certificates")
            addOption("--no-check-formats")
            addOption("--force-ipv4")
            addOption("--socket-timeout", "15")
            addOption("--retries", "10")
            addOption("--fragment-retries", "10")
            addOption("--concurrent-fragments", job.turboThreads.coerceIn(4, 16).toString())
            addOption("--http-chunk-size", "10M")
            addOption("--buffer-size", "128K")
            if (isYt) {
                addOption("--extractor-args", "youtube:skip=translated_subs,hls")
            }
            addOption("-o", outputTemplate)

            if (_settings.value.speedLimitKbps > 0) {
                addOption("--limit-rate", "${_settings.value.speedLimitKbps}K")
            }
            job.requestHeaders["Referer"]?.let { if (it.isNotBlank()) addOption("--referer", it) }
            job.requestHeaders["Origin"]?.let { if (it.isNotBlank()) addOption("--add-header", "Origin:$it") }
            job.requestHeaders["User-Agent"]?.let { if (it.isNotBlank()) addOption("--user-agent", it) }
            job.requestHeaders["Cookie"]?.let { if (it.isNotBlank()) addOption("--add-header", "Cookie:$it") }

            if (!job.trimStart.isNullOrBlank() || !job.trimEnd.isNullOrBlank()) {
                val startS = job.trimStart ?: "0"
                val endS = job.trimEnd ?: "inf"
                addOption("--download-sections", "*$startS-$endS")
                addOption("--force-keyframes-at-cuts")
            }
            if (job.saveThumbnail) {
                addOption("--write-thumbnail")
                addOption("--convert-thumbnails", "jpg")
            }
            if (job.mode == DownloadMode.AUDIO_MP3) {
                addOption("-f", "bestaudio/best")
                addOption("-x")
                addOption("--audio-format", "mp3")
                addOption("--audio-quality", "${job.mp3Bitrate}K")
                addOption("--add-metadata")
                addOption("--embed-thumbnail")
            } else {
                addOption("-f", job.formatId ?: "bestvideo+bestaudio/best")
                addOption("--merge-output-format", "mp4")
                if (job.downloadSubtitles) {
                    addOption("--write-subs")
                    addOption("--write-auto-subs")
                    addOption("--sub-langs", "en.*,en")
                    addOption("--embed-subs")
                }
            }
        }

        updateJob(jobId) {
            it.copy(
                status = JobStatus.DOWNLOADING,
                statusDetail = if (isLocalRemux) "Finalizing video..." else "Downloading via yt-dlp engine...",
            )
        }

        val speedRegex = Regex("""at\s+([\d.]+)\s*(KiB|MiB|GiB|KB|MB|GB|B)/s""")
        val totalSizeRegex = Regex("""of\s+(~?)\s*([\d.]+)\s*(GiB|MiB|KiB|GB|MB|KB|B)\b""")
        val destRegex = Regex("""^\[download\]\s+Destination:\s+(.+)$""")
        val alreadyRegex = Regex("""^\[download\]\s+(.+?)\s+has already been downloaded""")
        val nonMediaExts = setOf("vtt", "srt", "ass", "jpg", "jpeg", "png", "webp", "json", "ytdl")

        val sizeStabilizer = TotalSizeStabilizer(
            initialTotal = job.totalBytes,
            initialExact = isLocalRemux || (job.totalBytes > 0L && job.engine != "auto"),
            lockTotal = isLocalRemux,
        )
        val speedTracker = SlidingSpeedTracker()
        var lastDiskScanMs = 0L
        var cachedDiskBytes = 0L
        var lastEmitMs = 0L
        try {
            LinkEngine.executeYtDlpSafe(appContext, req, jobId) { progress, etaInSeconds, line ->
                val current = getJob(jobId) ?: return@executeYtDlpSafe
                if (current.status != JobStatus.DOWNLOADING && current.status != JobStatus.CONVERTING) return@executeYtDlpSafe

                val trimmedLine = line.trim()
                destRegex.find(trimmedLine)?.groupValues?.getOrNull(1)?.let { destPath ->
                    val ext = destPath.substringAfterLast('.', "").lowercase()
                    if (ext !in nonMediaExts) {
                        sizeStabilizer.onDestination(destPath)
                    }
                }
                alreadyRegex.find(trimmedLine)?.groupValues?.getOrNull(1)?.let { existingPath ->
                    val ext = existingPath.substringAfterLast('.', "").lowercase()
                    if (ext !in nonMediaExts) {
                        val sz = runCatching { File(existingPath).length() }.getOrDefault(0L)
                        sizeStabilizer.onDestination(existingPath, existingFileSize = sz)
                    }
                }

                val sizeMatch = totalSizeRegex.find(trimmedLine)
                if (sizeMatch != null) {
                    val isApprox = sizeMatch.groupValues[1].isNotEmpty()
                    val parsedTotal = parseUnitBytes(sizeMatch.groupValues[2], sizeMatch.groupValues[3]).toLong()
                    if (parsedTotal > 0L) {
                        sizeStabilizer.onReportedTotal(parsedTotal, isApproximate = isApprox)
                    }
                }

                val nowMs = System.currentTimeMillis()
                if (nowMs - lastDiskScanMs >= 500L) {
                    lastDiskScanMs = nowMs
                    cachedDiskBytes = runCatching {
                        workDir.walkTopDown().filter { it.isFile && !it.name.endsWith(".ytdl") }.sumOf { it.length() }
                    }.getOrDefault(cachedDiskBytes)
                }

                val isPost = line.contains("[Merger]") || line.contains("[ExtractAudio]") || line.contains("Post-process")
                val (liveDownloaded, stablePct) = if (isLocalRemux) {
                    val locked = sizeStabilizer.currentTotal()
                    locked to maxOf(current.progress, 96f)
                } else {
                    sizeStabilizer.computeDownloadedAndProgress(
                        pctFromLine = if (progress >= 0f) progress else null,
                        diskBytes = cachedDiskBytes,
                        prevDownloaded = current.downloadedBytes,
                    )
                }
                val stableTotal = sizeStabilizer.currentTotal(liveDownloaded)

                val rawSpeedBps = parseSpeedBytes(speedRegex.find(trimmedLine))
                val smoothedSpeed = if (isPost || isLocalRemux) {
                    0.0
                } else {
                    speedTracker.sample(
                        cumulativeBytes = liveDownloaded,
                        reportedBps = rawSpeedBps,
                    )
                }

                val smoothEta = when {
                    isPost || isLocalRemux -> 0L
                    stableTotal > liveDownloaded && smoothedSpeed > 100.0 -> ((stableTotal - liveDownloaded) / smoothedSpeed).toLong()
                    etaInSeconds >= 0L -> etaInSeconds
                    else -> current.etaSeconds
                }

                if (!isPost && nowMs - lastEmitMs < 200L && stablePct < 99.5f) return@executeYtDlpSafe
                lastEmitMs = nowMs

                updateJob(jobId) {
                    it.copy(
                        status = if (isPost || isLocalRemux) JobStatus.CONVERTING else JobStatus.DOWNLOADING,
                        statusDetail = when {
                            isLocalRemux -> "Finalizing video..."
                            isPost -> "Converting / merging media..."
                            else -> "Downloading stream..."
                        },
                        progress = stablePct,
                        downloadedBytes = liveDownloaded,
                        totalBytes = stableTotal,
                        etaSeconds = smoothEta,
                        speedBps = smoothedSpeed,
                    )
                }
                syncForegroundService()
            }
        } catch (exc: Exception) {
            val latest = getJob(jobId)
            if (latest == null || latest.status == JobStatus.PAUSED || latest.status == JobStatus.CANCELLED) {
                throw CancellationException("Stopped by user")
            }
            throw exc
        }

        // Move completed file into selected destination folder
        val produced = workDir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && it.length() > 0L }
            ?.maxByOrNull { it.length() }
            ?: throw IOException("Download finished but no output media file was produced.")

        val finalSize = produced.length()
        val savedOut = saveStagedFileToDestination(produced, job.mode, produced.name, job.subFolder)
        workDir.deleteRecursively()

        val completed = updateJobAndGet(jobId) {
            it.copy(
                status = JobStatus.COMPLETED,
                statusDetail = "Saved to ${savedOut.locationLabel}",
                filename = savedOut.filename,
                progress = 100f,
                downloadedBytes = finalSize,
                totalBytes = finalSize,
                speedBps = 0.0,
                etaSeconds = null,
                filepath = savedOut.filepath,
                contentUri = savedOut.contentUri,
            )
        }
        persistJobs(immediate = true)
        if (completed != null) DownloadForegroundService.notifyCompleted(appContext, completed)
    }

    private fun parseSpeedBytes(match: MatchResult?): Double {
        if (match == null) return 0.0
        return parseUnitBytes(match.groupValues[1], match.groupValues[2])
    }

    private fun parseUnitBytes(numStr: String, unit: String): Double {
        val value = numStr.toDoubleOrNull() ?: return 0.0
        return when (unit) {
            "GiB" -> value * 1024 * 1024 * 1024
            "MiB" -> value * 1024 * 1024
            "KiB" -> value * 1024
            "GB" -> value * 1_000_000_000
            "MB" -> value * 1_000_000
            "KB" -> value * 1_000
            else -> value
        }
    }

    fun pauseDownload(jobId: String) {
        networkPausedIds.remove(jobId)
        DownloadForegroundService.keepPausedNotification = true
        updateJob(jobId) {
            it.copy(status = JobStatus.PAUSED, statusDetail = "Paused", speedBps = 0.0, etaSeconds = null)
        }
        persistJobs(immediate = true)
        activeTasks.remove(jobId)?.cancel()
        runCatching { YoutubeDL.getInstance().destroyProcessById(jobId) }
        syncForegroundService()
    }

    fun resumeDownload(jobId: String) {
        val job = getJob(jobId) ?: return
        if (job.status == JobStatus.COMPLETED) return
        networkPausedIds.remove(jobId)
        updateJob(jobId) { it.copy(status = JobStatus.QUEUED, statusDetail = "Resuming...", error = null) }
        persistJobs(immediate = true)
        launchJob(jobId)
        syncForegroundService()
    }

    fun cancelDownload(jobId: String) {
        networkPausedIds.remove(jobId)
        updateJob(jobId) {
            it.copy(status = JobStatus.CANCELLED, statusDetail = "Cancelled", speedBps = 0.0, etaSeconds = null)
        }
        persistJobs(immediate = true)
        activeTasks.remove(jobId)?.cancel()
        runCatching { YoutubeDL.getInstance().destroyProcessById(jobId) }
        chunkMap.remove(jobId)
        File(appContext.cacheDir, "part_$jobId").deleteRecursively()
        File(appContext.cacheDir, "yt_$jobId").deleteRecursively()
        File(appContext.cacheDir, "tb_seg_$jobId").deleteRecursively()
        syncForegroundService()
    }

    fun removeDownload(jobId: String) {
        cancelDownload(jobId)
        _jobs.update { list -> list.filterNot { it.id == jobId } }
        persistJobs(immediate = true)
        syncForegroundService()
    }

    fun pauseAll() {
        val targets = _jobs.value.filter { it.isActive }
        if (targets.isNotEmpty()) DownloadForegroundService.keepPausedNotification = true
        targets.forEach { pauseDownload(it.id) }
    }

    fun resumeAll() {
        _jobs.value.filter { it.status == JobStatus.PAUSED }.forEach { resumeDownload(it.id) }
    }

    fun cancelActiveAndPaused() {
        DownloadForegroundService.keepPausedNotification = false
        _jobs.value.filter { it.isActive || it.status == JobStatus.PAUSED }.forEach { cancelDownload(it.id) }
    }

    fun retryAllFailed() {
        _jobs.value.filter { it.status == JobStatus.FAILED || it.status == JobStatus.CANCELLED }.forEach { resumeDownload(it.id) }
    }

    fun clearCompleted() {
        _jobs.update { list -> list.filterNot { it.status == JobStatus.COMPLETED || it.status == JobStatus.CANCELLED } }
        persistJobs(immediate = true)
        syncForegroundService()
    }

    fun getJob(jobId: String): DownloadJob? = _jobs.value.firstOrNull { it.id == jobId }

    private fun updateJob(jobId: String, transform: (DownloadJob) -> DownloadJob) {
        _jobs.update { list -> list.map { if (it.id == jobId) transform(it) else it } }
        persistJobs(immediate = false)
    }

    private fun updateJobAndGet(jobId: String, transform: (DownloadJob) -> DownloadJob): DownloadJob? {
        var result: DownloadJob? = null
        _jobs.update { list ->
            list.map {
                if (it.id == jobId) {
                    val next = transform(it)
                    result = next
                    next
                } else {
                    it
                }
            }
        }
        persistJobs(immediate = true)
        return result
    }

    private fun notifyMediaScanner(file: File) {
        val ext = file.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        MediaScannerConnection.scanFile(
            appContext,
            arrayOf(file.absolutePath),
            mime?.let { arrayOf(it) },
            null,
        )
    }

    private fun syncForegroundService() {
        val all = _jobs.value
        val active = all.filter { it.isActive }
        val paused = all.filter { it.status == JobStatus.PAUSED }
        DownloadForegroundService.sync(appContext, active, paused)
    }
}
