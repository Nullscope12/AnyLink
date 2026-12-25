package com.anylink.downloader.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.anylink.downloader.AnyLinkApp
import com.anylink.downloader.engine.AppUpdateInfo
import com.anylink.downloader.engine.AppUpdater
import com.anylink.downloader.engine.LinkEngine
import com.anylink.downloader.model.AppSettings
import com.anylink.downloader.model.DownloadJob
import com.anylink.downloader.model.DownloadMode
import com.anylink.downloader.model.PlaylistEntry
import com.anylink.downloader.model.ProbeResult
import com.anylink.downloader.model.ScannedMedia
import com.anylink.downloader.model.StreamSession
import com.anylink.downloader.scanner.SiteVideoScanner
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

class AnyLinkViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as AnyLinkApp
    val manager = app.downloadManager

    val jobs: StateFlow<List<DownloadJob>> = manager.jobs
    val settings: StateFlow<AppSettings> = manager.settings
    val networkOnline: StateFlow<Boolean> = manager.networkOnline

    private val _urlInput = MutableStateFlow("")
    val urlInput: StateFlow<String> = _urlInput.asStateFlow()

    private val _batchInput = MutableStateFlow("")
    val batchInput: StateFlow<String> = _batchInput.asStateFlow()

    private val _probing = MutableStateFlow(false)
    val probing: StateFlow<Boolean> = _probing.asStateFlow()

    private val _streamingLoading = MutableStateFlow(false)
    val streamingLoading: StateFlow<Boolean> = _streamingLoading.asStateFlow()

    private val _activeStream = MutableStateFlow<StreamSession?>(null)
    val activeStream: StateFlow<StreamSession?> = _activeStream.asStateFlow()

    private val _probeResult = MutableStateFlow<ProbeResult?>(null)
    val probeResult: StateFlow<ProbeResult?> = _probeResult.asStateFlow()

    private val _probeError = MutableStateFlow<String?>(null)
    val probeError: StateFlow<String?> = _probeError.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _scanUrlInput = MutableStateFlow("")
    val scanUrlInput: StateFlow<String> = _scanUrlInput.asStateFlow()

    private val _scannedMedia = MutableStateFlow<List<ScannedMedia>>(emptyList())
    val scannedMedia: StateFlow<List<ScannedMedia>> = _scannedMedia.asStateFlow()

    private val _teraboxNdusInput = MutableStateFlow("")
    val teraboxNdusInput: StateFlow<String> = _teraboxNdusInput.asStateFlow()

    val engineVersion: StateFlow<String> = LinkEngine.engineVersion

    val availableUpdate: StateFlow<AppUpdateInfo?> = AppUpdater.availableUpdate
    val checkingAppUpdate: StateFlow<Boolean> = AppUpdater.checking
    val updateDownloadProgress: StateFlow<Float?> = AppUpdater.downloadProgress
    val updateSpeedBps: StateFlow<Double> = AppUpdater.downloadSpeedBps
    val readyUpdateApk: StateFlow<File?> = AppUpdater.readyApkFile
    val installedAppVersion: Pair<Long, String> = AppUpdater.getInstalledVersion(app)

    private val _updatingEngine = MutableStateFlow(false)
    val updatingEngine: StateFlow<Boolean> = _updatingEngine.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val _notificationPanelOpen = MutableStateFlow(false)
    val notificationPanelOpen: StateFlow<Boolean> = _notificationPanelOpen.asStateFlow()

    private val _openQueueRequested = MutableStateFlow(false)
    val openQueueRequested: StateFlow<Boolean> = _openQueueRequested.asStateFlow()

    fun requestOpenQueueTab() {
        _openQueueRequested.value = true
    }

    fun consumeOpenQueueRequest() {
        _openQueueRequested.value = false
    }

    private var probeJob: Job? = null
    private var lastProbedUrl: String = ""
    private var activeProbingUrl: String = ""

    init {
        viewModelScope.launch {
            LinkEngine.getVersion(app)
        }
    }

    private fun extractFirstHttpUrl(raw: String): String? =
        Regex("""https?://[^\s]+""", RegexOption.IGNORE_CASE).find(raw.trim())?.value?.trim()

    private fun isLikelyHttpUrl(raw: String): Boolean =
        Regex("""^https?://(?:localhost|[^\s/.]+\.[^\s/]+)""", RegexOption.IGNORE_CASE)
            .containsMatchIn(raw.trim())

    fun setUrlInput(value: String, immediate: Boolean = false) {
        val prev = _urlInput.value
        val pastedLike = immediate || kotlin.math.abs(value.length - prev.length) >= 4
        val extracted = extractFirstHttpUrl(value)
        val stored = if (pastedLike && !extracted.isNullOrBlank()) extracted else value
        _urlInput.value = stored
        _probeError.value = null

        val clean = (extracted ?: stored).trim()
        if (stored.isBlank()) {
            probeJob?.cancel()
            lastProbedUrl = ""
            activeProbingUrl = ""
            _probing.value = false
            _probeResult.value = null
            return
        }
        if (clean == lastProbedUrl && _probeResult.value != null && !immediate) {
            return
        }
        if (clean == activeProbingUrl && _probing.value && !immediate) {
            return
        }
        if (isLikelyHttpUrl(clean) && (clean != lastProbedUrl || _probeResult.value == null || immediate)) {
            probeJob?.cancel()
            probeJob = viewModelScope.launch {
                if (!pastedLike) delay(160)
                analyzeUrlInternal(clean)
            }
        }
    }

    fun setBatchInput(value: String) {
        _batchInput.value = value
    }

    fun setScanUrlInput(value: String) {
        _scanUrlInput.value = value
    }

    fun setTeraboxNdus(value: String) {
        _teraboxNdusInput.value = value
        manager.sessionTeraboxNdus = value.trim()
    }

    fun clearProbe() {
        probeJob?.cancel()
        lastProbedUrl = ""
        _probing.value = false
        _probeResult.value = null
        _probeError.value = null
    }

    fun closeStreamPlayer() {
        _activeStream.value = null
    }

    suspend fun recoverStream(failed: StreamSession): StreamSession? =
        LinkEngine.recoverStreamSession(app, failed)

    fun dismissBanner() {
        _bannerMessage.value = null
    }

    fun handleIncomingSharedUrl(rawText: String, autoAnalyze: Boolean = true) {
        val url = Regex("""https?://[^\s]+""").find(rawText)?.value?.trim() ?: return
        _urlInput.value = url
        _probeError.value = null
        if (autoAnalyze) {
            analyzeCurrentUrl()
        } else {
            _bannerMessage.value = "Detected link: ${url.take(60)}"
        }
    }

    fun analyzeCurrentUrl() {
        val url = _urlInput.value.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            _probeError.value = "Paste a valid http:// or https:// link first"
            return
        }
        probeJob?.cancel()
        probeJob = viewModelScope.launch {
            analyzeUrlInternal(url)
        }
    }

    private suspend fun analyzeUrlInternal(targetUrl: String) {
        lastProbedUrl = targetUrl
        activeProbingUrl = targetUrl
        _probing.value = true
        _probeError.value = null
        _probeResult.value = null

        // Show instant ~250ms preview card for single YouTube videos while full formats/sizes finish in background
        if (LinkEngine.isYouTubeVideoUrl(targetUrl)) {
            val preview = LinkEngine.resolveYouTubeInstantPreview(targetUrl)
            val curPreview = extractFirstHttpUrl(_urlInput.value) ?: _urlInput.value.trim()
            if (preview != null && curPreview == targetUrl) {
                _probeResult.value = preview
            }
        }

        runCatching {
            LinkEngine.probeUrl(app, targetUrl, manager.sessionTeraboxNdus)
        }.onSuccess { result ->
            val cur = extractFirstHttpUrl(_urlInput.value) ?: _urlInput.value.trim()
            if (cur == targetUrl) {
                _probeResult.value = result
            }
        }.onFailure { exc ->
            val cur = extractFirstHttpUrl(_urlInput.value) ?: _urlInput.value.trim()
            if (cur == targetUrl) {
                // Keep instant preview card if user can still quick-download, only clear error when no preview exists
                if (_probeResult.value == null) {
                    lastProbedUrl = ""
                    _probeError.value = exc.message ?: "Failed to detect media at that link"
                }
            }
        }
        val curAfter = extractFirstHttpUrl(_urlInput.value) ?: _urlInput.value.trim()
        if (curAfter == targetUrl) {
            _probing.value = false
        }
        if (activeProbingUrl == targetUrl) {
            activeProbingUrl = ""
        }
    }

    fun streamUrlInline(
        rawUrl: String? = null,
        audioOnly: Boolean = false,
        directStreamUrl: String? = null,
        alternateStreamUrl: String? = null,
        overrideTitle: String? = null,
        overrideHeaders: Map<String, String> = emptyMap(),
        megaSpec: String? = null,
    ) {
        val target = (rawUrl ?: _urlInput.value).trim()
        if (!target.startsWith("http://") && !target.startsWith("https://")) {
            _probeError.value = "Paste a valid http:// or https:// video or music link first"
            return
        }
        viewModelScope.launch {
            _streamingLoading.value = true
            _probeError.value = null
            runCatching {
                LinkEngine.resolveStreamSession(
                    context = app,
                    rawUrl = target,
                    audioOnly = audioOnly,
                    teraboxNdus = manager.sessionTeraboxNdus,
                    directStreamUrl = directStreamUrl,
                    alternateStreamUrl = alternateStreamUrl,
                    overrideTitle = overrideTitle,
                    overrideHeaders = overrideHeaders,
                    megaSpec = megaSpec,
                )
            }.onSuccess { session ->
                _activeStream.value = session
            }.onFailure { exc ->
                val msg = exc.message ?: "Could not open stream"
                _probeError.value = msg
                _bannerMessage.value = msg
            }
            _streamingLoading.value = false
        }
    }

    fun streamPlaylistEntry(entry: PlaylistEntry, audioOnly: Boolean = false) {
        val probe = _probeResult.value
        val hdrs = entry.requestHeaders.ifEmpty { probe?.requestHeaders ?: emptyMap() }
        val lower = entry.url.lowercase()
        val isDirectOrHls = entry.isDirect || "share/streaming" in lower || ".m3u8" in lower || ".mp4" in lower
        streamUrlInline(
            rawUrl = if (isDirectOrHls || entry.megaSpec != null) (probe?.sourceUrl ?: entry.url) else entry.url,
            audioOnly = audioOnly,
            directStreamUrl = if (isDirectOrHls && entry.megaSpec == null) entry.url else null,
            alternateStreamUrl = entry.alternateStreamUrl,
            overrideTitle = entry.title,
            overrideHeaders = hdrs,
            megaSpec = entry.megaSpec,
        )
    }

    fun instantDownloadCurrentUrl(mode: DownloadMode = DownloadMode.VIDEO) {
        val url = _urlInput.value.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            _probeError.value = "Paste a valid http:// or https:// link first"
            return
        }
        probeJob?.cancel()
        lastProbedUrl = ""
        _probing.value = false
        manager.enqueueUrlQuick(url = url, mode = mode)
        _urlInput.value = ""
        _probeResult.value = null
        _bannerMessage.value = "Download started in background"
    }

    fun saveStreamOffline(session: StreamSession) {
        manager.enqueueUrlQuick(
            url = session.sourceUrl,
            mode = if (session.isVideo) DownloadMode.VIDEO else DownloadMode.AUDIO_MP3,
            customTitle = session.title,
            directUrl = if (!session.isHls && session.megaSpec == null && session.isVideo && session.extractor.lowercase() in setOf("direct", "gofile", "buzzheavier", "krakenfiles", "terabox", "mediafire", "pixeldrain", "hubcloud", "hubdrive", "4khdhub", "gdflix", "filepress", "workupload", "filebin", "bunkr", "qiwi", "send.cm", "sendspace", "streamtape", "1fichier", "yandex", "wetransfer", "swisstransfer", "upload.ee", "fileditch", "vikingfile", "akirabox", "mixdrop", "voe", "html_extractor")) session.streamUrl else null,
            engine = if (session.megaSpec != null) "MEGA" else "auto",
            requestHeaders = session.requestHeaders,
            megaSpec = session.megaSpec,
        )
        _bannerMessage.value = "Saving \"${session.title}\" offline"
    }

    fun startFromProbe(
        mode: DownloadMode,
        formatId: String?,
        customFilename: String?,
        mp3Bitrate: String,
        trimStart: String?,
        trimEnd: String?,
        subtitles: Boolean,
        thumbnail: Boolean,
        selectedPlaylistUrls: List<Pair<String, String>>,
    ) {
        val probe = _probeResult.value ?: return
        if (probe.isPlaylist) {
            if (selectedPlaylistUrls.isEmpty()) {
                _bannerMessage.value = "Select at least one episode to download"
                return
            }
            val byUrl = probe.playlistEntries.associateBy { it.url }
            selectedPlaylistUrls.forEach { (title, url) ->
                val entry = byUrl[url]
                val effectiveMode = if (entry?.isDirect == true && mode != DownloadMode.AUDIO_MP3) {
                    DownloadMode.DIRECT
                } else {
                    mode
                }
                manager.enqueueUrlQuick(
                    url = url,
                    mode = effectiveMode,
                    customTitle = title,
                    directUrl = if (entry?.isDirect == true && entry.megaSpec == null && mode != DownloadMode.AUDIO_MP3) url else null,
                    alternateStreamUrl = entry?.alternateStreamUrl,
                    formatId = formatId,
                    mp3Bitrate = mp3Bitrate,
                    filesize = entry?.filesize,
                    thumbnail = entry?.thumbnail ?: probe.thumbnail,
                    engine = when {
                        entry?.megaSpec != null -> "MEGA"
                        probe.extractor == "TeraBox" -> "TeraBox"
                        else -> "auto"
                    },
                    requestHeaders = entry?.requestHeaders?.ifEmpty { probe.requestHeaders } ?: probe.requestHeaders,
                    megaSpec = entry?.megaSpec,
                    subFolder = entry?.folderPath?.takeIf { it.isNotBlank() },
                )
            }
            _bannerMessage.value = "Queued ${selectedPlaylistUrls.size} playlist items"
        } else {
            manager.enqueueFromProbe(
                probe = probe,
                mode = mode,
                formatId = formatId,
                customFilename = customFilename,
                mp3Bitrate = mp3Bitrate,
                turboThreads = settings.value.turboThreads,
                trimStart = trimStart,
                trimEnd = trimEnd,
                downloadSubtitles = subtitles,
                saveThumbnail = thumbnail,
            )
            _bannerMessage.value = "Added \"${probe.title}\" to Queue"
        }
        _probeResult.value = null
    }

    fun startBatchDownload(mode: DownloadMode) {
        val urls = _batchInput.value.lines()
            .map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct()
        if (urls.isEmpty()) {
            _bannerMessage.value = "Paste one or more valid links (one per line)"
            return
        }
        urls.forEach { manager.enqueueUrlQuick(url = it, mode = mode) }
        _batchInput.value = ""
        _bannerMessage.value = "Queued ${urls.size} downloads"
    }

    fun runSiteScan() {
        if (!settings.value.siteScannerEnabled) {
            _bannerMessage.value = "Enable Site Video Scanner in Settings first"
            return
        }
        val url = _scanUrlInput.value.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            _bannerMessage.value = "Enter a webpage URL to scan"
            return
        }
        viewModelScope.launch {
            _scanning.value = true
            _scannedMedia.value = emptyList()
            val results = SiteVideoScanner.scanPage(app, url)
            _scannedMedia.value = results
            if (results.isEmpty()) {
                _bannerMessage.value = "No direct video streams intercepted on that page"
            }
            _scanning.value = false
        }
    }

    fun downloadScannedItem(item: ScannedMedia, mode: DownloadMode) {
        val hdrs = if (item.requestHeaders.isNotEmpty()) {
            item.requestHeaders
        } else if (item.referer.isNotBlank()) {
            mapOf("Referer" to item.referer)
        } else {
            emptyMap()
        }
        manager.enqueueUrlQuick(
            url = item.url,
            mode = mode,
            customTitle = item.title,
            directUrl = if (!item.isHls) item.url else null,
            requestHeaders = hdrs,
        )
        _bannerMessage.value = "Downloading ${item.title}"
    }

    fun updateYtDlpEngine() {
        if (_updatingEngine.value) return
        viewModelScope.launch {
            _updatingEngine.value = true
            runCatching {
                val msg = LinkEngine.updateEngine(app)
                LinkEngine.getVersion(app)
                _bannerMessage.value = msg
            }.onFailure { exc ->
                _bannerMessage.value = "Update failed: ${exc.message}"
            }
            _updatingEngine.value = false
        }
    }

    fun checkForAppUpdates(manual: Boolean = true) {
        viewModelScope.launch {
            runCatching {
                AppUpdater.checkForUpdate(app, notifyIfAvailable = !manual, manualCheck = manual)
            }.onSuccess { info ->
                if (manual && info == null) {
                    _bannerMessage.value = "You are already on the latest version (v${installedAppVersion.second})"
                }
            }.onFailure { exc ->
                if (manual) {
                    _bannerMessage.value = "Update check failed: ${exc.message ?: "Network error"}"
                }
            }
        }
    }

    fun downloadAndInstallAppUpdate() {
        val info = availableUpdate.value ?: return
        if (updateDownloadProgress.value != null) return
        viewModelScope.launch {
            runCatching {
                val apkFile = AppUpdater.downloadAndPrepareApk(app, info)
                val started = AppUpdater.launchApkInstaller(app, apkFile)
                if (!started) {
                    _bannerMessage.value = "Allow 'Install unknown apps' for AnyLink, then tap Install"
                }
            }.onFailure { exc ->
                _bannerMessage.value = "Update download failed: ${exc.message}"
            }
        }
    }

    fun installReadyUpdateApk() {
        val apk = readyUpdateApk.value ?: return
        AppUpdater.launchApkInstaller(app, apk)
    }

    fun openNotificationPanel() {
        _notificationPanelOpen.value = true
        if (availableUpdate.value == null) {
            checkForAppUpdates(manual = false)
        }
    }

    fun closeNotificationPanel() {
        _notificationPanelOpen.value = false
    }

    fun dismissAppUpdateDialog() {
        _notificationPanelOpen.value = false
    }

    fun setCustomSaveFolder(uri: Uri) {
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            app.contentResolver.takePersistableUriPermission(uri, flags)
        }
        val label = runCatching {
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val rel = docId.substringAfter(':', "").trim('/')
            val vol = docId.substringBefore(':', "")
            when {
                rel.isNotBlank() && vol.equals("primary", ignoreCase = true) -> rel
                rel.isNotBlank() -> "$vol/$rel"
                vol.equals("primary", ignoreCase = true) -> "Internal Storage"
                docId.isNotBlank() -> docId
                else -> "Custom Folder"
            }
        }.getOrDefault("Custom Folder")

        manager.updateSettings {
            it.copy(customSaveTreeUri = uri.toString(), customSaveLabel = label)
        }
        _bannerMessage.value = "Save folder set to $label"
    }

    fun resetCustomSaveFolder() {
        val oldUri = settings.value.customSaveTreeUri
        if (!oldUri.isNullOrBlank()) {
            runCatching {
                app.contentResolver.releasePersistableUriPermission(
                    Uri.parse(oldUri),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        manager.updateSettings {
            it.copy(customSaveTreeUri = null, customSaveLabel = null)
        }
        _bannerMessage.value = "Save folder reset to Downloads/AnyLink"
    }

    fun openDownloadedFile(job: DownloadJob) {
        val path = job.filepath
        if (!path.isNullOrBlank()) {
            val file = File(path)
            if (file.exists()) {
                runCatching {
                    val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
                    val ext = file.extension.lowercase()
                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, mime)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    app.startActivity(Intent.createChooser(intent, "Open with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure {
                    Toast.makeText(app, "Saved at: ${file.absolutePath}", Toast.LENGTH_LONG).show()
                }
                return
            }
        }
        val contentUriStr = job.contentUri
        if (!contentUriStr.isNullOrBlank()) {
            runCatching {
                val uri = Uri.parse(contentUriStr)
                val ext = job.filename.substringAfterLast('.', "").lowercase()
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: app.contentResolver.getType(uri)
                    ?: "*/*"
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(Intent.createChooser(intent, "Open with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure {
                Toast.makeText(app, "Saved in custom folder (${job.filename})", Toast.LENGTH_LONG).show()
            }
            return
        }
        Toast.makeText(app, "File no longer exists on storage", Toast.LENGTH_SHORT).show()
    }

    fun shareDownloadedFile(job: DownloadJob) {
        val path = job.filepath
        if (!path.isNullOrBlank()) {
            val file = File(path)
            if (file.exists()) {
                runCatching {
                    val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
                    val ext = file.extension.lowercase()
                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    app.startActivity(Intent.createChooser(intent, "Share file").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                return
            }
        }
        val contentUriStr = job.contentUri
        if (!contentUriStr.isNullOrBlank()) {
            runCatching {
                val uri = Uri.parse(contentUriStr)
                val ext = job.filename.substringAfterLast('.', "").lowercase()
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: app.contentResolver.getType(uri)
                    ?: "*/*"
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(Intent.createChooser(intent, "Share file").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}
