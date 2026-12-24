package com.anylink.downloader.model

import kotlinx.serialization.Serializable

@Serializable
enum class DownloadMode(val wire: String, val label: String) {
    VIDEO("video", "Video (MP4)"),
    AUDIO_MP3("audio_mp3", "Audio (MP3)"),
    DIRECT("direct", "Direct File"),
}

@Serializable
enum class JobStatus(val wire: String) {
    QUEUED("queued"),
    PROBING("probing"),
    DOWNLOADING("downloading"),
    CONVERTING("converting"),
    PAUSED("paused"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled"),
}

data class ProbeFormat(
    val formatId: String,
    val label: String,
    val ext: String = "mp4",
    val filesize: Long? = null,
    val height: Int? = null,
)

data class PlaylistEntry(
    val id: String,
    val title: String,
    val url: String,
    val duration: Double? = null,
    val filesize: Long? = null,
    val thumbnail: String? = null,
    val alternateStreamUrl: String? = null,
    val requestHeaders: Map<String, String> = emptyMap(),
    val isDirect: Boolean = false,
    val folderPath: String = "",
    val megaSpec: String? = null,
)

data class ProbeResult(
    val kind: String, // "video" | "direct"
    val url: String,
    val sourceUrl: String = url,
    val title: String,
    val filename: String,
    val filesize: Long? = null,
    val duration: Double? = null,
    val thumbnail: String? = null,
    val extractor: String = "generic",
    val formats: List<ProbeFormat> = emptyList(),
    val isPlaylist: Boolean = false,
    val playlistEntries: List<PlaylistEntry> = emptyList(),
    val supportsResume: Boolean = false,
    val directUrl: String? = null,
    val alternateStreamUrl: String? = null,
    val requestHeaders: Map<String, String> = emptyMap(),
    val megaSpec: String? = null,
)

data class StreamSession(
    val streamUrl: String,
    val audioStreamUrl: String? = null,
    val sourceUrl: String,
    val title: String,
    val extractor: String,
    val isVideo: Boolean = true,
    val isHls: Boolean = false,
    val mimeType: String? = null,
    val thumbnail: String? = null,
    val requestHeaders: Map<String, String> = emptyMap(),
    val fallbackStreamUrl: String? = null,
    val fallbackHeaders: Map<String, String> = emptyMap(),
    val fallbackIsHls: Boolean = false,
    val megaSpec: String? = null,
)

data class ChunkState(
    val index: Int,
    val start: Long,
    val end: Long,
    @Volatile var current: Long,
    val partPath: String,
) {
    val downloaded: Long get() = (current - start).coerceAtLeast(0L)
    val done: Boolean get() = current > end
}

@Serializable
data class DownloadJob(
    val id: String,
    val url: String,
    val title: String,
    val filename: String,
    val mode: DownloadMode = DownloadMode.VIDEO,
    val formatId: String? = null,
    val mp3Bitrate: String = "320",
    val status: JobStatus = JobStatus.QUEUED,
    val statusDetail: String = "Queued",
    val progress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBps: Double = 0.0,
    val etaSeconds: Long? = null,
    val filepath: String? = null,
    val contentUri: String? = null,
    val saveDir: String = "",
    val thumbnail: String? = null,
    val engine: String = "auto",
    val supportsResume: Boolean = false,
    val turboThreads: Int = 16,
    val trimStart: String? = null,
    val trimEnd: String? = null,
    val downloadSubtitles: Boolean = false,
    val saveThumbnail: Boolean = false,
    val error: String? = null,
    val directUrl: String? = null,
    val alternateStreamUrl: String? = null,
    val requestHeaders: Map<String, String> = emptyMap(),
    val megaSpec: String? = null,
    val subFolder: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
) {
    val isActive: Boolean
        get() = status == JobStatus.QUEUED ||
            status == JobStatus.PROBING ||
            status == JobStatus.DOWNLOADING ||
            status == JobStatus.CONVERTING
}

data class ScannedMedia(
    val url: String,
    val title: String,
    val isHls: Boolean,
    val mime: String,
    val sizeBytes: Long = 0L,
    val referer: String = "",
    val isDirectDownload: Boolean = false,
    val requestHeaders: Map<String, String> = emptyMap(),
)

@Serializable
data class AppSettings(
    val defaultMp3Bitrate: String = "320",
    val maxConcurrent: Int = 5,
    val turboThreads: Int = 16,
    val speedLimitKbps: Int = 0,
    val autoSortFolders: Boolean = true,
    val clipboardWatcher: Boolean = true,
    val siteScannerEnabled: Boolean = true,
    val autoResumeOnNetwork: Boolean = true,
    val autoUpdateEngine: Boolean = true,
    val customSaveTreeUri: String? = null,
    val customSaveLabel: String? = null,
    val settingsVersion: Int = 3,
)
