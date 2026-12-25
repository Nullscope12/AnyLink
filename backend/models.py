from __future__ import annotations

import time
from typing import Any, Literal, Optional
from pydantic import BaseModel, Field

DownloadMode = Literal["video", "audio_mp3", "direct"]
DownloadStatus = Literal[
    "queued",
    "probing",
    "downloading",
    "paused",
    "converting",
    "completed",
    "error",
    "cancelled",
]


class FormatOption(BaseModel):
    format_id: str
    label: str
    ext: str = "mp4"
    resolution: Optional[str] = None
    height: Optional[int] = None
    filesize: Optional[int] = None
    fps: Optional[float] = None
    vcodec: Optional[str] = None
    acodec: Optional[str] = None
    is_audio_only: bool = False


class PlaylistEntry(BaseModel):
    id: str
    title: str
    url: str
    duration: Optional[float] = None
    thumbnail: Optional[str] = None
    uploader: Optional[str] = None
    filesize: Optional[int] = None
    is_direct: bool = False
    folder_path: str = ""
    request_headers: dict[str, str] = Field(default_factory=dict)
    stream_meta: dict[str, Any] = Field(default_factory=dict)


class ProbeRequest(BaseModel):
    url: str


class SiteScanRequest(BaseModel):
    url: str
    deep_scan: bool = True
    max_pages: int = 75


class ProbeResult(BaseModel):
    url: str
    source_url: Optional[str] = None
    request_headers: dict[str, str] = Field(default_factory=dict)
    kind: Literal["media", "direct"]
    title: str
    filename: str
    extractor: str = "Direct Link"
    thumbnail: Optional[str] = None
    duration: Optional[float] = None
    uploader: Optional[str] = None
    filesize: Optional[int] = None
    supports_resume: bool = True
    content_type: Optional[str] = None
    formats: list[FormatOption] = Field(default_factory=list)
    can_extract_mp3: bool = True
    is_playlist: bool = False
    playlist_count: Optional[int] = None
    playlist_title: Optional[str] = None
    playlist_entries: list[PlaylistEntry] = Field(default_factory=list)
    duplicate_job_id: Optional[str] = None
    max_threads: Optional[int] = None
    stream_meta: dict[str, Any] = Field(default_factory=dict)


class CreateDownloadRequest(BaseModel):
    url: str
    source_url: Optional[str] = None
    request_headers: dict[str, str] = Field(default_factory=dict)
    mode: DownloadMode = "video"
    format_id: Optional[str] = None
    quality_label: Optional[str] = None
    mp3_bitrate: str = "320"
    filename: Optional[str] = None
    save_dir: Optional[str] = None
    title: Optional[str] = None
    thumbnail: Optional[str] = None
    extractor: Optional[str] = None
    kind: Optional[Literal["media", "direct"]] = None
    total_bytes: Optional[int] = None
    supports_resume: Optional[bool] = None
    trim_start: Optional[str] = None
    trim_end: Optional[str] = None
    download_subtitles: bool = False
    save_thumbnail: bool = False
    turbo_threads: Optional[int] = None
    fallback_urls: list[str] = Field(default_factory=list)
    stream_meta: dict[str, Any] = Field(default_factory=dict)


class BatchCreateRequest(BaseModel):
    urls: list[str]
    mode: DownloadMode = "video"
    mp3_bitrate: str = "320"
    download_subtitles: bool = False
    save_thumbnail: bool = False


class DownloadJob(BaseModel):
    id: str
    url: str
    source_url: Optional[str] = None
    request_headers: dict[str, str] = Field(default_factory=dict)
    kind: Literal["media", "direct"] = "direct"
    mode: DownloadMode = "direct"
    title: str
    filename: str = ""
    filepath: Optional[str] = None
    temp_path: Optional[str] = None
    save_dir: str
    thumbnail: Optional[str] = None
    extractor: str = "Direct Link"
    format_id: Optional[str] = None
    quality_label: Optional[str] = None
    mp3_bitrate: str = "320"
    trim_start: Optional[str] = None
    trim_end: Optional[str] = None
    download_subtitles: bool = False
    save_thumbnail: bool = False
    turbo_threads: int = 1
    segment_progress: list[float] = Field(default_factory=list)
    status: DownloadStatus = "queued"
    status_detail: Optional[str] = None
    progress: float = 0.0
    downloaded_bytes: int = 0
    total_bytes: Optional[int] = None
    speed_bps: float = 0.0
    eta_seconds: Optional[float] = None
    supports_resume: bool = True
    fallback_urls: list[str] = Field(default_factory=list)
    stream_meta: dict[str, Any] = Field(default_factory=dict)
    error: Optional[str] = None
    created_at: float = Field(default_factory=time.time)
    completed_at: Optional[float] = None


class AppSettings(BaseModel):
    save_dir: str
    theme: str = "obsidian-prism"
    default_mp3_bitrate: str = "320"
    max_concurrent: int = 5
    speed_limit_kbps: int = 0
    turbo_threads: int = 16
    auto_sort_folders: bool = True
    site_scanner_enabled: bool = False
    custom_theme: Optional[dict[str, Any]] = None
