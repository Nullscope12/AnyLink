from __future__ import annotations

import asyncio
import json
import os
import random
import re
import shutil
import sys
import time
import uuid
from collections import deque
from pathlib import Path
from typing import Any, Callable, Coroutine, Optional
from urllib.parse import parse_qs, urlencode, urlparse, urlunparse

import aiohttp
import yt_dlp

from cloud_hosts import is_embed_player_host, resolve_cloud_host
from hosts import (
    build_terabox_streaming_url,
    resolve_known_file_host,
    resolve_social_and_cloud_fallback,
)
from logic import (
    HAS_CURL_CFFI,
    download_with_ffmpeg_stream,
    resolve_complex_video_url,
)

if HAS_CURL_CFFI:
    from curl_cffi.requests import AsyncSession as CurlAsyncSession  # type: ignore
else:
    CurlAsyncSession = None  # type: ignore
from models import (
    AppSettings,
    CreateDownloadRequest,
    DownloadJob,
    FormatOption,
    PlaylistEntry,
    ProbeResult,
)
from resolver import (
    CaptchaBlockedError,
    classify_stream_bytes,
    resolve_html_download,
    rewrite_share_url,
    with_origin_if_needed,
)
from utils import (
    build_module_command,
    extract_filename_from_headers,
    get_app_data_dir,
    get_default_downloads_dir,
    is_html_content_type,
    kill_process_tree,
    sanitize_filename,
    unique_filepath,
)

BASE_DIR = Path(__file__).resolve().parent
DATA_DIR = get_app_data_dir()
STATE_FILE = DATA_DIR / "state.json"
SETTINGS_FILE = DATA_DIR / "settings.json"

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)

VIDEO_EXTENSIONS = {".mp4", ".mkv", ".webm", ".mov", ".avi", ".flv", ".m4v", ".ts", ".wmv", ".3gp"}
AUDIO_EXTENSIONS = {".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav", ".wma", ".alac"}
IMAGE_EXTENSIONS = {".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".bmp", ".tiff", ".avif", ".heic", ".ico"}
MEDIA_EXTENSIONS = VIDEO_EXTENSIONS | AUDIO_EXTENSIONS


def normalize_url(raw_url: str) -> str:
    url = raw_url.strip()
    if not url:
        raise ValueError("URL cannot be empty")
    if not re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*://", url):
        url = f"https://{url}"
    parsed = urlparse(url)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        raise ValueError("Please enter a valid HTTP or HTTPS link")
    return url


def _safe_int(val: Any) -> Optional[int]:
    if val is None or val in ("NA", "None", ""):
        return None
    try:
        return int(float(val))
    except (ValueError, TypeError):
        return None


def _safe_float(val: Any) -> Optional[float]:
    if val is None or val in ("NA", "None", ""):
        return None
    try:
        return float(val)
    except (ValueError, TypeError):
        return None


def _is_generic_name(name: Optional[str]) -> bool:
    if not name:
        return True
    stem = Path(name).stem.strip().lower()
    if not stem or stem.isdigit():
        return True
    return stem in {
        "video", "download", "embed", "embed video", "stream", "media",
        "file", "untitled", "untitled media", "index", "watch", "play",
    }


def optimal_turbo_threads(url: str, total_size: Optional[int], user_max: int) -> int:
    max_allowed = max(1, min(16, int(user_max or 16)))
    sz = int(total_size or 0)
    if 1 <= sz < 512 * 1024:
        return 1
    if sz <= 0:
        size_cap = min(max_allowed, 8)
    elif sz < 2 * 1024 * 1024:
        size_cap = 2
    elif sz < 12 * 1024 * 1024:
        size_cap = 6
    elif sz < 40 * 1024 * 1024:
        size_cap = 10
    else:
        size_cap = max_allowed
    low = (url or "").lower()
    if "pixeldrain." in low:
        host_cap = 4
    elif any(h in low for h in ("gofile.io", "mediafire.com", "1fichier.com", "krakenfiles.com", "mega.nz", "mega.co.nz")):
        host_cap = 6
    elif any(h in low for h in ("buzzheavier.com", "bzzhr.co", "fuckingfast.co", "terabox", "1024tera")):
        host_cap = 8
    else:
        host_cap = max_allowed
    return max(1, min(max_allowed, size_cap, host_cap))


def step_down_turbo_threads(current: int) -> int:
    if current > 8:
        return 8
    if current > 4:
        return 4
    if current > 2:
        return 2
    return 1


_MIRROR_PICKER_HOSTS = frozenset(
    {"hubcloud", "hubdrive", "4khdhub", "gdflix", "filepress", "vcloud", "fastdl", "vidbox"}
)


def _is_transient_network_error(exc: BaseException) -> bool:
    """Return True for network/interface switches, socket resets, DNS drops, or timeouts."""
    if isinstance(exc, aiohttp.ClientResponseError):
        return exc.status in (408, 429) or exc.status >= 500
    if isinstance(exc, (aiohttp.ClientError, asyncio.TimeoutError, TimeoutError, OSError, ConnectionError)):
        return True
    msg = str(exc).lower()
    if re.search(r"http\s*(?:400|401|403|404|410|416|451)", msg):
        return False
    return any(
        tok in msg
        for tok in (
            "timed out",
            "timeout",
            "connection reset",
            "broken pipe",
            "cannot connect",
            "name resolution",
            "getaddrinfo",
            "network is unreachable",
            "server disconnected",
            "connection aborted",
            "socket",
            "temporary failure",
            "ssl",
            "curl:",
            "reset by peer",
            "eof",
            "urlopen error",
            "unable to download",
        )
    )


class AsyncRateLimiter:
    """Simple async token-bucket rate limiter shared across segments of a job."""

    def __init__(self, get_limit_bps: Callable[[], float]) -> None:
        self._get_limit_bps = get_limit_bps
        self._lock = asyncio.Lock()
        self._tokens = 0.0
        self._last = time.monotonic()

    async def throttle(self, num_bytes: int) -> None:
        limit = self._get_limit_bps()
        if limit <= 0:
            return
        async with self._lock:
            now = time.monotonic()
            elapsed = now - self._last
            self._last = now
            self._tokens = min(limit, self._tokens + elapsed * limit)
            self._tokens -= num_bytes
            if self._tokens < 0:
                wait_for = (-self._tokens) / limit
                await asyncio.sleep(min(wait_for, 1.5))


class DownloadManager:
    def __init__(self, stateless: bool = False) -> None:
        self.stateless = stateless
        if not stateless:
            DATA_DIR.mkdir(parents=True, exist_ok=True)
        self.session_id = uuid.uuid4().hex
        self.session_terabox_ndus: str = ""
        self.settings = self._load_settings()
        self.jobs: dict[str, DownloadJob] = {}
        self.active_tasks: dict[str, asyncio.Task[None]] = {}
        self.active_procs: dict[str, asyncio.subprocess.Process] = {}
        self.pause_flags: dict[str, bool] = {}
        self.cancel_flags: dict[str, bool] = {}
        self._listeners: set[Callable[[dict[str, Any]], Coroutine[Any, Any, None]]] = set()
        self._last_broadcast: dict[str, float] = {}
        self._semaphore = asyncio.Semaphore(self.settings.max_concurrent)
        # Always start fresh on launch by clearing any prior stored links, cookies, or temp state
        if not stateless:
            self.clear_session_data()

    # ------------------------------------------------------------------
    # Settings & Persistence
    # ------------------------------------------------------------------
    def _ensure_sorted_subfolders(self, base_dir: str) -> None:
        root = Path(base_dir)
        root.mkdir(parents=True, exist_ok=True)
        if self.settings.auto_sort_folders:
            for sub in ("Music", "Videos", "Pictures", "Files"):
                (root / sub).mkdir(parents=True, exist_ok=True)

    def _load_settings(self) -> AppSettings:
        if self.stateless:
            return AppSettings(save_dir=get_default_downloads_dir(), auto_sort_folders=False)
        if SETTINGS_FILE.exists():
            try:
                data = json.loads(SETTINGS_FILE.read_text(encoding="utf-8"))
                settings = AppSettings(**data)
                Path(settings.save_dir).mkdir(parents=True, exist_ok=True)
                if settings.auto_sort_folders:
                    for sub in ("Music", "Videos", "Pictures", "Files"):
                        (Path(settings.save_dir) / sub).mkdir(parents=True, exist_ok=True)
                return settings
            except Exception:
                pass
        default_dir = get_default_downloads_dir()
        settings = AppSettings(save_dir=default_dir, auto_sort_folders=True)
        self._save_settings(settings)
        return settings

    def _save_settings(self, settings: Optional[AppSettings] = None) -> None:
        if self.stateless:
            return
        target = settings or self.settings
        SETTINGS_FILE.write_text(
            target.model_dump_json(indent=2), encoding="utf-8"
        )

    def update_settings(self, updates: dict[str, Any]) -> AppSettings:
        data = self.settings.model_dump()
        allowed = (
            "save_dir",
            "theme",
            "default_mp3_bitrate",
            "max_concurrent",
            "speed_limit_kbps",
            "turbo_threads",
            "auto_sort_folders",
            "site_scanner_enabled",
            "custom_theme",
        )
        for key in allowed:
            if key in updates and updates[key] is not None:
                data[key] = updates[key]
        if data["save_dir"]:
            Path(data["save_dir"]).mkdir(parents=True, exist_ok=True)
        data["max_concurrent"] = max(1, min(10, int(data["max_concurrent"])))
        data["turbo_threads"] = max(1, min(16, int(data["turbo_threads"])))
        data["speed_limit_kbps"] = max(0, int(data["speed_limit_kbps"]))
        self.settings = AppSettings(**data)
        self._ensure_sorted_subfolders(self.settings.save_dir)
        self._semaphore = asyncio.Semaphore(self.settings.max_concurrent)
        self._save_settings()
        return self.settings

    def clear_session_data(self) -> None:
        """Wipe all stored links, job state, request cookies/headers, and temp parts."""
        for jid, proc in list(self.active_procs.items()):
            if proc and proc.pid:
                kill_process_tree(proc.pid)
        for task in list(self.active_tasks.values()):
            if not task.done():
                task.cancel()

        # Clean temp partial artifacts from in-memory jobs
        for job in list(self.jobs.values()):
            self._cleanup_temp_files(job)

        # Clean temp partial artifacts from any prior persisted state before removing it
        if STATE_FILE.exists():
            try:
                raw = json.loads(STATE_FILE.read_text(encoding="utf-8"))
                for item in raw:
                    try:
                        self._cleanup_temp_files(DownloadJob(**item))
                    except Exception:
                        pass
            except Exception:
                pass
            try:
                STATE_FILE.unlink()
            except Exception:
                pass

        tmp_state = STATE_FILE.with_suffix(".tmp")
        if tmp_state.exists():
            try:
                tmp_state.unlink()
            except Exception:
                pass

        self.jobs.clear()
        self.active_tasks.clear()
        self.active_procs.clear()
        self.pause_flags.clear()
        self.cancel_flags.clear()
        self._last_broadcast.clear()
        self.session_terabox_ndus = ""

    def _save_state(self) -> None:
        if self.stateless:
            return
        try:
            ordered = sorted(
                self.jobs.values(), key=lambda j: j.created_at, reverse=True
            )
            payload = [j.model_dump() for j in ordered]
            tmp = STATE_FILE.with_suffix(".tmp")
            tmp.write_text(json.dumps(payload, indent=2), encoding="utf-8")
            tmp.replace(STATE_FILE)
        except Exception:
            pass

    def _resolve_save_dir(self, base_dir: str, mode: str, filename: str) -> str:
        if not self.settings.auto_sort_folders:
            return base_dir
        ext = Path(filename).suffix.lower()
        if mode == "audio_mp3" or ext in AUDIO_EXTENSIONS:
            sub = "Music"
        elif mode == "video" or ext in VIDEO_EXTENSIONS:
            sub = "Videos"
        elif ext in IMAGE_EXTENSIONS:
            sub = "Pictures"
        else:
            sub = "Files"
        target = Path(base_dir) / sub
        target.mkdir(parents=True, exist_ok=True)
        return str(target)

    def find_duplicate(self, url: str) -> Optional[str]:
        norm = url.strip().rstrip("/")
        for j in self.list_jobs():
            if j.status == "cancelled":
                continue
            if j.url.strip().rstrip("/") == norm or (
                j.source_url and j.source_url.strip().rstrip("/") == norm
            ):
                return j.id
        return None

    # ------------------------------------------------------------------
    # WebSocket Broadcasts
    # ------------------------------------------------------------------
    def add_listener(
        self, cb: Callable[[dict[str, Any]], Coroutine[Any, Any, None]]
    ) -> None:
        self._listeners.add(cb)

    def remove_listener(
        self, cb: Callable[[dict[str, Any]], Coroutine[Any, Any, None]]
    ) -> None:
        self._listeners.discard(cb)

    async def broadcast_job(self, job: DownloadJob, force: bool = False) -> None:
        now = time.monotonic()
        if not force:
            last = self._last_broadcast.get(job.id, 0.0)
            if now - last < 0.08:
                return
        self._last_broadcast[job.id] = now
        event = {"type": "job_update", "job": job.model_dump()}
        dead = []
        for cb in list(self._listeners):
            try:
                await cb(event)
            except Exception:
                dead.append(cb)
        for cb in dead:
            self._listeners.discard(cb)

    async def broadcast_remove(self, job_id: str) -> None:
        event = {"type": "job_removed", "job_id": job_id}
        for cb in list(self._listeners):
            try:
                await cb(event)
            except Exception:
                pass

    # ------------------------------------------------------------------
    # Link Probing (Direct + File-Host Landing Pages + 1000+ Platforms)
    # ------------------------------------------------------------------
    async def probe_url(self, raw_url: str) -> ProbeResult:
        orig_url = normalize_url(raw_url)
        url = rewrite_share_url(orig_url)
        dup_id = self.find_duplicate(orig_url) or self.find_duplicate(url)

        # 0. Dedicated cloud-host & multi-server resolver (HubCloud, HubDrive, 4KHDHub, GreenMotors, Pixeldrain 451 check, VidBox, GDFlix, FilePress)
        cloud_res = await resolve_cloud_host(url)
        host_res = cloud_res or await resolve_known_file_host(
            url, terabox_ndus=self.session_terabox_ndus or None
        )
        if host_res and host_res.get("files"):
            files = host_res["files"]
            first = files[0]
            ext = Path(first["filename"]).suffix.lower()
            can_mp3 = ext in MEDIA_EXTENSIONS
            if len(files) > 1:
                col_title = host_res.get("collection_title") or f"{host_res['host']} ({len(files)} files)"
                is_stream_list = host_res["host"].lower() == "vidbox" or first.get("stream_kind") == "media"
                return ProbeResult(
                    url=first["url"],
                    source_url=orig_url,
                    request_headers=first.get("request_headers") or {},
                    kind="media" if is_stream_list else "direct",
                    title=col_title,
                    filename=first["filename"],
                    extractor=host_res["host"],
                    thumbnail=first.get("thumbnail"),
                    filesize=first.get("filesize"),
                    supports_resume=not is_stream_list and bool(first.get("is_direct", True)),
                    formats=[],
                    can_extract_mp3=can_mp3 or is_stream_list,
                    is_playlist=True,
                    playlist_count=len(files),
                    playlist_title=col_title,
                    playlist_entries=[
                        PlaylistEntry(
                            id=f["id"],
                            title=f["filename"],
                            url=f["url"],
                            duration=f.get("duration"),
                            thumbnail=f.get("thumbnail"),
                            filesize=f.get("filesize"),
                            is_direct=bool(f.get("is_direct", not is_stream_list)),
                            folder_path=str(f.get("folder_path") or ""),
                            request_headers=f.get("request_headers") or {},
                            stream_meta=f.get("stream_meta") or {},
                        )
                        for f in files
                    ],
                    duplicate_job_id=dup_id,
                    max_threads=1 if first.get("single_connection") else first.get("max_threads"),
                    stream_meta=first.get("stream_meta") or {},
                )
            first_kind = "media" if first.get("stream_kind") == "media" and not first.get("stream_meta") else "direct"
            first_size = first.get("filesize")
            first_resume = first.get("supports_resume", True)
            if first_kind == "direct" and first_size is None and not first.get("single_connection") and not first.get("stream_meta"):
                hdr_probe = await self._probe_http_headers(
                    first["url"], extra_headers=first.get("request_headers")
                )
                if hdr_probe:
                    first_size = hdr_probe.get("filesize")
                    first_resume = bool(hdr_probe.get("supports_resume", first_resume))
            return ProbeResult(
                url=first["url"],
                source_url=orig_url,
                request_headers=first.get("request_headers") or {},
                kind=first_kind,
                title=first["title"],
                filename=first["filename"],
                extractor=host_res["host"],
                thumbnail=first.get("thumbnail"),
                filesize=first_size,
                duration=first.get("duration"),
                supports_resume=first_resume,
                formats=[
                    FormatOption(
                        format_id="bestvideo+bestaudio/best",
                        label="Best Available (Stream)",
                        ext="mp4",
                        resolution="Auto",
                    )
                ]
                if first_kind == "media"
                else [],
                can_extract_mp3=can_mp3 or first_kind == "media",
                duplicate_job_id=dup_id or self.find_duplicate(first["url"]),
                max_threads=1 if first.get("single_connection") else first.get("max_threads"),
                stream_meta=first.get("stream_meta") or {},
            )

        # 0a. Known embed streaming players (VidBox Flux/Crate servers) -> skip slow yt-dlp
        if is_embed_player_host(url):
            emb_res = await resolve_html_download(url)
            if not emb_res:
                emb_res = await resolve_complex_video_url(url)
            if emb_res:
                fname = emb_res["filename"]
                return ProbeResult(
                    url=emb_res["final_url"],
                    source_url=orig_url,
                    request_headers=with_origin_if_needed(emb_res.get("request_headers")),
                    kind="media" if emb_res.get("stream_kind") == "media" else "direct",
                    title=emb_res.get("title") or Path(fname).stem or "Stream Video",
                    filename=fname,
                    extractor=urlparse(url).hostname or "embed",
                    filesize=emb_res.get("filesize"),
                    supports_resume=emb_res.get("supports_resume", True),
                    content_type=emb_res.get("content_type"),
                    formats=[
                        FormatOption(
                            format_id="bestvideo+bestaudio/best",
                            label="Best Available (Stream)",
                            ext="mp4",
                            resolution="Auto",
                        )
                    ]
                    if emb_res.get("stream_kind") == "media"
                    else [],
                    can_extract_mp3=True,
                )
            raise ValueError("This streaming server didn't return a playable stream — try another server or Site Scanner.")

        direct_info = await self._probe_http_headers(url)

        if direct_info and direct_info["is_direct"]:
            filename = direct_info["filename"]
            ext = Path(filename).suffix.lower()
            can_mp3 = ext in MEDIA_EXTENSIONS or (
                (direct_info["content_type"] or "").startswith(("video/", "audio/"))
            )
            return ProbeResult(
                url=direct_info["final_url"],
                source_url=orig_url,
                kind="direct",
                title=Path(filename).stem or filename,
                filename=filename,
                extractor=urlparse(orig_url).hostname or "Direct Link",
                filesize=direct_info["filesize"],
                supports_resume=direct_info["supports_resume"],
                content_type=direct_info["content_type"],
                formats=[],
                can_extract_mp3=can_mp3,
                duplicate_job_id=dup_id or self.find_duplicate(direct_info["final_url"]),
            )

        # Try yt-dlp for 1000+ video/audio platforms
        yt_error: Optional[Exception] = None
        try:
            yt_result = await asyncio.to_thread(self._probe_ytdlp_sync, url)
            if yt_result is not None:
                yt_result.source_url = orig_url
                yt_result.duplicate_job_id = dup_id or self.find_duplicate(yt_result.url)
                return yt_result
        except Exception as exc:
            yt_error = exc

        # For Meta (Instagram / Threads), try native Polaris GraphQL / curl_cffi fallback
        # immediately before slow generic HTML scraping.
        host_lower = (urlparse(url).hostname or "").lower()
        is_meta_host = any(h in host_lower for h in ("instagram.com", "instagr.am", "threads.net", "threads.com"))
        resolved: Optional[dict[str, Any]] = None
        if is_meta_host:
            resolved = await resolve_social_and_cloud_fallback(url)

        # Fallback: inspect HTML landing pages for direct download buttons / file links
        # (e.g., gfxdrive, MediaFire, Google Drive confirm, <a download>, <video src>, etc.)
        if not resolved and not is_meta_host:
            try:
                resolved = await resolve_html_download(url)
            except CaptchaBlockedError as exc:
                raise ValueError(str(exc)) from exc

        if not resolved and not is_meta_host:
            resolved = await resolve_social_and_cloud_fallback(url)

        if not resolved and not is_meta_host:
            resolved = await resolve_complex_video_url(url)

        if resolved:
            filename = resolved["filename"]
            ext = Path(filename).suffix.lower()
            if resolved.get("stream_kind") == "media":
                return ProbeResult(
                    url=resolved["final_url"],
                    source_url=orig_url,
                    request_headers=resolved["request_headers"],
                    kind="media",
                    title=resolved.get("title") or Path(filename).stem or "Embed Video",
                    filename=filename,
                    extractor=urlparse(orig_url).hostname or "Embed Video",
                    filesize=resolved.get("filesize"),
                    supports_resume=True,
                    content_type=resolved.get("content_type"),
                    formats=[
                        FormatOption(
                            format_id="bestvideo+bestaudio/best",
                            label="Best Available (Stream)",
                            ext="mp4",
                            resolution="Auto",
                        )
                    ],
                    can_extract_mp3=True,
                    duplicate_job_id=dup_id or self.find_duplicate(resolved["final_url"]),
                )
            can_mp3 = ext in MEDIA_EXTENSIONS or (
                (resolved["content_type"] or "").startswith(("video/", "audio/"))
            )
            res_size = resolved.get("filesize")
            res_resume = bool(resolved.get("supports_resume", False))
            if res_size is None:
                hdr_probe = await self._probe_http_headers(
                    resolved["final_url"], extra_headers=resolved.get("request_headers")
                )
                if hdr_probe:
                    res_size = hdr_probe.get("filesize")
                    res_resume = bool(hdr_probe.get("supports_resume", res_resume))
            return ProbeResult(
                url=resolved["final_url"],
                source_url=orig_url,
                request_headers=resolved["request_headers"],
                kind="direct",
                title=resolved.get("title") or Path(filename).stem or filename,
                filename=filename,
                extractor=urlparse(orig_url).hostname or "Direct Link",
                filesize=res_size,
                supports_resume=res_resume,
                content_type=resolved["content_type"],
                formats=[],
                can_extract_mp3=can_mp3,
                duplicate_job_id=dup_id or self.find_duplicate(resolved["final_url"]),
            )

        if direct_info and direct_info.get("is_manifest"):
            base_stem = Path(direct_info["filename"]).stem or "Stream Video"
            out_name = sanitize_filename(f"{base_stem}.mp4")
            return ProbeResult(
                url=direct_info["final_url"],
                source_url=orig_url,
                kind="media",
                title=base_stem,
                filename=out_name,
                extractor=urlparse(orig_url).hostname or "HLS/DASH Stream",
                filesize=None,
                supports_resume=False,
                content_type=direct_info["content_type"],
                formats=[
                    FormatOption(
                        format_id="bestvideo+bestaudio/best",
                        label="Best Available (Stream)",
                        ext="mp4",
                        resolution="Auto",
                    )
                ],
                can_extract_mp3=True,
                duplicate_job_id=dup_id or self.find_duplicate(direct_info["final_url"]),
            )

        if direct_info and direct_info.get("reachable") and not is_html_content_type(direct_info.get("content_type")):
            filename = direct_info["filename"]
            return ProbeResult(
                url=direct_info["final_url"],
                source_url=orig_url,
                kind="direct",
                title=Path(filename).stem or filename,
                filename=filename,
                extractor=urlparse(orig_url).hostname or "Direct Link",
                filesize=direct_info["filesize"],
                supports_resume=direct_info["supports_resume"],
                content_type=direct_info["content_type"],
                formats=[],
                can_extract_mp3=False,
                duplicate_job_id=dup_id,
            )

        if yt_error:
            raise ValueError(f"Could not inspect link: {yt_error}") from yt_error
        raise ValueError("No downloadable media or file found at this link")

    async def _probe_http_headers(
        self, url: str, extra_headers: Optional[dict[str, str]] = None
    ) -> Optional[dict[str, Any]]:
        timeout = aiohttp.ClientTimeout(total=12, connect=8)
        headers = {
            "User-Agent": USER_AGENT,
            "Accept-Encoding": "identity",
            **(extra_headers or {}),
        }
        try:
            async with aiohttp.ClientSession(timeout=timeout, headers=headers) as session:
                resp_headers = None
                status = 0
                final_url = url
                try:
                    async with session.head(url, allow_redirects=True) as resp:
                        status = resp.status
                        resp_headers = resp.headers
                        final_url = str(resp.url)
                except Exception:
                    status = 0

                sample_bytes = b""
                if status in (0, 403, 405, 501) or (
                    resp_headers and not resp_headers.get("Content-Length")
                ):
                    try:
                        async with session.get(
                            url,
                            headers={"Range": "bytes=0-511"},
                            allow_redirects=True,
                        ) as resp:
                            status = resp.status
                            resp_headers = resp.headers
                            final_url = str(resp.url)
                            if status < 400:
                                sample_bytes = await resp.content.read(512)
                    except Exception:
                        status = 0
                        resp_headers = None

                if not resp_headers or status >= 400:
                    if HAS_CURL_CFFI and CurlAsyncSession is not None:
                        try:
                            async with CurlAsyncSession(impersonate="chrome", timeout=12) as cs:
                                r = await cs.get(
                                    url,
                                    headers={**headers, "Range": "bytes=0-511"},
                                    allow_redirects=True,
                                    stream=True,
                                )
                                try:
                                    status = int(r.status_code)
                                    resp_headers = {str(k): str(v) for k, v in r.headers.items()}
                                    final_url = str(r.url)
                                finally:
                                    await r.aclose()
                        except Exception:
                            pass
                    if not resp_headers or status >= 400:
                        try:
                            async with session.get(
                                url,
                                headers={"User-Agent": "AnyLink/2.0 (Universal Downloader)", "Range": "bytes=0-511"},
                                allow_redirects=True,
                            ) as r_alt:
                                if r_alt.status < 400:
                                    status = r_alt.status
                                    resp_headers = r_alt.headers
                                    final_url = str(r_alt.url)
                                    sample_bytes = await r_alt.content.read(512)
                        except Exception:
                            pass
                    if not resp_headers or status >= 400:
                        return None

                ct = (resp_headers.get("Content-Type") or "").split(";")[0].strip().lower()
                cd = resp_headers.get("Content-Disposition") or ""
                is_attachment = "attachment" in cd.lower()
                filename = extract_filename_from_headers(final_url, resp_headers)

                filesize = None
                cr = resp_headers.get("Content-Range")
                if cr and "/" in cr:
                    total_part = cr.split("/")[-1].strip()
                    if total_part.isdigit():
                        filesize = int(total_part)
                if filesize is None:
                    cl = resp_headers.get("Content-Length")
                    if cl and cl.isdigit():
                        filesize = int(cl)

                accept_ranges = (resp_headers.get("Accept-Ranges") or "").lower()
                supports_resume = (
                    status == 206 or "bytes" in accept_ranges or cr is not None
                )

                ext = Path(urlparse(final_url).path).suffix.lower()
                detected = classify_stream_bytes(final_url, ct, sample_bytes) if sample_bytes else ""
                is_manifest = (
                    detected in ("hls", "dash")
                    or ext in {".m3u8", ".mpd"}
                    or "mpegurl" in ct
                    or "dash+xml" in ct
                )
                is_html_body = detected == "html"
                is_direct = (
                    not is_manifest
                    and not is_html_body
                    and (
                        is_attachment
                        or (bool(ct) and not is_html_content_type(ct) and ct != "text/plain")
                        or (ext in MEDIA_EXTENSIONS and is_html_content_type(ct) is False)
                    )
                )

                return {
                    "reachable": True,
                    "is_direct": is_direct,
                    "is_manifest": is_manifest,
                    "final_url": final_url,
                    "content_type": ct or None,
                    "filename": filename,
                    "filesize": filesize,
                    "supports_resume": supports_resume,
                }
        except Exception:
            return None

    def _probe_ytdlp_sync(self, url: str) -> Optional[ProbeResult]:
        class _SilentLogger:
            def debug(self, msg: str) -> None:
                pass
            def warning(self, msg: str) -> None:
                pass
            def error(self, msg: str) -> None:
                pass

        ydl_opts = {
            "quiet": True,
            "no_warnings": True,
            "logger": _SilentLogger(),
            "cachedir": False,
            "noplaylist": False,
            "extract_flat": "in_playlist",
            "skip_download": True,
            "playlistend": 80,
            "socket_timeout": 15,
            **({"js_runtimes": {"node": {}}} if shutil.which("node") else {}),
        }
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            info = ydl.extract_info(url, download=False)
        if not info:
            return None

        is_playlist = info.get("_type") == "playlist"
        playlist_entries: list[PlaylistEntry] = []
        playlist_title = info.get("title") if is_playlist else None
        playlist_count = None

        if is_playlist:
            raw_entries = [e for e in (info.get("entries") or []) if e]
            playlist_count = len(raw_entries) or info.get("playlist_count")
            for idx, entry in enumerate(raw_entries[:80]):
                e_url = entry.get("url") or entry.get("webpage_url") or ""
                if e_url and not e_url.startswith("http"):
                    e_id = entry.get("id") or e_url
                    if "youtube" in (info.get("extractor_key") or "").lower():
                        e_url = f"https://www.youtube.com/watch?v={e_id}"
                if not e_url:
                    continue
                thumbs = entry.get("thumbnails") or []
                thumb = entry.get("thumbnail") or (thumbs[-1].get("url") if thumbs else None)
                playlist_entries.append(
                    PlaylistEntry(
                        id=str(entry.get("id") or idx),
                        title=entry.get("title") or f"Track {idx + 1}",
                        url=e_url,
                        duration=_safe_float(entry.get("duration")),
                        thumbnail=thumb,
                        uploader=entry.get("uploader") or entry.get("channel"),
                    )
                )

            # Probe the first playlist item for available video qualities
            if playlist_entries:
                try:
                    with yt_dlp.YoutubeDL(
                        {
                            "quiet": True,
                            "no_warnings": True,
                            "cachedir": False,
                            "noplaylist": True,
                            "skip_download": True,
                            "socket_timeout": 15,
                        }
                    ) as ydl:
                        first_info = ydl.extract_info(playlist_entries[0].url, download=False)
                    if first_info:
                        info = first_info
                except Exception:
                    pass

        raw_formats = info.get("formats") or []
        formats: list[FormatOption] = []

        best_audio_size = 0
        for f in raw_formats:
            if f.get("vcodec") == "none" and f.get("acodec") not in (None, "none"):
                sz = f.get("filesize") or f.get("filesize_approx") or 0
                if sz > best_audio_size:
                    best_audio_size = int(sz)

        by_height: dict[int, dict[str, Any]] = {}
        for f in raw_formats:
            vcodec = f.get("vcodec")
            if not vcodec or vcodec == "none":
                continue
            h = f.get("height")
            if not h:
                continue
            sz = f.get("filesize") or f.get("filesize_approx") or 0
            fps = f.get("fps") or 0
            has_audio = f.get("acodec") not in (None, "none")
            score = (1 if f.get("ext") == "mp4" else 0, fps, sz)
            existing = by_height.get(h)
            if not existing or score > existing["_score"]:
                est_size = int(sz) if sz else None
                if est_size and not has_audio and best_audio_size:
                    est_size += best_audio_size
                by_height[h] = {
                    "_score": score,
                    "height": h,
                    "ext": f.get("ext") or "mp4",
                    "fps": fps,
                    "filesize": est_size,
                    "vcodec": vcodec,
                    "acodec": f.get("acodec"),
                }

        top_height = max(by_height.keys()) if by_height else None
        top_size = by_height[top_height]["filesize"] if top_height else None
        formats.append(
            FormatOption(
                format_id="bestvideo+bestaudio/best",
                label=f"Best Quality ({top_height}p)" if top_height else "Best Available",
                ext="mp4",
                resolution=f"{top_height}p" if top_height else "Auto",
                height=top_height,
                filesize=top_size,
            )
        )

        quality_tags = {
            2160: "4K UHD",
            1440: "2K QHD",
            1080: "Full HD",
            720: "HD",
            480: "SD",
            360: "Compact",
        }
        for h in sorted(by_height.keys(), reverse=True):
            item = by_height[h]
            tag = quality_tags.get(h, "")
            fps_note = f" {int(item['fps'])}fps" if item["fps"] and item["fps"] > 30 else ""
            label = f"{h}p{fps_note}" + (f" · {tag}" if tag else "")
            formats.append(
                FormatOption(
                    format_id=f"bestvideo[height<={h}]+bestaudio/best[height<={h}]/best",
                    label=label,
                    ext="mp4",
                    resolution=f"{h}p",
                    height=h,
                    filesize=item["filesize"],
                    fps=item["fps"] or None,
                    vcodec=item["vcodec"],
                    acodec=item["acodec"],
                )
            )

        title = playlist_title if (is_playlist and playlist_title) else (info.get("title") or "Untitled Media")
        extractor = info.get("extractor_key") or info.get("extractor") or "Media"
        filename = sanitize_filename(f"{title}.mp4")

        return ProbeResult(
            url=info.get("webpage_url") or url,
            kind="media",
            title=title,
            filename=filename,
            extractor=extractor,
            thumbnail=info.get("thumbnail"),
            duration=_safe_float(info.get("duration")),
            uploader=info.get("uploader") or info.get("channel"),
            filesize=top_size,
            supports_resume=True,
            formats=formats,
            can_extract_mp3=True,
            is_playlist=is_playlist,
            playlist_count=playlist_count,
            playlist_title=playlist_title,
            playlist_entries=playlist_entries,
        )

    # ------------------------------------------------------------------
    # Job Lifecycle & Bulk Controls
    # ------------------------------------------------------------------
    def list_jobs(self) -> list[DownloadJob]:
        return sorted(self.jobs.values(), key=lambda j: j.created_at, reverse=True)

    async def create_download(self, req: CreateDownloadRequest) -> DownloadJob:
        url = normalize_url(req.url)
        source_url = req.source_url or url
        request_headers = dict(req.request_headers or {})
        job_id = uuid.uuid4().hex[:10]
        needs_probe = not req.kind or not req.title
        kind = req.kind or ("direct" if req.mode == "direct" else "media")
        title = req.title or Path(urlparse(url).path).name or urlparse(url).hostname or "Connecting..."
        filename = req.filename or ""
        extractor = req.extractor or urlparse(url).hostname or "Link"
        supports_resume = True if req.supports_resume is None else req.supports_resume
        total_bytes = req.total_bytes

        mode = req.mode
        if kind == "direct" and mode == "video":
            mode = "direct"

        if not filename:
            filename = sanitize_filename(title)
        if mode == "audio_mp3":
            filename = sanitize_filename(f"{Path(filename).stem}.mp3")
        elif kind == "media" and not Path(filename).suffix:
            filename = sanitize_filename(f"{filename}.mp4")

        base_dir = req.save_dir or self.settings.save_dir
        save_dir = self._resolve_save_dir(base_dir, mode, filename)
        Path(save_dir).mkdir(parents=True, exist_ok=True)

        threads = (
            req.turbo_threads
            if req.turbo_threads is not None
            else (self.settings.turbo_threads if kind == "direct" else 1)
        )
        threads = max(1, min(16, int(threads)))

        job = DownloadJob(
            id=job_id,
            url=url,
            source_url=source_url,
            request_headers=request_headers,
            kind=kind,
            mode=mode,
            title=title or filename,
            filename=filename,
            save_dir=save_dir,
            thumbnail=req.thumbnail,
            extractor=extractor,
            format_id=req.format_id or "bestvideo+bestaudio/best",
            quality_label=req.quality_label
            or ("MP3 Audio" if mode == "audio_mp3" else ("Direct File" if mode == "direct" else "Best Quality")),
            mp3_bitrate=req.mp3_bitrate or self.settings.default_mp3_bitrate,
            trim_start=(req.trim_start or "").strip() or None,
            trim_end=(req.trim_end or "").strip() or None,
            download_subtitles=bool(req.download_subtitles),
            save_thumbnail=bool(req.save_thumbnail),
            turbo_threads=threads if kind == "direct" else 1,
            status="probing" if needs_probe else "downloading",
            status_detail="Connecting..." if needs_probe else "Starting download...",
            total_bytes=total_bytes,
            supports_resume=supports_resume,
            fallback_urls=list(req.fallback_urls or []),
            stream_meta=dict(req.stream_meta or {}),
        )
        self.jobs[job.id] = job
        self._save_state()
        await self.broadcast_job(job, force=True)
        self._spawn_job_task(job.id, needs_probe=needs_probe, custom_save_dir=req.save_dir)
        return job

    def _spawn_job_task(
        self,
        job_id: str,
        needs_probe: bool = False,
        custom_save_dir: Optional[str] = None,
    ) -> None:
        self.pause_flags[job_id] = False
        self.cancel_flags[job_id] = False
        task = asyncio.create_task(
            self._execute_job(job_id, needs_probe=needs_probe, custom_save_dir=custom_save_dir)
        )
        self.active_tasks[job_id] = task

    async def pause_job(self, job_id: str) -> DownloadJob:
        job = self.jobs.get(job_id)
        if not job:
            raise KeyError("Download not found")
        if job.status in ("completed", "cancelled", "paused"):
            return job

        self.pause_flags[job_id] = True
        proc = self.active_procs.get(job_id)
        if proc and proc.pid:
            kill_process_tree(proc.pid)

        task = self.active_tasks.get(job_id)
        if task and not task.done():
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)

        # Sync downloaded_bytes from partial file(s) if available
        if job.temp_path and Path(job.temp_path).exists():
            job.downloaded_bytes = Path(job.temp_path).stat().st_size
        else:
            seg_bytes = self._sum_segment_bytes(job)
            if seg_bytes > 0:
                job.downloaded_bytes = seg_bytes

        job.status = "paused"
        job.speed_bps = 0.0
        job.eta_seconds = None
        job.status_detail = "Paused"
        self._save_state()
        await self.broadcast_job(job, force=True)
        return job

    async def resume_job(self, job_id: str) -> DownloadJob:
        job = self.jobs.get(job_id)
        if not job:
            raise KeyError("Download not found")
        if job.status in ("downloading", "queued", "converting", "completed"):
            return job

        old_task = self.active_tasks.get(job_id)
        if old_task and not old_task.done():
            await asyncio.gather(old_task, return_exceptions=True)

        job.status = "queued"
        job.error = None
        job.speed_bps = 0.0
        job.status_detail = "Resuming..."
        self._save_state()
        await self.broadcast_job(job, force=True)
        self._spawn_job_task(job.id)
        return job

    async def cancel_job(self, job_id: str) -> DownloadJob:
        job = self.jobs.get(job_id)
        if not job:
            raise KeyError("Download not found")

        self.cancel_flags[job_id] = True
        proc = self.active_procs.get(job_id)
        if proc and proc.pid:
            kill_process_tree(proc.pid)

        task = self.active_tasks.get(job_id)
        if task and not task.done():
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)

        self._cleanup_temp_files(job)
        job.status = "cancelled"
        job.speed_bps = 0.0
        job.eta_seconds = None
        job.status_detail = "Cancelled"
        self._save_state()
        await self.broadcast_job(job, force=True)
        return job

    async def pause_all(self) -> int:
        count = 0
        for job in self.list_jobs():
            if job.status in ("downloading", "queued", "probing"):
                await self.pause_job(job.id)
                count += 1
        return count

    async def resume_all(self) -> int:
        count = 0
        for job in self.list_jobs():
            if job.status == "paused":
                await self.resume_job(job.id)
                count += 1
        return count

    async def retry_all(self) -> int:
        count = 0
        for job in self.list_jobs():
            if job.status in ("error", "cancelled"):
                await self.resume_job(job.id)
                count += 1
        return count

    async def delete_job(self, job_id: str, delete_file: bool = False) -> None:
        job = self.jobs.get(job_id)
        if not job:
            raise KeyError("Download not found")
        if job.status in ("downloading", "queued", "probing", "converting"):
            await self.cancel_job(job_id)
        else:
            self._cleanup_temp_files(job)

        if delete_file and job.filepath and Path(job.filepath).exists():
            try:
                Path(job.filepath).unlink()
            except Exception:
                pass

        self.jobs.pop(job_id, None)
        self._save_state()
        await self.broadcast_remove(job_id)

    def _sum_segment_bytes(self, job: DownloadJob) -> int:
        total = 0
        save_dir = Path(job.save_dir)
        if save_dir.exists():
            for seg in save_dir.glob(f".anylink_{job.id}_seg_*.part"):
                try:
                    total += seg.stat().st_size
                except Exception:
                    pass
        return total

    def _cleanup_temp_files(self, job: DownloadJob) -> None:
        if job.temp_path:
            p = Path(job.temp_path)
            if p.exists():
                try:
                    p.unlink()
                except Exception:
                    pass
        try:
            save_dir = Path(job.save_dir)
            if save_dir.exists():
                for seg in save_dir.glob(f".anylink_{job.id}_*"):
                    try:
                        seg.unlink()
                    except Exception:
                        pass
                tag = f"[{job.id}]"
                for candidate in save_dir.iterdir():
                    if tag in candidate.name and (
                        candidate.name.endswith((".part", ".ytdl", ".temp"))
                        or ".part-" in candidate.name
                    ):
                        try:
                            candidate.unlink()
                        except Exception:
                            pass
        except Exception:
            pass

    # ------------------------------------------------------------------
    # Worker Execution
    # ------------------------------------------------------------------
    async def _execute_job(
        self,
        job_id: str,
        needs_probe: bool = False,
        custom_save_dir: Optional[str] = None,
    ) -> None:
        job = self.jobs.get(job_id)
        if not job:
            return
        try:
            async with self._semaphore:
                while True:
                    if self.cancel_flags.get(job_id) or self.pause_flags.get(job_id):
                        return
                    try:
                        if needs_probe:
                            job.status = "probing"
                            job.status_detail = "Resolving stream..."
                            await self.broadcast_job(job, force=True)
                            probe = await self.probe_url(job.url)
                            job.kind = probe.kind
                            if job.kind == "direct" and job.mode == "video":
                                job.mode = "direct"
                            job.url = probe.url
                            job.source_url = probe.source_url or job.source_url
                            if probe.request_headers and not job.request_headers:
                                job.request_headers = dict(probe.request_headers)
                            job.title = probe.title or job.title
                            if job.mode == "audio_mp3":
                                job.filename = sanitize_filename(
                                    f"{Path(probe.filename or probe.title).stem}.mp3"
                                )
                            else:
                                job.filename = probe.filename or sanitize_filename(
                                    f"{job.title}{'.mp4' if job.kind == 'media' else ''}"
                                )
                            job.extractor = probe.extractor or job.extractor
                            job.thumbnail = job.thumbnail or probe.thumbnail
                            job.supports_resume = probe.supports_resume
                            job.total_bytes = job.total_bytes or probe.filesize
                            if probe.stream_meta:
                                job.stream_meta = dict(probe.stream_meta)
                            if job.kind == "direct":
                                max_t = probe.max_threads or optimal_turbo_threads(
                                    job.url, job.total_bytes, self.settings.turbo_threads
                                )
                                job.turbo_threads = max(
                                    1, min(16, max_t, self.settings.turbo_threads)
                                )
                            base_dir = custom_save_dir or self.settings.save_dir
                            job.save_dir = self._resolve_save_dir(base_dir, job.mode, job.filename)
                            self._save_state()
                            await self.broadcast_job(job, force=True)

                            # Queue remaining items for multi-file shares (skip redundant mirrors on cloud server pickers!)
                            is_mirror_picker = (probe.extractor or "").lower() in _MIRROR_PICKER_HOSTS
                            if (
                                probe.is_playlist
                                and probe.kind == "direct"
                                and len(probe.playlist_entries) > 1
                                and not is_mirror_picker
                            ):
                                for extra in probe.playlist_entries[1:]:
                                    await self.create_download(
                                        CreateDownloadRequest(
                                            url=extra.url,
                                            source_url=probe.source_url,
                                            request_headers=extra.request_headers or probe.request_headers,
                                            mode="audio_mp3" if job.mode == "audio_mp3" else ("direct" if extra.is_direct else "video"),
                                            kind="direct" if extra.is_direct else "media",
                                            title=Path(extra.title).stem or extra.title,
                                            filename=extra.title,
                                            thumbnail=extra.thumbnail,
                                            total_bytes=extra.filesize,
                                            extractor=probe.extractor if extra.is_direct else "auto",
                                            save_dir=custom_save_dir,
                                            stream_meta=extra.stream_meta or {},
                                        )
                                    )

                        if (job.stream_meta or {}).get("engine") == "terabox_hls_chunks":
                            await self._run_terabox_hls_chunks_download(job)
                        elif job.kind == "direct":
                            use_turbo = (
                                job.turbo_threads > 1
                                and job.supports_resume
                                and job.total_bytes is not None
                                and job.total_bytes >= 512 * 1024
                            )
                            if use_turbo:
                                cur_t = optimal_turbo_threads(job.url, job.total_bytes, job.turbo_threads)
                                job.turbo_threads = cur_t
                                while cur_t >= 2:
                                    try:
                                        await self._run_turbo_direct_download(job)
                                        break
                                    except Exception as tb_exc:
                                        if self.pause_flags.get(job_id) or self.cancel_flags.get(job_id):
                                            return
                                        tb_msg = str(tb_exc).lower()
                                        if any(
                                            k in tb_msg
                                            for k in ("multi-range", "http 403", "http 416", "http 429", "http 503")
                                        ):
                                            self._cleanup_temp_files(job)
                                            job.temp_path = None
                                            job.downloaded_bytes = 0
                                            job.segment_progress = []
                                            next_t = 1 if ("multi-range" in tb_msg or "http 416" in tb_msg) else step_down_turbo_threads(cur_t)
                                            if next_t <= 1 or next_t == cur_t:
                                                await self._run_direct_download(job, allow_turbo_upgrade=False)
                                                break
                                            cur_t = next_t
                                            job.turbo_threads = cur_t
                                            job.status_detail = f"Throttled — adjusting to {cur_t}x streams..."
                                            await self.broadcast_job(job, force=True)
                                            continue
                                        raise
                                else:
                                    await self._run_direct_download(job, allow_turbo_upgrade=False)
                            else:
                                await self._run_direct_download(job)
                        else:
                            await self._run_ytdlp_or_ffmpeg_fallback(job)
                        break
                    except asyncio.CancelledError:
                        raise
                    except Exception:
                        if self.pause_flags.get(job_id) or self.cancel_flags.get(job_id):
                            return
                        if job.fallback_urls:
                            next_fallback = job.fallback_urls.pop(0)
                            self._cleanup_temp_files(job)
                            job.temp_path = None
                            job.downloaded_bytes = 0
                            job.total_bytes = None
                            job.progress = 0.0
                            job.segment_progress = []
                            job.request_headers = {}
                            job.url = next_fallback
                            needs_probe = True
                            job.status = "probing"
                            job.status_detail = "Primary failed — trying alternate stream..."
                            self._save_state()
                            await self.broadcast_job(job, force=True)
                            continue
                        raise
        except asyncio.CancelledError:
            pass
        except Exception as exc:
            if not self.pause_flags.get(job_id) and not self.cancel_flags.get(job_id):
                job.status = "error"
                job.speed_bps = 0.0
                job.eta_seconds = None
                job.error = str(exc)
                job.status_detail = "Failed"
                self._save_state()
                await self.broadcast_job(job, force=True)
        finally:
            self.active_tasks.pop(job_id, None)
            self.active_procs.pop(job_id, None)

    async def _wait_for_network_recovery(
        self,
        job: DownloadJob,
        probe_url: str,
        max_wait_s: float = 90.0,
    ) -> bool:
        """Wait for network/interface recovery with fresh DNS while keeping pause/cancel responsive."""
        job.speed_bps = 0.0
        job.eta_seconds = None
        pct_txt = f"{job.progress:.1f}%" if job.total_bytes else f"{job.downloaded_bytes // 1024} KB"
        job.status_detail = f"Network changed — waiting to resume from {pct_txt}..."
        self._save_state()
        await self.broadcast_job(job, force=True)

        deadline = time.monotonic() + max_wait_s
        step_idx = 0
        req_headers = {"User-Agent": USER_AGENT, **(job.request_headers or {}), "Range": "bytes=0-0"}
        while time.monotonic() < deadline:
            if self.cancel_flags.get(job.id) or self.pause_flags.get(job.id):
                return False
            connector = aiohttp.TCPConnector(limit=4, use_dns_cache=False)
            try:
                async with aiohttp.ClientSession(
                    timeout=aiohttp.ClientTimeout(total=6, connect=4),
                    connector=connector,
                ) as s:
                    async with s.get(probe_url, headers=req_headers, allow_redirects=True) as r:
                        if r.status < 500:
                            job.status_detail = f"Network restored — resuming from {pct_txt}..."
                            await self.broadcast_job(job, force=True)
                            return True
            except Exception:
                pass

            wait_delay = 1.0 if step_idx < 3 else (2.5 if step_idx < 8 else 4.0)
            step_idx += 1
            slept = 0.0
            while slept < wait_delay:
                if self.cancel_flags.get(job.id) or self.pause_flags.get(job.id):
                    return False
                await asyncio.sleep(0.5)
                slept += 0.5
        return False

    async def _try_refresh_source_url_for_resume(self, job: DownloadJob) -> bool:
        """Re-resolve source_url after an IP/network swap if signed CDN link became 401/403/410."""
        src = job.source_url
        if not src or src == job.url:
            return False
        try:
            job.status_detail = "Link IP expired — refreshing token to resume..."
            await self.broadcast_job(job, force=True)
            host_res = await resolve_known_file_host(
                src, terabox_ndus=self.session_terabox_ndus or None
            )
            if host_res and host_res.get("files"):
                first = host_res["files"][0]
                if first.get("url"):
                    job.url = first["url"]
                    if first.get("request_headers"):
                        job.request_headers = dict(first["request_headers"])
                    return True
            resolved = await resolve_html_download(src)
            if resolved and resolved.get("final_url"):
                job.url = resolved["final_url"]
                if resolved.get("request_headers"):
                    job.request_headers = dict(resolved["request_headers"])
                return True
        except Exception:
            pass
        return False

    async def _run_turbo_direct_download(self, job: DownloadJob) -> None:
        save_dir = Path(job.save_dir)
        save_dir.mkdir(parents=True, exist_ok=True)
        assert job.total_bytes is not None
        total_bytes = job.total_bytes
        num_threads = max(2, min(16, job.turbo_threads))

        meta_path = save_dir / f".anylink_{job.id}_meta.json"
        if meta_path.exists():
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
            segments = meta["segments"]
            num_threads = len(segments)
        else:
            chunk_size = total_bytes // num_threads
            segments = []
            for i in range(num_threads):
                start = i * chunk_size
                end = (total_bytes - 1) if i == num_threads - 1 else ((i + 1) * chunk_size - 1)
                segments.append({"index": i, "start": start, "end": end})
            meta_path.write_text(json.dumps({"segments": segments}), encoding="utf-8")

        seg_paths = [save_dir / f".anylink_{job.id}_seg_{s['index']}.part" for s in segments]
        seg_downloaded = [p.stat().st_size if p.exists() else 0 for p in seg_paths]
        seg_totals = [s["end"] - s["start"] + 1 for s in segments]

        job.segment_progress = [
            min(100.0, (seg_downloaded[i] / max(1, seg_totals[i])) * 100.0)
            for i in range(num_threads)
        ]
        job.downloaded_bytes = sum(seg_downloaded)
        job.status = "downloading"
        job.status_detail = f"Turbo {num_threads}x streams..."
        await self.broadcast_job(job, force=True)

        limiter = AsyncRateLimiter(lambda: self.settings.speed_limit_kbps * 1024.0)
        speed_window: deque[tuple[float, int]] = deque()
        state_lock = asyncio.Lock()
        timeout = aiohttp.ClientTimeout(total=None, sock_connect=20, sock_read=45)
        refreshed_source = False

        for net_try in range(6):
            seg_downloaded = [p.stat().st_size if p.exists() else 0 for p in seg_paths]
            if all(seg_downloaded[i] >= seg_totals[i] for i in range(num_threads)):
                break

            connector = aiohttp.TCPConnector(limit=64, limit_per_host=32, use_dns_cache=False)
            try:
                async with aiohttp.ClientSession(timeout=timeout, connector=connector) as session:
                    async def fetch_segment(seg: dict[str, int]) -> None:
                        idx = seg["index"]
                        p = seg_paths[idx]
                        already = seg_downloaded[idx]
                        seg_total = seg_totals[idx]
                        if already >= seg_total:
                            return

                        req_start = seg["start"] + already
                        headers = with_origin_if_needed(
                            {**(job.request_headers or {}), "Range": f"bytes={req_start}-{seg['end']}"}
                        )
                        async with session.get(job.url, headers=headers, allow_redirects=True) as resp:
                            if resp.status not in (200, 206):
                                raise RuntimeError(f"Turbo segment {idx} returned HTTP {resp.status}")
                            if resp.status == 200:
                                raise RuntimeError("Server refused multi-range segment")

                            with open(p, "ab", buffering=1024 * 1024) as fp:
                                async for chunk in resp.content.iter_chunked(524288):
                                    if self.cancel_flags.get(job.id) or self.pause_flags.get(job.id):
                                        return
                                    await limiter.throttle(len(chunk))
                                    remaining_seg = seg_total - seg_downloaded[idx]
                                    if remaining_seg <= 0:
                                        break
                                    write_bytes = chunk[:remaining_seg]
                                    fp.write(write_bytes)
                                    clen = len(write_bytes)

                                    async with state_lock:
                                        seg_downloaded[idx] += clen
                                        job.segment_progress[idx] = min(
                                            100.0, (seg_downloaded[idx] / max(1, seg_total)) * 100.0
                                        )
                                        job.downloaded_bytes = sum(seg_downloaded)
                                        now = time.monotonic()
                                        speed_window.append((now, clen))
                                        while speed_window and now - speed_window[0][0] > 2.0:
                                            speed_window.popleft()
                                        span = max(0.15, now - speed_window[0][0]) if speed_window else 1.0
                                        job.speed_bps = sum(b for _, b in speed_window) / span
                                        job.progress = min(99.5, (job.downloaded_bytes / total_bytes) * 100.0)
                                        rem = max(0, total_bytes - job.downloaded_bytes)
                                        job.eta_seconds = (
                                            rem / job.speed_bps if job.speed_bps > 10 else None
                                        )
                                        await self.broadcast_job(job)

                    await asyncio.gather(*(fetch_segment(s) for s in segments))
                break
            except Exception as exc:
                if self.pause_flags.get(job.id) or self.cancel_flags.get(job.id):
                    return
                seg_downloaded = [p.stat().st_size if p.exists() else 0 for p in seg_paths]
                job.downloaded_bytes = sum(seg_downloaded)
                err_l = str(exc).lower()
                if (
                    not refreshed_source
                    and any(k in err_l for k in ("http 401", "http 403", "http 410"))
                    and await self._try_refresh_source_url_for_resume(job)
                ):
                    refreshed_source = True
                    continue
                if net_try < 5 and _is_transient_network_error(exc):
                    if await self._wait_for_network_recovery(job, job.url):
                        job.status = "downloading"
                        job.status_detail = f"Resuming turbo {num_threads}x streams..."
                        await self.broadcast_job(job, force=True)
                        continue
                raise

        if self.pause_flags.get(job.id) or self.cancel_flags.get(job.id):
            return

        # Merge segments into single temp file
        job.status = "converting"
        job.speed_bps = 0.0
        job.eta_seconds = None
        job.progress = 99.6
        job.status_detail = f"Merging {num_threads} turbo segments..."
        await self.broadcast_job(job, force=True)

        merged_temp = save_dir / f".anylink_{job.id}_{sanitize_filename(job.filename)}.part"
        with open(merged_temp, "wb") as out_fp:
            for p in seg_paths:
                with open(p, "rb") as in_fp:
                    shutil.copyfileobj(in_fp, out_fp, length=1024 * 1024)
                try:
                    p.unlink()
                except Exception:
                    pass
        try:
            meta_path.unlink()
        except Exception:
            pass

        job.temp_path = str(merged_temp)
        await self._finalize_direct_file(job, merged_temp, save_dir)

    async def _run_direct_download(
        self, job: DownloadJob, allow_turbo_upgrade: bool = True
    ) -> None:
        save_dir = Path(job.save_dir)
        save_dir.mkdir(parents=True, exist_ok=True)

        if not job.temp_path:
            base_name = sanitize_filename(job.filename or "download")
            job.temp_path = str(save_dir / f".anylink_{job.id}_{base_name}.part")

        temp_path = Path(job.temp_path)
        existing_bytes = temp_path.stat().st_size if temp_path.exists() else 0
        job.downloaded_bytes = existing_bytes
        target_turbo = max(1, min(16, job.turbo_threads or self.settings.turbo_threads))
        job.turbo_threads = 1
        job.segment_progress = []
        job.status = "downloading"
        job.status_detail = "Connecting..."
        await self.broadcast_job(job, force=True)

        req_headers = {"User-Agent": USER_AGENT, **(job.request_headers or {})}
        if existing_bytes > 0:
            req_headers["Range"] = f"bytes={existing_bytes}-"

        limiter = AsyncRateLimiter(lambda: self.settings.speed_limit_kbps * 1024.0)
        timeout = aiohttp.ClientTimeout(total=None, sock_connect=20, sock_read=45)
        re_resolved = False
        refreshed_source = False
        tried_alt_ua = False

        for _attempt in range(8):
            existing_bytes = temp_path.stat().st_size if temp_path.exists() else 0
            job.downloaded_bytes = existing_bytes
            req_headers = {"User-Agent": USER_AGENT, **(job.request_headers or {})}
            if tried_alt_ua:
                req_headers["User-Agent"] = "Mozilla/5.0 (compatible; AnyLink/2.0; +https://anylink.local)"
            if existing_bytes > 0:
                req_headers["Range"] = f"bytes={existing_bytes}-"

            redirect_to_media = False
            redirect_from_html = False
            try_curl_fallback = False
            upgrade_to_turbo = False
            connector = aiohttp.TCPConnector(limit=64, limit_per_host=32, use_dns_cache=False)
            try:
                async with aiohttp.ClientSession(timeout=timeout, connector=connector) as session:
                    async with session.get(
                        job.url, headers=req_headers, allow_redirects=True
                    ) as resp:
                        resp_ct = (resp.headers.get("Content-Type") or "").split(";")[0].strip().lower()
                        if "mpegurl" in resp_ct or "dash+xml" in resp_ct:
                            redirect_to_media = True
                        elif (
                            not re_resolved
                            and resp.status == 200
                            and is_html_content_type(resp_ct)
                        ):
                            resolved = await resolve_html_download(
                                job.url, referer=(job.request_headers or {}).get("Referer")
                            )
                            if not resolved:
                                resolved = await resolve_complex_video_url(
                                    job.url, referer=(job.request_headers or {}).get("Referer")
                                )
                            if resolved and resolved.get("final_url"):
                                job.url = resolved["final_url"]
                                job.request_headers = resolved.get("request_headers") or {}
                                if resolved.get("filename") and _is_generic_name(job.filename):
                                    job.filename = resolved["filename"]
                                if resolved.get("title") and _is_generic_name(job.title):
                                    job.title = resolved["title"]
                                if resolved.get("stream_kind") == "media":
                                    redirect_to_media = True
                                elif resolved["final_url"] != str(resp.url):
                                    re_resolved = True
                                    if resolved.get("filesize"):
                                        job.total_bytes = resolved["filesize"]
                                    continue

                        if redirect_to_media:
                            pass
                        elif resp.status == 416 and job.total_bytes and existing_bytes >= job.total_bytes:
                            pass
                        elif (
                            existing_bytes > 0
                            and not refreshed_source
                            and resp.status in (401, 403, 410)
                            and await self._try_refresh_source_url_for_resume(job)
                        ):
                            refreshed_source = True
                            continue
                        elif resp.status in (403, 429) and not tried_alt_ua:
                            tried_alt_ua = True
                            await asyncio.sleep(0.5)
                            continue
                        elif resp.status in (403, 503) and HAS_CURL_CFFI and CurlAsyncSession is not None:
                            try_curl_fallback = True
                        elif resp.status >= 400:
                            raise RuntimeError(f"Server returned HTTP {resp.status}")
                        else:
                            if resp.status == 206:
                                file_mode = "ab"
                                job.supports_resume = True
                                cr = resp.headers.get("Content-Range") or ""
                                if "/" in cr:
                                    tot = cr.split("/")[-1].strip()
                                    if tot.isdigit():
                                        job.total_bytes = int(tot)
                            else:
                                file_mode = "wb"
                                if existing_bytes > 0:
                                    existing_bytes = 0
                                    job.downloaded_bytes = 0
                                accept_ranges = (resp.headers.get("Accept-Ranges") or "").lower()
                                job.supports_resume = "bytes" in accept_ranges
                                cl = resp.headers.get("Content-Length")
                                if cl and cl.isdigit():
                                    job.total_bytes = int(cl)

                            # Preserve website's real filename if current job name is generic/numeric
                            hdr_name = extract_filename_from_headers(str(resp.url), resp.headers)
                            if _is_generic_name(job.filename) and not _is_generic_name(hdr_name):
                                job.filename = hdr_name
                                if _is_generic_name(job.title):
                                    job.title = Path(hdr_name).stem
                                job.save_dir = self._resolve_save_dir(
                                    self.settings.save_dir, job.mode, job.filename
                                )

                            if (
                                allow_turbo_upgrade
                                and existing_bytes == 0
                                and target_turbo > 1
                                and job.supports_resume
                                and job.total_bytes is not None
                                and job.total_bytes >= 512 * 1024
                                and not is_html_content_type(resp_ct)
                            ):
                                upgrade_to_turbo = True
                            else:
                                job.status_detail = "Downloading..."
                                speed_window: deque[tuple[float, int]] = deque()
                                first_chunk_checked = False

                                with open(temp_path, file_mode, buffering=1024 * 1024) as fp:
                                    async for chunk in resp.content.iter_chunked(524288):
                                        if self.cancel_flags.get(job.id):
                                            return
                                        if self.pause_flags.get(job.id):
                                            job.status = "paused"
                                            job.speed_bps = 0.0
                                            job.eta_seconds = None
                                            job.status_detail = "Paused"
                                            self._save_state()
                                            await self.broadcast_job(job, force=True)
                                            return

                                        if not first_chunk_checked:
                                            first_chunk_checked = True
                                            if existing_bytes == 0 and file_mode == "wb":
                                                head_l = chunk[:1024].lstrip().lower()
                                                if (
                                                    head_l.startswith((b"#extm3u", b"<mpd"))
                                                    or (head_l.startswith(b"<?xml") and b"<mpd" in head_l)
                                                ):
                                                    redirect_to_media = True
                                                    break
                                                cur_ext = Path(job.filename or "").suffix.lower()
                                                if (
                                                    cur_ext not in {".html", ".htm"}
                                                    and head_l.startswith((b"<!doctype", b"<html", b"<head"))
                                                ):
                                                    redirect_from_html = True
                                                    break

                                        await limiter.throttle(len(chunk))
                                        fp.write(chunk)
                                        chunk_len = len(chunk)
                                        existing_bytes += chunk_len
                                        job.downloaded_bytes = existing_bytes

                                        now = time.monotonic()
                                        speed_window.append((now, chunk_len))
                                        while speed_window and now - speed_window[0][0] > 2.0:
                                            speed_window.popleft()

                                        window_span = (
                                            max(0.15, now - speed_window[0][0])
                                            if speed_window
                                            else 1.0
                                        )
                                        total_recent = sum(b for _, b in speed_window)
                                        job.speed_bps = total_recent / window_span

                                        if job.total_bytes and job.total_bytes > 0:
                                            job.progress = min(
                                                99.9, (job.downloaded_bytes / job.total_bytes) * 100.0
                                            )
                                            remaining = max(0, job.total_bytes - job.downloaded_bytes)
                                            job.eta_seconds = (
                                                remaining / job.speed_bps
                                                if job.speed_bps > 10
                                                else None
                                            )
                                        else:
                                            job.progress = 0.0
                                            job.eta_seconds = None

                                        await self.broadcast_job(job)
            except Exception as net_exc:
                if self.pause_flags.get(job.id) or self.cancel_flags.get(job.id):
                    return
                if _attempt < 7 and _is_transient_network_error(net_exc):
                    if await self._wait_for_network_recovery(job, job.url):
                        job.status = "downloading"
                        job.status_detail = "Resuming download..."
                        await self.broadcast_job(job, force=True)
                        continue
                raise

            if upgrade_to_turbo:
                try:
                    temp_path.unlink(missing_ok=True)
                except Exception:
                    pass
                job.temp_path = None
                job.turbo_threads = target_turbo
                try:
                    await self._run_turbo_direct_download(job)
                    return
                except Exception as tb_exc:
                    if self.pause_flags.get(job.id) or self.cancel_flags.get(job.id):
                        return
                    tb_msg = str(tb_exc).lower()
                    if any(k in tb_msg for k in ("multi-range", "http 403", "http 416", "http 429", "http 503")):
                        self._cleanup_temp_files(job)
                        job.temp_path = None
                        job.downloaded_bytes = 0
                        job.segment_progress = []
                        await self._run_direct_download(job, allow_turbo_upgrade=False)
                        return
                    raise

            if try_curl_fallback:
                await self._run_curl_direct_download(job, temp_path, save_dir, limiter)
                return

            if redirect_to_media:
                try:
                    temp_path.unlink(missing_ok=True)
                except Exception:
                    pass
                job.kind = "media"
                if job.mode not in ("audio_mp3", "video"):
                    job.mode = "video"
                stem = Path(job.filename or job.title or "Embed Video").stem or "Embed Video"
                job.filename = sanitize_filename(
                    f"{stem}{'.mp3' if job.mode == 'audio_mp3' else '.mp4'}"
                )
                job.save_dir = self._resolve_save_dir(
                    self.settings.save_dir, job.mode, job.filename
                )
                job.total_bytes = None
                job.downloaded_bytes = 0
                job.temp_path = None
                await self._run_ytdlp_or_ffmpeg_fallback(job, known_stream=True)
                return

            if redirect_from_html:
                try:
                    temp_path.unlink(missing_ok=True)
                except Exception:
                    pass
                if not re_resolved:
                    resolved = await resolve_complex_video_url(
                        job.url, referer=(job.request_headers or {}).get("Referer")
                    )
                    if resolved and resolved.get("final_url") and resolved["final_url"] != job.url:
                        re_resolved = True
                        job.url = resolved["final_url"]
                        job.request_headers = resolved.get("request_headers") or {}
                        if resolved.get("filename") and _is_generic_name(job.filename):
                            job.filename = resolved["filename"]
                        if resolved.get("title") and _is_generic_name(job.title):
                            job.title = resolved["title"]
                        if resolved.get("stream_kind") == "media":
                            job.kind = "media"
                            if job.mode not in ("audio_mp3", "video"):
                                job.mode = "video"
                            job.save_dir = self._resolve_save_dir(
                                self.settings.save_dir, job.mode, job.filename
                            )
                            job.total_bytes = None
                            job.downloaded_bytes = 0
                            job.temp_path = None
                            await self._run_ytdlp_or_ffmpeg_fallback(job, known_stream=True)
                            return
                        if resolved.get("filesize"):
                            job.total_bytes = resolved["filesize"]
                        req_headers = {"User-Agent": USER_AGENT, **job.request_headers}
                        existing_bytes = 0
                        job.downloaded_bytes = 0
                        continue
                raise RuntimeError(
                    "Server returned an HTML error page instead of a downloadable video/file"
                )

            break

        if self.pause_flags.get(job.id) or self.cancel_flags.get(job.id):
            return

        await self._finalize_direct_file(job, temp_path, save_dir)

    async def _run_curl_direct_download(
        self,
        job: DownloadJob,
        temp_path: Path,
        save_dir: Path,
        limiter: AsyncRateLimiter,
    ) -> None:
        """Stream download using Chrome TLS impersonation (curl_cffi) when aiohttp hits 403/503."""
        if not HAS_CURL_CFFI or CurlAsyncSession is None:
            raise RuntimeError("Server returned HTTP 403")

        existing_bytes = temp_path.stat().st_size if temp_path.exists() else 0
        req_headers = {"User-Agent": USER_AGENT, **(job.request_headers or {})}
        if existing_bytes > 0:
            req_headers["Range"] = f"bytes={existing_bytes}-"

        job.status_detail = "Downloading (Chrome TLS)..."
        await self.broadcast_job(job, force=True)

        redirect_to_media = False
        refreshed_source = False
        for curl_try in range(6):
            existing_bytes = temp_path.stat().st_size if temp_path.exists() else 0
            req_headers = {"User-Agent": USER_AGENT, **(job.request_headers or {})}
            if existing_bytes > 0:
                req_headers["Range"] = f"bytes={existing_bytes}-"
            try:
                async with CurlAsyncSession(impersonate="chrome", timeout=60) as cs:
                    r = await cs.get(job.url, headers=req_headers, allow_redirects=True, stream=True)
                    try:
                        status = int(r.status_code)
                        if status == 416 and job.total_bytes and existing_bytes >= job.total_bytes:
                            pass
                        elif (
                            existing_bytes > 0
                            and not refreshed_source
                            and status in (401, 403, 410)
                            and await self._try_refresh_source_url_for_resume(job)
                        ):
                            refreshed_source = True
                            continue
                        elif status >= 400:
                            raise RuntimeError(f"Server returned HTTP {status} (Chrome TLS)")
                        else:
                            file_mode = "ab" if status == 206 else "wb"
                            if file_mode == "wb" and existing_bytes > 0:
                                existing_bytes = 0
                                job.downloaded_bytes = 0
                            cl = r.headers.get("Content-Length") or r.headers.get("content-length")
                            if cl and str(cl).isdigit() and file_mode == "wb":
                                job.total_bytes = int(cl)
                            resp_ct = (r.headers.get("Content-Type") or r.headers.get("content-type") or "").split(";")[0].strip().lower()
                            if "mpegurl" in resp_ct or "dash+xml" in resp_ct:
                                redirect_to_media = True
                            else:
                                speed_window: deque[tuple[float, int]] = deque()
                                first_chunk_checked = False
                                with open(temp_path, file_mode, buffering=1024 * 1024) as fp:
                                    async for chunk in r.aiter_content(chunk_size=262144):
                                        if self.cancel_flags.get(job.id):
                                            return
                                        if self.pause_flags.get(job.id):
                                            job.status = "paused"
                                            job.speed_bps = 0.0
                                            job.eta_seconds = None
                                            job.status_detail = "Paused"
                                            self._save_state()
                                            await self.broadcast_job(job, force=True)
                                            return
                                        if not chunk:
                                            continue
                                        if not first_chunk_checked:
                                            first_chunk_checked = True
                                            if existing_bytes == 0 and file_mode == "wb":
                                                head_l = chunk[:1024].lstrip().lower()
                                                if (
                                                    head_l.startswith((b"#extm3u", b"<mpd"))
                                                    or (head_l.startswith(b"<?xml") and b"<mpd" in head_l)
                                                ):
                                                    redirect_to_media = True
                                                    break
                                                cur_ext = Path(job.filename or "").suffix.lower()
                                                if (
                                                    cur_ext not in {".html", ".htm"}
                                                    and head_l.startswith((b"<!doctype", b"<html", b"<head"))
                                                ):
                                                    raise RuntimeError(
                                                        "Server returned an HTML / verification page instead of the file"
                                                    )
                                        await limiter.throttle(len(chunk))
                                        fp.write(chunk)
                                        clen = len(chunk)
                                        existing_bytes += clen
                                        job.downloaded_bytes = existing_bytes
                                        now = time.monotonic()
                                        speed_window.append((now, clen))
                                        while speed_window and now - speed_window[0][0] > 2.0:
                                            speed_window.popleft()
                                        span = max(0.15, now - speed_window[0][0]) if speed_window else 1.0
                                        job.speed_bps = sum(b for _, b in speed_window) / span
                                        if job.total_bytes and job.total_bytes > 0:
                                            job.progress = min(99.9, (job.downloaded_bytes / job.total_bytes) * 100.0)
                                            rem = max(0, job.total_bytes - job.downloaded_bytes)
                                            job.eta_seconds = rem / job.speed_bps if job.speed_bps > 10 else None
                                        await self.broadcast_job(job)
                    finally:
                        await r.aclose()
                break
            except Exception as c_exc:
                if self.pause_flags.get(job.id) or self.cancel_flags.get(job.id):
                    return
                if curl_try < 5 and _is_transient_network_error(c_exc):
                    if await self._wait_for_network_recovery(job, job.url):
                        job.status = "downloading"
                        job.status_detail = "Resuming download (Chrome TLS)..."
                        await self.broadcast_job(job, force=True)
                        continue
                raise

        if redirect_to_media:
            temp_path.unlink(missing_ok=True)
            job.kind = "media"
            if job.mode not in ("audio_mp3", "video"):
                job.mode = "video"
            job.temp_path = None
            await self._run_ytdlp_or_ffmpeg_fallback(job, known_stream=True)
            return

        if self.pause_flags.get(job.id) or self.cancel_flags.get(job.id):
            return
        await self._finalize_direct_file(job, temp_path, save_dir)

    async def _run_terabox_hls_chunks_download(self, job: DownloadJob) -> None:
        """Collect all TeraBox HLS TS chunks via quality ladder + Coupon-Collector polling and merge cleanly into MP4."""
        meta = job.stream_meta or {}
        origin = meta.get("origin") or "https://dm.1024tera.com"
        shareid = meta.get("shareid", "")
        uk = meta.get("uk", "")
        sign = meta.get("sign", "")
        timestamp = meta.get("timestamp", "")
        fs_id = meta.get("fs_id", "")
        quality = meta.get("quality", "M3U8_AUTO_1080")
        initial_m3u8 = meta.get("initial_m3u8") or ""

        save_dir = Path(job.save_dir)
        save_dir.mkdir(parents=True, exist_ok=True)
        seg_dir = save_dir / f".anylink_{job.id}_tb_segs"
        seg_dir.mkdir(parents=True, exist_ok=True)

        req_headers = {
            "User-Agent": USER_AGENT,
            "Accept": "*/*",
            "Accept-Language": "en-US,en;q=0.9",
            "Sec-Fetch-Dest": "video",
            "Sec-Fetch-Mode": "no-cors",
            "Sec-Fetch-Site": "cross-site",
            **(job.request_headers or {}),
        }

        def _parse_playlist_chunks(m3u8_txt: str) -> tuple[list[tuple[int, str, int]], bool]:
            segs = [
                ln.strip()
                for ln in m3u8_txt.splitlines()
                if ln.strip() and not ln.strip().startswith("#")
            ]
            indexed: list[tuple[int, str, int]] = []
            seq_only: list[tuple[int, str, int]] = []
            for s_idx, seg_u in enumerate(segs):
                p = urlparse(seg_u)
                qs = parse_qs(p.query, keep_blank_values=True)
                ts_size = int(qs.get("ts_size", ["0"])[0]) if str(qs.get("ts_size", ["0"])[0]).isdigit() else 0
                m = re.search(r"_(\d+)_ts/", p.path)
                if m and ts_size > 0:
                    idx = int(m.group(1))
                    qs["range"] = [f"0-{ts_size - 1}"]
                    qs["len"] = [str(ts_size)]
                    full_u = urlunparse(
                        p._replace(query=urlencode({k: v[0] for k, v in qs.items()}))
                    )
                    indexed.append((idx, full_u, ts_size))
                else:
                    seq_only.append((s_idx, seg_u, ts_size))
            if indexed:
                return indexed, True
            return seq_only, False

        job.status = "downloading"
        job.status_detail = f"Scanning TeraBox streams ({quality})..."
        await self.broadcast_job(job, force=True)

        known: dict[int, tuple[int, str, int]] = {}
        uses_random_idx = True
        if initial_m3u8:
            parsed_init, is_rand = _parse_playlist_chunks(initial_m3u8)
            uses_random_idx = is_rand
            for item in parsed_init:
                known[item[0]] = item

        is_local = (urlparse(origin).hostname or "") in ("127.0.0.1", "localhost")
        limiter = AsyncRateLimiter(lambda: self.settings.speed_limit_kbps * 1024.0)

        try:
            async with aiohttp.ClientSession(
                timeout=aiohttp.ClientTimeout(total=120, connect=15),
                headers=req_headers,
            ) as session:
                if uses_random_idx:
                    req_count = 0
                    fail_streak = 0
                    no_new_max_streak = 0
                    max_known_idx = max(known.keys()) if known else -1

                    def _is_complete() -> bool:
                        if not known:
                            return False
                        if min(known) > 1:
                            return False
                        return len(known) == (max(known) - min(known) + 1)

                    while True:
                        if self.cancel_flags.get(job.id):
                            return
                        if self.pause_flags.get(job.id):
                            job.status = "paused"
                            job.speed_bps = 0.0
                            job.eta_seconds = None
                            job.status_detail = "Paused"
                            self._save_state()
                            await self.broadcast_job(job, force=True)
                            return

                        req_count += 1
                        poll_url = build_terabox_streaming_url(
                            origin, shareid, uk, sign, timestamp, fs_id, quality
                        )
                        chunk_items: list[tuple[int, str, int]] = []
                        try:
                            async with session.get(poll_url, timeout=aiohttp.ClientTimeout(total=30)) as pr:
                                txt = await pr.text(errors="ignore")
                            fail_streak = 0
                            if txt.lstrip().startswith("#EXTM3U"):
                                chunk_items, is_r = _parse_playlist_chunks(txt)
                                if chunk_items and not is_r and not known:
                                    for it in chunk_items:
                                        known[it[0]] = it
                                    break
                        except Exception:
                            fail_streak += 1
                            await asyncio.sleep(min(6.0, (2 ** fail_streak) * 0.4))

                        for it in chunk_items:
                            if it[0] not in known:
                                known[it[0]] = it

                        cur_max = max(known.keys()) if known else -1
                        if cur_max > max_known_idx:
                            max_known_idx = cur_max
                            no_new_max_streak = 0
                        else:
                            no_new_max_streak += 1

                        if known and _is_complete():
                            confidence = max(4 if is_local else 10, max_known_idx)
                            if no_new_max_streak >= confidence:
                                break

                        budget = min(100, max(12 if is_local else 30, max_known_idx * 3)) if max_known_idx > 0 else (10 if is_local else 30)
                        if req_count >= budget:
                            break

                        job.status_detail = f"Discovering TeraBox video chunks ({len(known)} found)..."
                        await self.broadcast_job(job)
                        await asyncio.sleep(0.05 if is_local else random.uniform(0.25, 0.6))

                if not known:
                    raise RuntimeError("Could not collect video chunks from TeraBox streaming API")

                ordered = [known[k] for k in sorted(known)]
                total_chunk_bytes = sum(ts for _, _, ts in ordered if ts > 0)
                if total_chunk_bytes > 0:
                    job.total_bytes = total_chunk_bytes

                job.status_detail = f"Downloading {len(ordered)} TeraBox video segments..."
                await self.broadcast_job(job, force=True)

                downloaded_total = 0
                start_t = time.monotonic()
                dl_lock = asyncio.Lock()
                sem = asyncio.Semaphore(8)

                async def _fetch_chunk(idx: int, seg_u: str) -> Path:
                    seg_path = seg_dir / f"chunk_{idx:05d}.ts"
                    if seg_path.exists() and seg_path.stat().st_size >= 512:
                        nonlocal downloaded_total
                        async with dl_lock:
                            downloaded_total += seg_path.stat().st_size
                        return seg_path

                    async with sem:
                        for attempt in range(4):
                            if self.cancel_flags.get(job.id):
                                return seg_path
                            try:
                                async with session.get(seg_u, allow_redirects=True) as sr:
                                    if sr.status >= 400:
                                        raise RuntimeError(f"Chunk {idx} HTTP {sr.status}")
                                    with open(seg_path, "wb", buffering=512 * 1024) as fp:
                                        async for ch in sr.content.iter_chunked(524288):
                                            if self.cancel_flags.get(job.id) or self.pause_flags.get(job.id):
                                                return seg_path
                                            await limiter.throttle(len(ch))
                                            fp.write(ch)
                                            async with dl_lock:
                                                downloaded_total += len(ch)
                                                job.downloaded_bytes = downloaded_total
                                                dt = max(0.1, time.monotonic() - start_t)
                                                job.speed_bps = downloaded_total / dt
                                                if job.total_bytes and job.total_bytes > 0:
                                                    job.progress = min(99.0, (downloaded_total / job.total_bytes) * 100.0)
                                                    rem = max(0, job.total_bytes - downloaded_total)
                                                    job.eta_seconds = rem / job.speed_bps if job.speed_bps > 10 else None
                                                await self.broadcast_job(job)
                                if seg_path.stat().st_size < 512:
                                    raise RuntimeError(f"Chunk {idx} too small")
                                return seg_path
                            except Exception:
                                if attempt == 3:
                                    raise
                                await asyncio.sleep(0.5 * (attempt + 1))
                    return seg_path

                seg_files: list[Path] = []
                for chunk_try in range(5):
                    try:
                        downloaded_total = 0
                        start_t = time.monotonic()
                        seg_files = await asyncio.gather(
                            *(_fetch_chunk(idx, su) for idx, su, _ in ordered)
                        )
                        break
                    except Exception as c_exc:
                        if self.pause_flags.get(job.id) or self.cancel_flags.get(job.id):
                            return
                        if chunk_try < 4 and _is_transient_network_error(c_exc):
                            if await self._wait_for_network_recovery(job, origin):
                                job.status = "downloading"
                                job.status_detail = "Resuming TeraBox chunks..."
                                await self.broadcast_job(job, force=True)
                                continue
                        raise

            if self.pause_flags.get(job.id):
                job.status = "paused"
                job.speed_bps = 0.0
                job.eta_seconds = None
                job.status_detail = "Paused"
                self._save_state()
                await self.broadcast_job(job, force=True)
                return
            if self.cancel_flags.get(job.id):
                return

            concat_txt = seg_dir / "concat.txt"
            with open(concat_txt, "w", encoding="utf-8") as cf:
                for sf in seg_files:
                    posix_p = sf.resolve().as_posix()
                    cf.write(f"file '{posix_p}'\n")

            ffmpeg_bin = shutil.which("ffmpeg")
            if not ffmpeg_bin:
                raise RuntimeError("FFmpeg not found on PATH to merge TeraBox chunks")

            base_stem = sanitize_filename(Path(job.filename or job.title or "terabox_video").stem)
            merged_mp4 = save_dir / f".anylink_{job.id}_{base_stem}.mp4"
            job.temp_path = str(merged_mp4)
            job.status = "converting"
            job.status_detail = f"Merging {len(seg_files)} TeraBox chunks..."
            job.progress = 99.0
            await self.broadcast_job(job, force=True)

            creationflags = 0x08000000 if os.name == "nt" else 0
            proc = await asyncio.create_subprocess_exec(
                ffmpeg_bin,
                "-y",
                "-f",
                "concat",
                "-safe",
                "0",
                "-i",
                str(concat_txt),
                "-c",
                "copy",
                "-movflags",
                "+faststart",
                str(merged_mp4),
                stdout=asyncio.subprocess.DEVNULL,
                stderr=asyncio.subprocess.PIPE,
                creationflags=creationflags,
            )
            self.active_procs[job.id] = proc
            _, stderr = await proc.communicate()
            if proc.returncode != 0 or not merged_mp4.exists() or merged_mp4.stat().st_size == 0:
                raise RuntimeError(
                    f"FFmpeg TeraBox chunk merge failed: {stderr.decode(errors='ignore')[-240:]}"
                )

            await self._finalize_direct_file(job, merged_mp4, save_dir)
        finally:
            if not self.pause_flags.get(job.id):
                shutil.rmtree(seg_dir, ignore_errors=True)

    async def _run_ytdlp_or_ffmpeg_fallback(
        self, job: DownloadJob, known_stream: bool = False
    ) -> None:
        """Run yt-dlp first, falling back to logic/resolver multi-stage extraction and FFmpeg remux."""
        try:
            await self._run_ytdlp_download(job)
            return
        except RuntimeError as yt_exc:
            if self.pause_flags.get(job.id) or self.cancel_flags.get(job.id):
                return
            err_lower = str(yt_exc).lower()
            resolved: Optional[dict[str, Any]] = None
            if (
                "unsupported url" in err_lower
                or "no video formats" in err_lower
                or "unable to extract" in err_lower
                or "http error 403" in err_lower
                or known_stream
            ):
                resolved = await resolve_html_download(
                    job.url,
                    referer=(job.request_headers or {}).get("Referer"),
                )
                if not resolved:
                    resolved = await resolve_complex_video_url(
                        job.url,
                        referer=(job.request_headers or {}).get("Referer"),
                    )
                if resolved and resolved.get("final_url"):
                    changed = resolved["final_url"] != job.url
                    job.url = resolved["final_url"]
                    job.request_headers = resolved.get("request_headers") or job.request_headers
                    if resolved.get("filename") and _is_generic_name(job.filename):
                        job.filename = resolved["filename"]
                    if resolved.get("title") and _is_generic_name(job.title):
                        job.title = resolved["title"]
                    if resolved.get("stream_kind") == "direct":
                        job.kind = "direct"
                        if job.mode == "video":
                            job.mode = "direct"
                        job.save_dir = self._resolve_save_dir(
                            self.settings.save_dir, job.mode, job.filename
                        )
                        job.total_bytes = resolved.get("filesize") or job.total_bytes
                        job.supports_resume = resolved.get("supports_resume", True)
                        await self._run_direct_download(job)
                        return
                    if changed:
                        try:
                            await self._run_ytdlp_download(job)
                            return
                        except RuntimeError as yt_exc2:
                            yt_exc = yt_exc2

            url_l = job.url.lower()
            can_try_ffmpeg = (
                known_stream
                or bool(resolved and resolved.get("stream_kind") == "media")
                or any(
                    tok in url_l
                    for tok in (".m3u8", ".mpd", "/manifest", "/playlist", ".ts", "mime=video", "m3u8", "hls", "dash")
                )
            )
            if can_try_ffmpeg and job.url.startswith("http"):
                base_stem = sanitize_filename(
                    Path(job.filename).stem if job.filename else (job.title or "Embed Video")
                )
                if _is_generic_name(base_stem) and job.title and not _is_generic_name(job.title):
                    base_stem = sanitize_filename(job.title)
                out_ext = ".mp3" if job.mode == "audio_mp3" else ".mp4"
                job.filename = f"{base_stem}{out_ext}"
                job.save_dir = self._resolve_save_dir(
                    self.settings.save_dir, job.mode, job.filename
                )
                save_dir = Path(job.save_dir)
                save_dir.mkdir(parents=True, exist_ok=True)
                temp_out = save_dir / f".anylink_{job.id}_{base_stem}.mp4"
                job.temp_path = str(temp_out)
                job.status = "downloading"
                job.status_detail = "Streaming via FFmpeg engine..."
                await self.broadcast_job(job, force=True)

                proc_holder: dict[str, Any] = {}

                async def _on_ffmpeg_progress(dl_bytes: int, speed_bps: float) -> None:
                    job.downloaded_bytes = dl_bytes
                    job.speed_bps = speed_bps
                    await self.broadcast_job(job)

                try:
                    ffmpeg_task = asyncio.create_task(
                        download_with_ffmpeg_stream(
                            job.url,
                            temp_out,
                            job.request_headers or {},
                            on_progress=_on_ffmpeg_progress,
                            proc_holder=proc_holder,
                        )
                    )
                    while not ffmpeg_task.done():
                        proc = proc_holder.get("proc")
                        if proc is not None and self.active_procs.get(job.id) is not proc:
                            self.active_procs[job.id] = proc
                        if self.pause_flags.get(job.id) or self.cancel_flags.get(job.id):
                            if proc is not None:
                                kill_process_tree(proc)
                            ffmpeg_task.cancel()
                            return
                        await asyncio.sleep(0.2)
                    await ffmpeg_task
                except asyncio.CancelledError:
                    return
                except Exception:
                    temp_out.unlink(missing_ok=True)
                    raise yt_exc

                if self.pause_flags.get(job.id) or self.cancel_flags.get(job.id):
                    return
                await self._finalize_direct_file(job, temp_out, save_dir)
                return

            raise yt_exc

    async def _finalize_direct_file(
        self, job: DownloadJob, temp_path: Path, save_dir: Path
    ) -> None:
        if not temp_path.exists():
            raise RuntimeError("Downloaded file is missing")
        raw_size = temp_path.stat().st_size
        if raw_size == 0:
            temp_path.unlink(missing_ok=True)
            raise RuntimeError(
                "Downloaded file was empty (0 bytes) — stream may be blocked or expired"
            )
        target_ext = Path(job.filename or "").suffix.lower()
        if target_ext in MEDIA_EXTENSIONS:
            try:
                head_l = temp_path.read_bytes()[:512].lstrip().lower() if raw_size < 65536 else b""
            except Exception:
                head_l = b""
            if raw_size < 1024 or (
                head_l
                and (
                    head_l.startswith((b"#extm3u", b"<!doctype", b"<html", b"<mpd", b'{"error"'))
                    or (head_l.startswith(b"<?xml") and b"<mpd" in head_l)
                )
            ):
                temp_path.unlink(missing_ok=True)
                raise RuntimeError(
                    f"Downloaded media file was invalid ({raw_size} bytes — playlist or error page, not video/audio)"
                )

        needs_ffmpeg = job.mode == "audio_mp3" or bool(job.trim_start or job.trim_end)
        if needs_ffmpeg:
            job.status = "converting"
            job.speed_bps = 0.0
            job.eta_seconds = None
            job.progress = 99.0
            if job.mode == "audio_mp3":
                job.status_detail = f"Converting to MP3 ({job.mp3_bitrate} kbps)..."
                target_out = unique_filepath(save_dir, f"{Path(job.filename).stem}.mp3")
                await self._ffmpeg_process(
                    temp_path,
                    target_out,
                    is_mp3=True,
                    bitrate=job.mp3_bitrate,
                    trim_start=job.trim_start,
                    trim_end=job.trim_end,
                    job_id=job.id,
                )
            else:
                job.status_detail = "Trimming media clip..."
                ext = Path(job.filename).suffix or ".mp4"
                target_out = unique_filepath(save_dir, f"{Path(job.filename).stem}_clip{ext}")
                await self._ffmpeg_process(
                    temp_path,
                    target_out,
                    is_mp3=False,
                    bitrate=job.mp3_bitrate,
                    trim_start=job.trim_start,
                    trim_end=job.trim_end,
                    job_id=job.id,
                )
            try:
                temp_path.unlink()
            except Exception:
                pass
            final_path = target_out
            job.filename = final_path.name
        else:
            final_path = unique_filepath(save_dir, job.filename)
            shutil.move(str(temp_path), str(final_path))

        job.filepath = str(final_path)
        job.temp_path = None
        final_size = final_path.stat().st_size
        if final_size == 0 or (final_path.suffix.lower() in MEDIA_EXTENSIONS and final_size < 1024):
            final_path.unlink(missing_ok=True)
            raise RuntimeError(
                f"Downloaded file was empty or invalid ({final_size} bytes)"
            )
        job.total_bytes = final_size
        job.downloaded_bytes = job.total_bytes
        job.progress = 100.0
        job.speed_bps = 0.0
        job.eta_seconds = 0.0
        job.status = "completed"
        job.status_detail = "Completed"
        job.completed_at = time.time()
        self._save_state()
        await self.broadcast_job(job, force=True)

    async def _ffmpeg_process(
        self,
        src: Path,
        dst: Path,
        is_mp3: bool,
        bitrate: str,
        trim_start: Optional[str],
        trim_end: Optional[str],
        job_id: str,
    ) -> None:
        ffmpeg_bin = shutil.which("ffmpeg")
        if not ffmpeg_bin:
            raise RuntimeError("FFmpeg not found on PATH")
        cmd = [ffmpeg_bin, "-y"]
        if trim_start:
            cmd.extend(["-ss", trim_start])
        if trim_end:
            cmd.extend(["-to", trim_end])
        cmd.extend(["-i", str(src)])
        if is_mp3:
            cmd.extend(["-vn", "-acodec", "libmp3lame", "-b:a", f"{bitrate}k"])
        else:
            cmd.extend(["-c", "copy"])
        cmd.append(str(dst))

        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            creationflags=0x08000000 if os.name == "nt" else 0,
        )
        self.active_procs[job_id] = proc
        _, stderr = await proc.communicate()
        if proc.returncode != 0:
            raise RuntimeError(
                f"FFmpeg processing failed: {stderr.decode(errors='ignore')[-240:]}"
            )

    async def _run_ytdlp_download(self, job: DownloadJob) -> None:
        save_dir = Path(job.save_dir)
        save_dir.mkdir(parents=True, exist_ok=True)

        use_yt_title = _is_generic_name(job.filename or job.title)
        stem = sanitize_filename(Path(job.filename or job.title).stem or "media")
        output_tmpl = (
            str(save_dir / f"%(title).130B [{job.id}].%(ext)s")
            if use_yt_title
            else str(save_dir / f"{stem} [{job.id}].%(ext)s")
        )

        cmd = [
            *build_module_command("yt_dlp", unbuffered=True),
            "--newline",
            "--progress",
            "--no-cache-dir",
            "--continue",
            "--no-playlist",
            "--no-warnings",
            "-N",
            "12",
            "--http-chunk-size",
            "10M",
            "--buffer-size",
            "128K",
            "--retries",
            "15",
            "--fragment-retries",
            "15",
            "--retry-sleep",
            "http:exp=1:10",
            "--socket-timeout",
            "20",
            "--progress-template",
            "download:ANYLINK|%(progress.status)s|%(progress.downloaded_bytes)s|%(progress.total_bytes)s|%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s",
            "--progress-template",
            "postprocess:ANYLINK_POST|%(progress.status)s",
            "--print",
            "after_move:ANYLINK_FILE:%(filepath)s",
            "--print",
            "after_move:ANYLINK_TITLE:%(title)s",
            "-o",
            output_tmpl,
        ]

        ffmpeg_bin = shutil.which("ffmpeg")
        if ffmpeg_bin:
            cmd.extend(["--ffmpeg-location", ffmpeg_bin])
        if shutil.which("node"):
            cmd.extend(["--js-runtimes", "node"])

        if self.settings.speed_limit_kbps > 0:
            cmd.extend(["--limit-rate", f"{self.settings.speed_limit_kbps}K"])

        if job.request_headers:
            norm_hdrs = with_origin_if_needed(job.request_headers)
            if norm_hdrs.get("Referer"):
                cmd.extend(["--referer", norm_hdrs["Referer"]])
            if norm_hdrs.get("Origin"):
                cmd.extend(["--add-header", f"Origin:{norm_hdrs['Origin']}"])
            if norm_hdrs.get("Cookie"):
                cmd.extend(["--add-header", f"Cookie:{norm_hdrs['Cookie']}"])

        if job.trim_start or job.trim_end:
            start_s = job.trim_start or "0"
            end_s = job.trim_end or "inf"
            cmd.extend(["--download-sections", f"*{start_s}-{end_s}", "--force-keyframes-at-cuts"])

        if job.save_thumbnail:
            cmd.extend(["--write-thumbnail", "--convert-thumbnails", "jpg"])

        if job.mode == "audio_mp3":
            cmd.extend(
                [
                    "-f",
                    "bestaudio/best",
                    "-x",
                    "--audio-format",
                    "mp3",
                    "--audio-quality",
                    f"{job.mp3_bitrate}K",
                    "--add-metadata",
                    "--embed-thumbnail",
                ]
            )
        else:
            fmt = job.format_id or "bestvideo+bestaudio/best"
            cmd.extend(["-f", fmt, "--merge-output-format", "mp4"])
            if job.download_subtitles:
                cmd.extend(
                    [
                        "--write-subs",
                        "--write-auto-subs",
                        "--sub-langs",
                        "en.*,en",
                        "--embed-subs",
                        "--sub-format",
                        "srt",
                    ]
                )

        cmd.append(job.url)

        job.status = "downloading"
        job.status_detail = "Starting stream..."
        await self.broadcast_job(job, force=True)

        creationflags = 0x08000000 if os.name == "nt" else 0
        yt_env = {
            **os.environ,
            "PYTHONUNBUFFERED": "1",
            "PYTHONIOENCODING": "utf-8",
        }
        captured_filepath: Optional[str] = None

        for yt_try in range(4):
            proc = await asyncio.create_subprocess_exec(
                *cmd,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.STDOUT,
                env=yt_env,
                creationflags=creationflags,
            )
            self.active_procs[job.id] = proc

            last_error_lines: deque[str] = deque(maxlen=6)
            stream_offset = 0
            last_stream_dl = 0
            last_stream_tot = 0

            assert proc.stdout is not None
            while True:
                raw_line = await proc.stdout.readline()
                if not raw_line:
                    break
                line = raw_line.decode("utf-8", errors="replace").strip()
                if not line:
                    continue

                if line.startswith("ANYLINK|"):
                    parts = line.split("|")
                    if len(parts) >= 7:
                        p_status = parts[1]
                        dl = _safe_int(parts[2])
                        tot = _safe_int(parts[3]) or _safe_int(parts[4])
                        spd = _safe_float(parts[5])
                        eta = _safe_float(parts[6])

                        if dl is not None and dl + 65536 < last_stream_dl and last_stream_tot > 0:
                            stream_offset += max(last_stream_dl, last_stream_tot)
                            last_stream_dl = 0
                            last_stream_tot = 0

                        if dl is not None:
                            last_stream_dl = dl
                            job.downloaded_bytes = stream_offset + dl
                        if tot is not None and tot > 0:
                            last_stream_tot = tot
                            combined_total = stream_offset + tot
                            if not job.total_bytes or combined_total > job.total_bytes:
                                job.total_bytes = combined_total
                        if spd is not None:
                            job.speed_bps = spd
                        if eta is not None:
                            job.eta_seconds = eta

                        if p_status == "finished":
                            job.speed_bps = 0.0
                            job.eta_seconds = 0.0
                            job.status_detail = "Stream segment complete..."
                        elif job.total_bytes and job.total_bytes > 0:
                            job.progress = min(
                                99.5, (job.downloaded_bytes / job.total_bytes) * 100.0
                            )
                            job.status_detail = (
                                "Downloading audio stream..."
                                if stream_offset > 0
                                else "Downloading..."
                            )
                        else:
                            job.status_detail = "Downloading..."
                        await self.broadcast_job(job)

                elif line.startswith("ANYLINK_POST|"):
                    job.status = "converting"
                    job.speed_bps = 0.0
                    job.eta_seconds = None
                    job.progress = max(job.progress, 99.0)
                    job.status_detail = (
                        f"Converting to MP3 ({job.mp3_bitrate} kbps)..."
                        if job.mode == "audio_mp3"
                        else "Merging video & audio..."
                    )
                    await self.broadcast_job(job, force=True)

                elif line.startswith("ANYLINK_FILE:"):
                    captured_filepath = line.split("ANYLINK_FILE:", 1)[1].strip()

                elif line.startswith("ANYLINK_TITLE:"):
                    yt_title = line.split("ANYLINK_TITLE:", 1)[1].strip()
                    if yt_title and use_yt_title:
                        stem = sanitize_filename(yt_title)
                        job.title = yt_title

                elif line.startswith(("[ExtractAudio]", "[Merger]", "[Metadata]", "[EmbedThumbnail]", "[EmbedSubtitle]")):
                    job.status = "converting"
                    job.speed_bps = 0.0
                    job.status_detail = (
                        "Converting to MP3..."
                        if "[ExtractAudio]" in line
                        else "Finalizing file..."
                    )
                    await self.broadcast_job(job, force=True)
                else:
                    last_error_lines.append(line)

            rc = await proc.wait()

            if self.pause_flags.get(job.id):
                job.status = "paused"
                job.speed_bps = 0.0
                job.eta_seconds = None
                job.status_detail = "Paused"
                self._save_state()
                await self.broadcast_job(job, force=True)
                return

            if self.cancel_flags.get(job.id):
                return

            if rc == 0:
                break

            err_msg = " | ".join(last_error_lines) or f"yt-dlp exited with code {rc}"
            if yt_try < 3 and _is_transient_network_error(RuntimeError(err_msg)):
                if await self._wait_for_network_recovery(job, job.url):
                    job.status = "downloading"
                    job.status_detail = "Network restored — resuming stream..."
                    await self.broadcast_job(job, force=True)
                    continue
            raise RuntimeError(err_msg)

        tag = f"[{job.id}]"
        resolved_path: Optional[Path] = (
            Path(captured_filepath) if captured_filepath and Path(captured_filepath).exists() else None
        )
        if not resolved_path:
            matches = [
                p
                for p in save_dir.iterdir()
                if p.is_file()
                and tag in p.name
                and not p.name.endswith((".part", ".ytdl", ".jpg", ".webp", ".png", ".srt", ".vtt"))
            ]
            if matches:
                resolved_path = matches[0]

        if not resolved_path or not resolved_path.exists():
            raise RuntimeError("Download finished but output file could not be located")

        clean_name = f"{stem}{resolved_path.suffix}"
        final_path = unique_filepath(save_dir, clean_name)
        shutil.move(str(resolved_path), str(final_path))

        # Rename saved thumbnail / subtitle sidecar cleanly if present (using literal tag match, never glob [])
        for sidecar in list(save_dir.iterdir()):
            if sidecar.is_file() and sidecar != final_path and tag in sidecar.name:
                clean_sidecar = unique_filepath(save_dir, f"{final_path.stem}{sidecar.suffix}")
                try:
                    shutil.move(str(sidecar), str(clean_sidecar))
                except Exception:
                    pass

        job.filepath = str(final_path)
        job.filename = final_path.name
        final_size = final_path.stat().st_size
        job.total_bytes = final_size
        job.downloaded_bytes = final_size
        job.progress = 100.0
        job.speed_bps = 0.0
        job.eta_seconds = 0.0
        job.status = "completed"
        job.status_detail = "Completed"
        job.completed_at = time.time()
        self._save_state()
        await self.broadcast_job(job, force=True)

    def _extract_ytdlp_stream_sync(self, url: str, audio_only: bool = False) -> Optional[dict[str, Any]]:
        class _SilentLogger:
            def debug(self, msg: str) -> None:
                pass
            def warning(self, msg: str) -> None:
                pass
            def error(self, msg: str) -> None:
                pass

        opts = {
            "quiet": True,
            "no_warnings": True,
            "skip_download": True,
            "noplaylist": True,
            "socket_timeout": 15,
            "logger": _SilentLogger(),
            **({"js_runtimes": {"node": {}}} if shutil.which("node") else {}),
        }
        try:
            with yt_dlp.YoutubeDL(opts) as ydl:
                info = ydl.extract_info(url, download=False)
                if not info:
                    return None
                if "entries" in info and info["entries"]:
                    info = next((e for e in info["entries"] if e), None)
                    if not info:
                        return None
                fmts = [f for f in (info.get("formats") or []) if f.get("url")]
                base_meta = {
                    "title": info.get("title") or "Stream",
                    "ext": info.get("ext") or ("m4a" if audio_only else "mp4"),
                    "thumbnail": info.get("thumbnail"),
                    "headers": dict(info.get("http_headers") or {}),
                }

                if audio_only:
                    auds = [f for f in fmts if f.get("acodec") not in (None, "none") and f.get("vcodec") in (None, "none")]
                    chosen = auds[-1] if auds else (fmts[-1] if fmts else None)
                    if not chosen:
                        return None
                    return {
                        **base_meta,
                        "url": chosen["url"],
                        "audio_url": None,
                        "ext": chosen.get("ext") or "m4a",
                        "headers": dict(chosen.get("http_headers") or base_meta["headers"]),
                        "is_audio": True,
                    }

                # 1. Prefer combined progressive/HLS format (single URL with video + audio)
                combined = [
                    f for f in fmts
                    if f.get("acodec") not in (None, "none") and f.get("vcodec") not in (None, "none")
                ]
                if combined:
                    chosen = combined[-1]
                    return {
                        **base_meta,
                        "url": chosen["url"],
                        "audio_url": None,
                        "ext": chosen.get("ext") or "mp4",
                        "headers": dict(chosen.get("http_headers") or base_meta["headers"]),
                        "is_audio": False,
                    }

                # 2. Split DASH/HTTPS streams (common on YouTube): pair best <=1080p video + best m4a audio for live muxing
                vids = [
                    f for f in fmts
                    if f.get("vcodec") not in (None, "none")
                    and f.get("acodec") in (None, "none")
                    and (f.get("height") or 0) <= 1080
                ]
                auds = [
                    f for f in fmts
                    if f.get("acodec") not in (None, "none") and f.get("vcodec") in (None, "none")
                ]
                if vids and auds:
                    # Prefer mp4/h264 over av1/vp9 when available for instant zero-transcode stream copy
                    vids_sorted = sorted(
                        vids,
                        key=lambda x: (
                            1 if str(x.get("vcodec") or "").startswith("avc1") else 0,
                            x.get("height") or 0,
                            x.get("tbr") or 0,
                        ),
                    )
                    auds_sorted = sorted(
                        auds,
                        key=lambda x: (
                            1 if x.get("ext") == "m4a" else 0,
                            x.get("abr") or x.get("tbr") or 0,
                        ),
                    )
                    best_v = vids_sorted[-1]
                    best_a = auds_sorted[-1]
                    return {
                        **base_meta,
                        "url": best_v["url"],
                        "audio_url": best_a["url"],
                        "ext": "mp4",
                        "headers": dict(best_v.get("http_headers") or base_meta["headers"]),
                        "is_audio": False,
                    }

                if info.get("url"):
                    return {
                        **base_meta,
                        "url": info["url"],
                        "audio_url": None,
                        "is_audio": info.get("vcodec") == "none" and info.get("acodec") != "none",
                    }
                return None
        except Exception:
            return None

    async def resolve_inline_stream(
        self,
        raw_url: str,
        audio_only: bool = False,
        target_url: Optional[str] = None,
        title: Optional[str] = None,
        request_headers: Optional[dict[str, str]] = None,
    ) -> dict[str, Any]:
        """Resolve any video, audio, or host link into an inline-playable stream target."""
        audio_url: Optional[str] = None
        duration: Optional[float] = None
        if target_url and target_url.startswith(("http://", "https://")) and not is_embed_player_host(target_url):
            resolved_url = target_url
            headers = with_origin_if_needed(request_headers or {})
            fname = extract_filename_from_headers(resolved_url, {})
            final_title = title or Path(fname).stem or "Inline Stream"
            thumbnail = None
            extractor = urlparse(raw_url or resolved_url).hostname or "Stream"
            ct = ""
        else:
            probe = await self.probe_url(target_url if (target_url and is_embed_player_host(target_url)) else raw_url)
            resolved_url = probe.url
            headers = with_origin_if_needed(probe.request_headers or request_headers or {})
            fname = probe.filename
            final_title = title or probe.title or Path(fname).stem or "Inline Stream"
            thumbnail = probe.thumbnail
            duration = probe.duration
            extractor = probe.extractor
            ct = (probe.content_type or "").lower()

            if probe.kind == "media" and ".m3u8" not in resolved_url.lower() and not (probe.stream_meta or {}).get("engine"):
                yt_stream = await asyncio.to_thread(self._extract_ytdlp_stream_sync, probe.url, audio_only)
                if yt_stream and yt_stream.get("url"):
                    resolved_url = yt_stream["url"]
                    audio_url = yt_stream.get("audio_url")
                    headers = with_origin_if_needed({**headers, **(yt_stream.get("headers") or {})})
                    if yt_stream.get("title"):
                        final_title = yt_stream["title"]
                    if yt_stream.get("thumbnail"):
                        thumbnail = yt_stream["thumbnail"]
                    if yt_stream.get("ext"):
                        fname = sanitize_filename(f"{final_title}.{yt_stream['ext']}")

        ext = Path(urlparse(resolved_url).path).suffix.lower() or Path(fname).suffix.lower()
        is_hls = (".m3u8" in resolved_url.lower() or "mpegurl" in ct) and not audio_url
        is_audio = (
            audio_only
            or ext in AUDIO_EXTENSIONS
            or ct.startswith("audio/")
        )
        return {
            "target_url": resolved_url,
            "audio_url": audio_url,
            "source_url": raw_url,
            "request_headers": headers,
            "title": final_title,
            "filename": fname,
            "is_video": not is_audio,
            "is_hls": is_hls,
            "thumbnail": thumbnail,
            "duration": duration,
            "extractor": extractor,
        }
