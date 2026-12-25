from __future__ import annotations

import asyncio
import base64
import html as html_lib
import json
import os
import re
import shutil
import sys
import time
from pathlib import Path
from typing import Any, Callable, Coroutine, Optional
from urllib.parse import urljoin, urlparse

import aiohttp

from utils import (
    build_module_command,
    extract_filename_from_headers,
    is_html_content_type,
    sanitize_filename,
    sniff_media_with_browser,
)

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)

STREAM_EXTS = {".m3u8", ".mpd"}
VIDEO_EXTS = {".mp4", ".webm", ".mov", ".m4v", ".mkv", ".avi", ".flv", ".ts"}
AUDIO_EXTS = {".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav"}

AD_SKIP_PATTERNS = (
    "googletagmanager",
    "doubleclick",
    "googlesyndication",
    "google-analytics",
    "recaptcha",
    "hcaptcha",
    "facebook.com/plugins",
    "vast.xml",
    "preroll",
    "popads",
    "exoclick",
    "juicyads",
    "trafficjunky",
)

CAPTCHA_MARKERS = (
    "challenges.cloudflare.com/turnstile",
    "cf-turnstile",
    "g-recaptcha",
    "recaptcha/api.js",
    "hcaptcha.com/1/api.js",
    "data-hcaptcha",
    "cf-challenge-running",
    "just a moment...",
)


class CaptchaBlockedError(ValueError):
    """Raised when a target page is gated by a human verification challenge."""

KNOWN_MEDIA_IFRAME_HOSTS = (
    "youtube.com/embed",
    "youtube-nocookie.com/embed",
    "player.vimeo.com",
    "dailymotion.com/embed",
    "streamable.com/",
    "fast.wistia.",
    "iframe.mediadelivery.net",
    "player.twitch.tv",
    "rumble.com/embed",
)

try:
    from curl_cffi.requests import AsyncSession as CurlAsyncSession  # type: ignore

    HAS_CURL_CFFI = True
except Exception:
    HAS_CURL_CFFI = False

try:
    import streamlink  # type: ignore

    HAS_STREAMLINK = True
except Exception:
    HAS_STREAMLINK = False


def _decode_js_escapes(text: str) -> str:
    """Decode common \\xNN, \\uNNNN, and \\/ escapes in JS strings."""
    out = text.replace(r"\/", "/")
    out = re.sub(
        r"\\x([0-9a-fA-F]{2})",
        lambda m: chr(int(m.group(1), 16)),
        out,
    )
    out = re.sub(
        r"\\u([0-9a-fA-F]{4})",
        lambda m: chr(int(m.group(1), 16)),
        out,
    )
    return out


def _base_decode(num: int, radix: int) -> str:
    chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    if num == 0:
        return "0"
    out = []
    while num:
        num, rem = divmod(num, radix)
        out.append(chars[rem])
    return "".join(reversed(out))


def unpack_packer_scripts(body: str) -> str:
    """Unpack Dean Edwards p,a,c,k,e,d packed JS blocks."""
    unpacked_chunks: list[str] = []
    pattern = re.compile(
        r"eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)",
        re.S,
    )
    for m in pattern.finditer(body):
        try:
            payload, radix_s, count_s, symtab_s = m.groups()
            radix, count = int(radix_s), int(count_s)
            symtab = symtab_s.split("|")
            if len(symtab) < count or radix < 2 or radix > 62:
                continue
            lookup = {
                _base_decode(i, radix): (
                    symtab[i] if i < len(symtab) and symtab[i] else _base_decode(i, radix)
                )
                for i in range(count)
            }
            unpacked = re.sub(
                r"\b[0-9A-Za-z]+\b",
                lambda w: lookup.get(w.group(0), w.group(0)),
                payload,
            )
            unpacked_chunks.append(unpacked.replace("\\'", "'").replace('\\"', '"'))
        except Exception:
            continue
    return "\n".join(unpacked_chunks)


def extract_clean_page_title(body: str) -> str:
    bad = {
        "embed", "player", "video", "index", "watch", "stream",
        "download", "untitled", "play", "404", "error", "just a moment...",
    }
    for pat in (
        r'<meta[^>]+(?:property|name)=["\'](?:og:title|twitter:title)["\'][^>]+content=["\']([^"\']+)["\']',
        r"<h1[^>]*>(.*?)</h1>",
        r"<title[^>]*>(.*?)</title>",
    ):
        m = re.search(pat, body, re.I | re.S)
        if m:
            txt = re.sub(r"<[^>]+>", " ", m.group(1))
            clean = re.sub(r"\s+", " ", html_lib.unescape(txt)).strip()
            if clean and clean.lower() not in bad:
                return clean
    return ""


async def fetch_page_smart(
    url: str,
    referer: Optional[str] = None,
    extra_headers: Optional[dict[str, str]] = None,
    timeout_s: int = 16,
    prefer_curl: bool = False,
) -> tuple[int, str, dict[str, str], str]:
    """Fetch HTML/text with aiohttp or Chrome TLS impersonation (curl_cffi) on 403/block."""
    headers = {
        "User-Agent": USER_AGENT,
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language": "en-US,en;q=0.9",
        "Upgrade-Insecure-Requests": "1",
        "Sec-Fetch-Dest": "document",
        "Sec-Fetch-Mode": "navigate",
        "Sec-Fetch-Site": "cross-site" if referer else "none",
        **(extra_headers or {}),
    }
    if referer and "Referer" not in headers:
        headers["Referer"] = referer

    status = 0
    if prefer_curl and HAS_CURL_CFFI:
        try:
            async with CurlAsyncSession(impersonate="chrome", timeout=timeout_s) as cs:
                r = await cs.get(url, headers=headers, allow_redirects=True)
                if r.text:
                    if r.status_code < 400:
                        return r.status_code, str(r.url), dict(r.headers), r.text
                    status = r.status_code
                    if any(m in r.text.lower() for m in CAPTCHA_MARKERS):
                        return r.status_code, str(r.url), dict(r.headers), r.text
        except Exception:
            pass

    try:
        async with aiohttp.ClientSession(
            timeout=aiohttp.ClientTimeout(total=timeout_s, connect=8),
            headers=headers,
        ) as session:
            async with session.get(url, allow_redirects=True) as resp:
                body = await resp.text(errors="ignore")
                if resp.status < 400 and len(body) > 64:
                    return resp.status, str(resp.url), dict(resp.headers), body
                status = resp.status
    except Exception:
        status = 0

    # Fallback: Chrome TLS fingerprint via curl_cffi
    if HAS_CURL_CFFI:
        try:
            async with CurlAsyncSession(impersonate="chrome", timeout=timeout_s) as cs:
                r = await cs.get(url, headers=headers, allow_redirects=True)
                if r.text:
                    return r.status_code, str(r.url), dict(r.headers), r.text
        except Exception:
            pass

    return status, url, {}, ""


def extract_embed_candidates_advanced(
    base_url: str, body: str
) -> tuple[list[str], list[str], list[str]]:
    """Return (stream_candidates, api_candidates, nested_iframe_embeds) from HTML + obfuscated JS."""
    streams: list[str] = []
    apis: list[str] = []
    embeds: list[str] = []
    seen_s: set[str] = set()
    seen_a: set[str] = set()
    seen_e: set[str] = set()

    unpacked = unpack_packer_scripts(body)
    expanded = _decode_js_escapes(body + "\n" + unpacked)

    def _is_ad(u: str) -> bool:
        low = u.lower()
        return any(p in low for p in AD_SKIP_PATTERNS)

    def push_stream(raw: str, priority: bool = False) -> None:
        cleaned = html_lib.unescape((raw or "").strip().strip('"').strip("'"))
        if not cleaned or cleaned.startswith(("blob:", "data:", "javascript:", "#")):
            return
        abs_u = urljoin(base_url, cleaned)
        if not abs_u.startswith(("http://", "https://")) or _is_ad(abs_u):
            return
        if abs_u not in seen_s:
            seen_s.add(abs_u)
            if priority:
                streams.insert(0, abs_u)
            else:
                streams.append(abs_u)

    def push_embed(raw: str) -> None:
        cleaned = html_lib.unescape((raw or "").strip().strip('"').strip("'"))
        if not cleaned or cleaned.startswith(("blob:", "data:", "javascript:", "#")):
            return
        abs_u = urljoin(base_url, cleaned)
        if (
            abs_u.startswith(("http://", "https://"))
            and abs_u != base_url
            and not _is_ad(abs_u)
            and abs_u not in seen_e
        ):
            seen_e.add(abs_u)
            embeds.append(abs_u)

    def push_api(raw: str) -> None:
        cleaned = html_lib.unescape((raw or "").strip().strip('"').strip("'"))
        if not cleaned or cleaned.startswith(("blob:", "data:", "javascript:", "#")):
            return
        abs_u = urljoin(base_url, cleaned)
        if (
            abs_u.startswith(("http://", "https://"))
            and urlparse(abs_u).hostname == urlparse(base_url).hostname
            and abs_u not in seen_a
        ):
            seen_a.add(abs_u)
            apis.append(abs_u)

    # 1. HTML5 video/source/og:video/JSON-LD
    for m in re.finditer(
        r'<(?:video|source)\b[^>]*\b(?:src|data-src)=["\']([^"\']+)["\']', expanded, re.I
    ):
        push_stream(m.group(1), priority=True)

    for m in re.finditer(
        r'<meta\b[^>]+(?:property|name)=["\'](?:og:video(?::url|:secure_url)?|twitter:player:stream)["\'][^>]+content=["\']([^"\']+)["\']',
        expanded,
        re.I,
    ):
        push_stream(m.group(1), priority=True)

    for ld_m in re.finditer(
        r'<script[^>]+type=["\']application/ld\+json["\'][^>]*>(.*?)</script>', body, re.I | re.S
    ):
        try:
            data = json.loads(ld_m.group(1).strip())
            for node in (data if isinstance(data, list) else [data]):
                if isinstance(node, dict):
                    v_u = node.get("contentUrl") or node.get("embedUrl")
                    if isinstance(v_u, str):
                        push_stream(v_u, priority=True)
        except Exception:
            pass

    # 2. Player JS configs (JWPlayer, Video.js, Plyr, Clappr, Artplayer, DPlayer, FluidPlayer)
    for m in re.finditer(
        r"""(?:file|src|source|hls|dash|video_url|stream_url|download_url|mp4|m3u8|url)["']?\s*[:=]\s*['"]((?:https?:)?//[^'"\s<>\\]+\.(?:m3u8|mpd|mp4|webm|mov|m4v|mkv|ts)(?:\?[^'"\s<>\\]*)?|/[^'"\s<>\\]+\.(?:m3u8|mpd|mp4|webm|mov|m4v|mkv|ts)(?:\?[^'"\s<>\\]*)?)['"]""",
        expanded,
        re.I,
    ):
        push_stream(m.group(1), priority=True)

    # Also match extensionless stream endpoints bound to explicit player/stream keys
    _non_media_exts = (
        ".js", ".css", ".png", ".jpg", ".jpeg", ".gif", ".svg",
        ".webp", ".ico", ".woff", ".woff2", ".ttf", ".json", ".html", ".htm",
    )
    for m in re.finditer(
        r"""["']?(?:file|source|hls|dash|video_url|stream_url|download_url|mp4|m3u8)["']?\s*[:=]\s*['"]((?:https?:)?//[^'"\s<>\\]+|/[^'"\s<>\\]+)['"]""",
        expanded,
        re.I,
    ):
        raw_u = m.group(1)
        clean_path = raw_u.split("?", 1)[0].lower()
        if clean_path != "/" and not clean_path.endswith(_non_media_exts):
            push_stream(raw_u, priority=True)

    for m in re.finditer(
        r"""['"](https?://[^'"\s<>\\]+\.(?:m3u8|mpd|mp4|webm|mov|m4v)(?:\?[^'"\s<>\\]*)?)['"]""",
        expanded,
        re.I,
    ):
        push_stream(m.group(1))

    # 3. Base64 atob(...) encoded stream URLs
    for b64_m in re.finditer(r"""atob\(\s*['"]([A-Za-z0-9+/=]{16,})['"]\s*\)""", body):
        try:
            dec = base64.b64decode(b64_m.group(1)).decode("utf-8", errors="ignore")
            if dec.startswith(("http://", "https://")):
                push_stream(dec, priority=True)
        except Exception:
            pass

    # 4. In-page JSON/XHR video API URLs (e.g. fetch('/api/video/22340'))
    for api_m in re.finditer(
        r"""(?:fetch|axios\.get|\$\.get|\$\.ajax)\(\s*['"]([^'"\s]+)['"]""",
        expanded,
        re.I,
    ):
        cand_api = api_m.group(1)
        if not cand_api.endswith((".js", ".css", ".png", ".jpg", ".svg")):
            push_api(cand_api)

    # 5. Nested iframes
    for f_m in re.finditer(r'<iframe\b[^>]*\b(?:src|data-src)=["\']([^"\']+)["\']', expanded, re.I):
        push_embed(f_m.group(1))

    return streams, apis, embeds


async def validate_stream_candidate(
    session: aiohttp.ClientSession,
    cand: str,
    referer: str,
    page_title: str = "",
) -> Optional[dict[str, Any]]:
    """Verify a candidate URL actually returns valid media (HLS/MP4/stream) and is NOT empty or HTML."""
    pu = urlparse(referer)
    origin = f"{pu.scheme}://{pu.netloc}" if pu.scheme in ("http", "https") and pu.netloc else ""
    headers = {"User-Agent": USER_AGENT, "Referer": referer, "Range": "bytes=0-4095"}
    if origin:
        headers["Origin"] = origin
    try:
        async with session.get(cand, headers=headers, allow_redirects=True) as resp:
            if resp.status >= 400:
                return None
            final_url = str(resp.url)
            ct = (resp.headers.get("Content-Type") or "").split(";")[0].strip().lower()
            cd = (resp.headers.get("Content-Disposition") or "").lower()
            prefix = await resp.content.read(4096)
    except Exception:
        return None

    if not prefix:
        return None  # Reject 0-byte empty streams!

    prefix_txt = prefix.lstrip().decode("utf-8", errors="ignore").lower()

    # Check if this is actually an HLS (.m3u8) or DASH (.mpd) manifest even if URL lacked .m3u8!
    is_hls = (
        prefix_txt.startswith("#extm3u")
        or ct in ("application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl")
        or urlparse(final_url).path.lower().endswith(".m3u8")
    )
    is_dash = (
        "<mpd" in prefix_txt[:300]
        or ct == "application/dash+xml"
        or urlparse(final_url).path.lower().endswith(".mpd")
    )
    if is_hls or is_dash:
        title = page_title or Path(urlparse(referer).path).stem or "Stream Video"
        return {
            "stream_kind": "media",
            "final_url": final_url,
            "title": title,
            "filename": sanitize_filename(f"{title}.mp4"),
            "content_type": ct or "application/vnd.apple.mpegurl",
            "filesize": None,
            "supports_resume": True,
            "request_headers": {"Referer": referer, "User-Agent": USER_AGENT},
        }

    # Reject HTML/JSON/XML masquerading as video!
    if is_html_content_type(ct) or prefix_txt.startswith(("<!doctype", "<html", "<?xml", "{")):
        return None

    # Compute total file size
    filesize = None
    cr = resp.headers.get("Content-Range")
    if cr and "/" in cr:
        tot = cr.split("/")[-1].strip()
        if tot.isdigit():
            filesize = int(tot)
    if filesize is None:
        cl = resp.headers.get("Content-Length")
        if cl and cl.isdigit():
            filesize = int(cl)

    # Reject tiny < 8 KB placeholder/dummy files for direct video/audio streams
    ext = Path(urlparse(final_url).path).suffix.lower()
    if (ext in VIDEO_EXTS or ct.startswith("video/")) and filesize is not None and filesize < 8192:
        return None

    fname = extract_filename_from_headers(final_url, resp.headers)
    has_cd_name = "filename" in cd
    if page_title and (not has_cd_name or Path(fname).stem.lower() in ("video", "stream", "file", "download", "clip")):
        ext_s = Path(fname).suffix or ".mp4"
        fname = sanitize_filename(f"{page_title}{ext_s}")

    return {
        "stream_kind": "direct",
        "final_url": final_url,
        "title": page_title or Path(fname).stem,
        "filename": fname,
        "content_type": ct or "video/mp4",
        "filesize": filesize,
        "supports_resume": resp.status == 206 or "bytes" in (resp.headers.get("Accept-Ranges") or "").lower(),
        "request_headers": {"Referer": referer, "User-Agent": USER_AGENT},
    }


async def probe_with_streamlink(url: str) -> Optional[dict[str, Any]]:
    """Attempt stream extraction via Streamlink for supported sites/embeds."""
    if not HAS_STREAMLINK:
        return None

    def _run() -> Optional[dict[str, Any]]:
        try:
            sess = streamlink.Streamlink()
            sess.set_option("http-headers", {"User-Agent": USER_AGENT})
            streams = sess.streams(url)
            if not streams:
                return None
            best = streams.get("best") or next(iter(streams.values()))
            s_url = getattr(best, "url", None)
            if not s_url:
                return None
            return {
                "stream_kind": "media",
                "final_url": s_url,
                "engine": "streamlink",
                "source_url": url,
                "title": Path(urlparse(url).path).stem or "Streamlink Video",
                "filename": sanitize_filename(f"{Path(urlparse(url).path).stem or 'stream'}.mp4"),
                "content_type": "video/mp4",
                "filesize": None,
                "supports_resume": True,
                "request_headers": {"Referer": url, "User-Agent": USER_AGENT},
            }
        except Exception:
            return None

    return await asyncio.to_thread(_run)


async def probe_with_gallery_dl(url: str) -> Optional[dict[str, Any]]:
    """Attempt media/image/video extraction via gallery-dl CLI."""
    try:
        creationflags = 0x08000000 if os.name == "nt" else 0
        proc = await asyncio.create_subprocess_exec(
            *build_module_command("gallery_dl"),
            "--no-download",
            "-j",
            url,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL,
            creationflags=creationflags,
        )
        stdout, _ = await asyncio.wait_for(proc.communicate(), timeout=14)
        if proc.returncode != 0 or not stdout:
            return None
        raw = json.loads(stdout.decode("utf-8", errors="ignore"))
        # gallery-dl -j returns list of [tag, url_or_dict, metadata]
        for entry in raw if isinstance(raw, list) else []:
            if isinstance(entry, list) and len(entry) >= 2 and isinstance(entry[1], str) and entry[1].startswith("http"):
                media_url = entry[1]
                meta = entry[2] if len(entry) > 2 and isinstance(entry[2], dict) else {}
                fname = sanitize_filename(
                    meta.get("filename")
                    or Path(urlparse(media_url).path).name
                    or "gallery_media"
                )
                ext = Path(urlparse(media_url).path).suffix
                if ext and not fname.endswith(ext):
                    fname = f"{fname}{ext}"
                return {
                    "stream_kind": "direct",
                    "final_url": media_url,
                    "engine": "gallery-dl",
                    "title": str(meta.get("title") or Path(fname).stem),
                    "filename": fname,
                    "content_type": None,
                    "filesize": None,
                    "supports_resume": True,
                    "request_headers": {"Referer": url, "User-Agent": USER_AGENT},
                }
    except Exception:
        pass
    return None


async def download_with_ffmpeg_stream(
    stream_url: str,
    dest_path: Path,
    request_headers: dict[str, str],
    on_progress: Optional[Callable[[int, float], Coroutine[Any, Any, None]]] = None,
    proc_holder: Optional[dict[str, Any]] = None,
) -> Path:
    """Direct FFmpeg HLS/DASH/stream downloader fallback when yt-dlp fails on custom streams."""
    ffmpeg_bin = shutil.which("ffmpeg")
    if not ffmpeg_bin:
        raise RuntimeError("FFmpeg not found on PATH")

    hdr_lines = []
    for k, v in (request_headers or {}).items():
        if v:
            hdr_lines.append(f"{k}: {v}")
    if "User-Agent" not in (request_headers or {}):
        hdr_lines.append(f"User-Agent: {USER_AGENT}")
    headers_arg = "\r\n".join(hdr_lines) + "\r\n"

    cmd = [
        ffmpeg_bin,
        "-y",
        "-headers",
        headers_arg,
        "-i",
        stream_url,
        "-c",
        "copy",
        "-bsf:a",
        "aac_adtstoasc",
        "-progress",
        "pipe:1",
        "-nostats",
        str(dest_path),
    ]
    creationflags = 0x08000000 if os.name == "nt" else 0
    proc = await asyncio.create_subprocess_exec(
        *cmd,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
        creationflags=creationflags,
    )
    if proc_holder is not None:
        proc_holder["proc"] = proc

    assert proc.stdout is not None
    total_size = 0
    last_t = time.monotonic()
    last_b = 0
    while True:
        raw_line = await proc.stdout.readline()
        if not raw_line:
            break
        line = raw_line.decode("utf-8", errors="ignore").strip()
        if line.startswith("total_size="):
            val = line.split("=", 1)[1]
            if val.isdigit():
                total_size = int(val)
                now = time.monotonic()
                dt = max(0.1, now - last_t)
                spd = max(0.0, (total_size - last_b) / dt)
                last_t, last_b = now, total_size
                if on_progress:
                    await on_progress(total_size, spd)

    _, stderr = await proc.communicate()
    if proc.returncode != 0 or not dest_path.exists() or dest_path.stat().st_size == 0:
        # Fallback for HLS playlists whose segments proxy through Cloudflare workers without .ts extensions
        try:
            dest_path.unlink(missing_ok=True)
            return await _download_m3u8_segments_python(
                stream_url, dest_path, request_headers, on_progress
            )
        except Exception as m3u_exc:
            if proc.returncode != 0:
                raise RuntimeError(
                    f"FFmpeg stream download failed ({m3u_exc}): {stderr.decode(errors='ignore')[-240:]}"
                ) from m3u_exc
            raise
    return dest_path


async def _download_m3u8_segments_python(
    manifest_url: str,
    dest_path: Path,
    request_headers: dict[str, str],
    on_progress: Optional[Callable[[int, float], Coroutine[Any, Any, None]]] = None,
    max_workers: int = 8,
) -> Path:
    """Download an HLS M3U8 playlist in parallel and remux via FFmpeg."""
    hdrs = {"User-Agent": USER_AGENT, **(request_headers or {})}
    if hdrs.get("Referer") and not any(k.lower() == "origin" for k in hdrs):
        pu = urlparse(hdrs["Referer"])
        if pu.scheme in ("http", "https") and pu.netloc:
            hdrs["Origin"] = f"{pu.scheme}://{pu.netloc}"
    timeout = aiohttp.ClientTimeout(total=120, connect=15)
    seg_dir = dest_path.parent / f".anylink_hls_{dest_path.stem}"
    seg_dir.mkdir(parents=True, exist_ok=True)
    ts_path = dest_path.with_suffix(".anylink_tmp.ts")

    async def _fetch_manifest_lines(m_url: str, sess: aiohttp.ClientSession, depth: int = 0) -> tuple[str, list[str]]:
        async with sess.get(m_url, allow_redirects=True) as mr:
            if mr.status >= 400:
                raise RuntimeError(f"HLS manifest HTTP {mr.status}")
            txt = await mr.text(errors="ignore")
            cur_u = str(mr.url)
        if "#EXTM3U" not in txt:
            raise RuntimeError("Response is not an M3U8 playlist")
        lines = [ln.strip() for ln in txt.splitlines() if ln.strip()]
        if any(
            ("#EXT-X-KEY" in ln and "METHOD=NONE" not in ln)
            or "#EXT-X-BYTERANGE" in ln
            or "#EXT-X-MAP" in ln
            for ln in lines
        ):
            raise RuntimeError("Playlist requires FFmpeg/yt-dlp (encrypted or byte-range HLS)")
        # If master playlist, pick highest-bandwidth variant stream
        if depth == 0 and any(ln.startswith("#EXT-X-STREAM-INF") for ln in lines):
            best_bw = -1
            best_u = ""
            pending_bw = 0
            for ln in lines:
                if ln.startswith("#EXT-X-STREAM-INF"):
                    bw_m = re.search(r"BANDWIDTH=(\d+)", ln, re.I)
                    pending_bw = int(bw_m.group(1)) if bw_m else 0
                elif not ln.startswith("#"):
                    if pending_bw >= best_bw:
                        best_bw = pending_bw
                        best_u = urljoin(cur_u, ln)
            if best_u:
                return await _fetch_manifest_lines(best_u, sess, depth + 1)
        segs = [urljoin(cur_u, ln) for ln in lines if not ln.startswith("#")]
        return cur_u, segs

    try:
        connector = aiohttp.TCPConnector(limit=max_workers * 2, limit_per_host=max_workers)
        async with aiohttp.ClientSession(timeout=timeout, headers=hdrs, connector=connector) as session:
            _, seg_urls = await _fetch_manifest_lines(manifest_url, session)
            if not seg_urls:
                raise RuntimeError("No media segments found in M3U8 playlist")

            total_bytes = 0
            start_t = time.monotonic()
            sem = asyncio.Semaphore(max(1, min(16, max_workers)))
            lock = asyncio.Lock()

            async def _grab(idx: int, seg_u: str) -> Path:
                nonlocal total_bytes
                seg_file = seg_dir / f"seg_{idx:05d}.ts"
                async with sem:
                    last_exc: Optional[Exception] = None
                    for attempt in range(3):
                        try:
                            async with session.get(seg_u, allow_redirects=True) as sr:
                                sr.raise_for_status()
                                with open(seg_file, "wb") as sfp:
                                    async for chunk in sr.content.iter_chunked(262144):
                                        sfp.write(chunk)
                                        async with lock:
                                            total_bytes += len(chunk)
                                            dt = max(0.1, time.monotonic() - start_t)
                                            if on_progress:
                                                await on_progress(total_bytes, total_bytes / dt)
                            return seg_file
                        except Exception as exc:
                            last_exc = exc
                            await asyncio.sleep(0.3 * (attempt + 1))
                    raise last_exc or RuntimeError(f"Failed HLS segment {idx}")

            seg_paths = await asyncio.gather(*(_grab(i, u) for i, u in enumerate(seg_urls)))

        with open(ts_path, "wb", buffering=1024 * 1024) as fp:
            for sp in seg_paths:
                with open(sp, "rb") as sfp:
                    shutil.copyfileobj(sfp, fp, length=512 * 1024)

        ffmpeg_bin = shutil.which("ffmpeg")
        if not ffmpeg_bin:
            shutil.move(str(ts_path), str(dest_path))
            return dest_path

        creationflags = 0x08000000 if os.name == "nt" else 0
        proc = await asyncio.create_subprocess_exec(
            ffmpeg_bin, "-y", "-i", str(ts_path),
            "-c", "copy", "-bsf:a", "aac_adtstoasc", "-movflags", "+faststart",
            str(dest_path),
            stdout=asyncio.subprocess.DEVNULL,
            stderr=asyncio.subprocess.PIPE,
            creationflags=creationflags,
        )
        _, ferr = await proc.communicate()
        if proc.returncode != 0 or not dest_path.exists() or dest_path.stat().st_size == 0:
            raise RuntimeError(f"FFmpeg remux failed: {ferr.decode(errors='ignore')[-200:]}")
        return dest_path
    finally:
        ts_path.unlink(missing_ok=True)
        shutil.rmtree(seg_dir, ignore_errors=True)


async def resolve_complex_video_url(
    url: str,
    referer: Optional[str] = None,
    _depth: int = 0,
) -> Optional[dict[str, Any]]:
    """Deep multi-stage extraction for custom video sites & embed players."""
    if _depth > 2:
        return None

    status, final_url, resp_headers, body = await fetch_page_smart(url, referer=referer)
    if not body:
        # Try Streamlink / gallery-dl even if direct HTML fetch was blocked
        sl = await probe_with_streamlink(url)
        if sl:
            return sl
        return await probe_with_gallery_dl(url)

    ct = (resp_headers.get("Content-Type") or "").split(";")[0].strip().lower()
    if ct and not is_html_content_type(ct) and ct != "text/plain":
        # Actually a direct file
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=12)) as sess:
            return await validate_stream_candidate(sess, final_url, referer or final_url)

    page_title = extract_clean_page_title(body)
    streams, apis, embeds = extract_embed_candidates_advanced(final_url, body)

    async with aiohttp.ClientSession(
        timeout=aiohttp.ClientTimeout(total=15, connect=8),
        headers={"User-Agent": USER_AGENT},
    ) as sess:
        # Fetch same-origin <script src> and JSON API endpoints detected on the page
        if not streams:
            final_host = (urlparse(final_url).hostname or "").lower()
            extra_targets = list(apis[:4])
            for sc_m in re.finditer(r'<script\b[^>]*\bsrc=["\']([^"\']+)["\']', body, re.I):
                sc_u = urljoin(final_url, html_lib.unescape(sc_m.group(1).strip()))
                if (urlparse(sc_u).hostname or "").lower() == final_host:
                    extra_targets.append(sc_u)

            for tgt in extra_targets[:8]:
                try:
                    async with sess.get(tgt, headers={"Referer": final_url}, timeout=aiohttp.ClientTimeout(total=6)) as er:
                        if er.status < 400:
                            etxt = await er.text(errors="ignore")
                            s2, _, e2 = extract_embed_candidates_advanced(final_url, etxt)
                            streams.extend(s for s in s2 if s not in streams)
                            embeds.extend(e for e in e2 if e not in embeds)
                except Exception:
                    continue

        # Validate extracted streams (rejects 0-byte / HTML / fake files!)
        for cand in streams[:8]:
            valid = await validate_stream_candidate(sess, cand, final_url, page_title=page_title)
            if valid:
                return valid

        # Follow nested iframes recursively
        for emb in embeds[:3]:
            if any(h in emb.lower() for h in KNOWN_MEDIA_IFRAME_HOSTS):
                return {
                    "stream_kind": "media",
                    "final_url": emb,
                    "title": page_title or "Embed Video",
                    "filename": sanitize_filename(f"{page_title or 'Embed Video'}.mp4"),
                    "content_type": "text/html",
                    "filesize": None,
                    "supports_resume": True,
                    "request_headers": {"Referer": final_url},
                }
            nested = await resolve_complex_video_url(emb, referer=final_url, _depth=_depth + 1)
            if nested:
                return nested

        # Try Streamlink & gallery-dl on the URL
        if _depth == 0:
            sl = await probe_with_streamlink(final_url)
            if sl:
                if page_title:
                    sl["title"] = page_title
                    sl["filename"] = sanitize_filename(f"{page_title}.mp4")
                return sl

            gdl = await probe_with_gallery_dl(final_url)
            if gdl:
                return gdl

            # Final deep stage: CDP Headless Browser Network + OOPiF Sniffer
            sniffed = await sniff_media_with_browser(final_url, referer=referer)
            if sniffed:
                if not page_title and sniffed.get("page_title"):
                    page_title = sniffed["page_title"]
                if sniffed.get("streams"):
                    ranked = sorted(
                        sniffed["streams"],
                        key=lambda s: (0 if s.get("is_hls") else 1, -(s.get("size") or 0)),
                    )
                    for st in ranked[:5]:
                        valid = await validate_stream_candidate(
                            sess,
                            st["url"],
                            st.get("referer") or final_url,
                            page_title=page_title,
                        )
                        if valid:
                            if sniffed.get("cookie_header"):
                                valid["request_headers"]["Cookie"] = sniffed["cookie_header"]
                            return valid

                if sniffed.get("rendered_html"):
                    dom_streams, _, _ = extract_embed_candidates_advanced(
                        final_url, sniffed["rendered_html"]
                    )
                    for cand in dom_streams[:5]:
                        valid = await validate_stream_candidate(
                            sess, cand, final_url, page_title=page_title
                        )
                        if valid:
                            return valid

    return None
