from __future__ import annotations

import base64
import html as html_lib
import json
import re
from pathlib import Path
from typing import Any, Optional
from urllib.parse import parse_qs, urlencode, urljoin, urlparse, urlunparse

import aiohttp

from logic import CAPTCHA_MARKERS, CaptchaBlockedError, fetch_page_smart, resolve_complex_video_url
from utils import (
    extract_filename_from_headers,
    is_html_content_type,
    sanitize_filename,
)

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)

GENERIC_HTML_FILE_EXTS = {
    ".zip", ".rar", ".7z", ".tar", ".gz", ".bz2", ".xz", ".zst",
    ".iso", ".img", ".dmg", ".exe", ".msi", ".msix", ".apk", ".deb", ".rpm", ".pkg",
    ".pdf", ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx", ".csv", ".epub",
    ".mp4", ".mkv", ".webm", ".mov", ".avi", ".flv", ".m4v", ".ts", ".m3u8", ".mpd",
    ".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav",
    ".bin", ".dat", ".torrent",
}

DOWNLOADABLE_EXTS = GENERIC_HTML_FILE_EXTS | {
    ".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".psd", ".ai", ".aep", ".prproj", ".blend",
}

STREAM_EXTS = {".m3u8", ".mpd"}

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


def is_pixeldrain_host(host: str) -> bool:
    h = (host or "").lower()
    return (
        h == "pixeldrain.com"
        or h.endswith(".pixeldrain.com")
        or h == "pixeldrain.dev"
        or h.endswith(".pixeldrain.dev")
        or h == "pixeldrain.net"
        or h.endswith(".pixeldrain.net")
    )


def with_origin_if_needed(
    headers: Optional[dict[str, str]],
    referer_fallback: Optional[str] = None,
) -> dict[str, str]:
    out = {k: v for k, v in (headers or {}).items() if v}
    if not any(k.lower() == "user-agent" for k in out):
        out["User-Agent"] = USER_AGENT
    ref = next((v for k, v in out.items() if k.lower() == "referer"), None)
    if not ref and referer_fallback and referer_fallback.startswith(("http://", "https://")):
        out["Referer"] = referer_fallback
        ref = referer_fallback
    if ref and not any(k.lower() == "origin" for k in out):
        pu = urlparse(ref)
        if pu.scheme in ("http", "https") and pu.hostname:
            default_port = (pu.scheme == "https" and pu.port == 443) or (pu.scheme == "http" and pu.port == 80) or pu.port is None
            out["Origin"] = f"{pu.scheme}://{pu.hostname}" if default_port else f"{pu.scheme}://{pu.hostname}:{pu.port}"
    return out


def classify_stream_bytes(url: str, content_type: Optional[str], sample: bytes) -> str:
    """Classify URL bytes into 'hls', 'dash', 'html', or 'media' using content magic first."""
    mime = (content_type or "").split(";")[0].strip().lower()
    head = (sample or b"")[:512].decode("utf-8", errors="ignore").lstrip("\ufeff \t\r\n")
    head_low = head.lower()
    if head.upper().startswith("#EXTM3U") or ("#EXT-X-" in head and "TARGETDURATION" in head):
        return "hls"
    if head_low.startswith("<mpd") or (head_low.startswith("<?xml") and "<mpd" in head_low) or "urn:mpeg:dash:schema:mpd" in head_low:
        return "dash"
    if head_low.startswith(("<!doctype html", "<html", "<head", "<body", "<script")) or ("<html" in head_low and "</html>" in head_low):
        return "html"
    if "mpegurl" in mime:
        return "hls"
    if "dash+xml" in mime:
        return "dash"
    if mime in ("text/html", "application/xhtml+xml"):
        return "html"
    if len(sample) >= 8 and sample[4:8] == b"ftyp":
        return "media"
    if len(sample) >= 4 and sample[:4] == b"\x1aE\xdf\xa3":
        return "media"
    if len(sample) >= 3 and sample[:3] in (b"FLV", b"ID3"):
        return "media"
    if len(sample) >= 189 and sample[0] == 0x47 and sample[188] == 0x47:
        return "media"
    if mime.startswith(("video/", "audio/")):
        return "media"
    low_path = urlparse(url).path.lower()
    if low_path.endswith(".m3u8") or "type=m3u8" in url.lower() or "mime=m3u8" in url.lower():
        return "hls"
    if low_path.endswith(".mpd"):
        return "dash"
    if head.startswith("{") and any(tok in head_low for tok in ('"error"', '"message"', '"status"')):
        return "html"
    return "media"


def rewrite_share_url(url: str) -> str:
    """Normalize well-known cloud share URLs to direct-download endpoints."""
    parsed = urlparse(url)
    host = (parsed.hostname or "").lower()

    if "dropbox.com" in host:
        qs = parse_qs(parsed.query, keep_blank_values=True)
        qs["dl"] = ["1"]
        return urlunparse(parsed._replace(query=urlencode(qs, doseq=True)))

    if is_pixeldrain_host(host):
        m = re.match(r"^/u/([A-Za-z0-9_-]+)", parsed.path)
        if m:
            return f"{parsed.scheme}://{parsed.hostname}/api/file/{m.group(1)}?download"

    if host == "tmpfiles.org" and not parsed.path.startswith("/dl/"):
        m = re.match(r"^/(\d+/[^/?#]+)", parsed.path)
        if m:
            return f"https://tmpfiles.org/dl/{m.group(1)}"

    if "drive.google.com" in host:
        m = re.match(r"^/file/d/([A-Za-z0-9_-]+)", parsed.path)
        file_id = m.group(1) if m else parse_qs(parsed.query).get("id", [None])[0]
        if file_id and "/uc" not in parsed.path:
            return f"https://drive.google.com/uc?export=download&id={file_id}"

    if host == "github.com" and "/blob/" in parsed.path:
        qs = parse_qs(parsed.query, keep_blank_values=True)
        qs["raw"] = ["1"]
        return urlunparse(parsed._replace(query=urlencode(qs, doseq=True)))

    if "onedrive.live.com" in host and "/download" not in parsed.path:
        qs = parse_qs(parsed.query, keep_blank_values=True)
        qs["download"] = ["1"]
        return urlunparse(parsed._replace(query=urlencode(qs, doseq=True)))

    return url


def _extract_page_title(body: str) -> str:
    bad = {"embed", "player", "video", "index", "watch", "stream", "download", "untitled"}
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


def _base_decode(num: int, radix: int) -> str:
    chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    if num == 0:
        return "0"
    out = []
    while num:
        num, rem = divmod(num, radix)
        out.append(chars[rem])
    return "".join(reversed(out))


def _unpack_packer_scripts(body: str) -> str:
    """Unpack Dean Edwards p,a,c,k,e,d packed JS blocks commonly used on embed pages."""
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
            lookup: dict[str, str] = {}
            for i in range(count):
                token = _base_decode(i, radix)
                lookup[token] = symtab[i] if i < len(symtab) and symtab[i] else token
            unpacked = re.sub(r"\b[0-9A-Za-z]+\b", lambda w: lookup.get(w.group(0), w.group(0)), payload)
            unpacked_chunks.append(unpacked.replace("\\'", "'").replace('\\"', '"'))
        except Exception:
            continue
    return "\n".join(unpacked_chunks)


def _extract_candidates_from_html(base_url: str, body: str) -> tuple[list[str], list[str]]:
    """Extract (direct/stream candidate URLs, nested embed iframe URLs) from HTML/JS."""
    candidates: list[str] = []
    embeds: list[str] = []
    seen: set[str] = set()
    seen_embeds: set[str] = set()

    def add(raw: str, priority: bool = False) -> None:
        if not raw:
            return
        cleaned = html_lib.unescape(raw.strip().strip('"').strip("'"))
        cleaned = cleaned.replace(r"\/", "/")
        if not cleaned or cleaned.startswith(("#", "javascript:", "mailto:", "data:", "blob:")):
            return
        abs_url = urljoin(base_url, cleaned)
        if not abs_url.startswith(("http://", "https://")):
            return
        if abs_url not in seen:
            seen.add(abs_url)
            if priority:
                candidates.insert(0, abs_url)
            else:
                candidates.append(abs_url)

    def add_embed(raw: str) -> None:
        if not raw:
            return
        cleaned = html_lib.unescape(raw.strip().strip('"').strip("'")).replace(r"\/", "/")
        if not cleaned or cleaned.startswith(("#", "javascript:", "data:", "blob:")):
            return
        abs_url = urljoin(base_url, cleaned)
        low_emb = abs_url.lower()
        if any(skip in low_emb for skip in ("googletagmanager", "doubleclick", "googlesyndication", "recaptcha", "hcaptcha", "facebook.com/plugins")):
            return
        if abs_url.startswith(("http://", "https://")) and abs_url != base_url and abs_url not in seen_embeds:
            seen_embeds.add(abs_url)
            embeds.append(abs_url)

    # 1. Google Drive large-file confirm form
    gdrive_form = re.search(
        r'<form[^>]+id=["\']download-form["\'][^>]+action=["\']([^"\']+)["\']',
        body,
        re.I,
    )
    if gdrive_form:
        action = html_lib.unescape(gdrive_form.group(1))
        params: dict[str, str] = {}
        for inp in re.finditer(r'<input[^>]+type=["\']hidden["\'][^>]*>', body, re.I):
            tag = inp.group(0)
            name_m = re.search(r'name=["\']([^"\']+)["\']', tag, re.I)
            val_m = re.search(r'value=["\']([^"\']*)["\']', tag, re.I)
            if name_m:
                params[name_m.group(1)] = html_lib.unescape(val_m.group(1)) if val_m else ""
        if params:
            sep = "&" if "?" in action else "?"
            add(f"{action}{sep}{urlencode(params)}", priority=True)

    # 2. YetiShare / Spirit ?pt= download token links (e.g. gfxdrive.com)
    for m in re.finditer(
        r"""['"]((?:https?:)?//[^'"\s<>]+\?pt=[^'"\s<>]+|/[^'"\s<>]+\?pt=[^'"\s<>]+)['"]""",
        body,
        re.I,
    ):
        add(m.group(1), priority=True)

    # 3. MediaFire downloadButton (both href and Base64 data-scrambled-url)
    mf_scram = re.search(
        r'<a[^>]+id=["\']downloadButton["\'][^>]+data-scrambled-url=["\']([^"\']+)["\']',
        body,
        re.I,
    )
    if mf_scram:
        try:
            decoded_mf = base64.b64decode(mf_scram.group(1)).decode("utf-8", errors="ignore").strip()
            if decoded_mf.startswith(("http://", "https://")):
                add(decoded_mf, priority=True)
        except Exception:
            pass
    mf = re.search(
        r'<a[^>]+id=["\']downloadButton["\'][^>]+href=["\']([^"\']+)["\']',
        body,
        re.I,
    )
    if mf and mf.group(1) not in ("#", "javascript:void(0)"):
        add(mf.group(1), priority=True)

    # 4. Meta refresh redirect & og:video
    meta_ref = re.search(
        r'<meta[^>]+http-equiv=["\']refresh["\'][^>]+content=["\'][^"\']*url=([^"\';\s]+)',
        body,
        re.I,
    )
    if meta_ref:
        add(meta_ref.group(1))

    for og_m in re.finditer(
        r'<meta\b[^>]+(?:property|name)=["\'](?:og:video(?::url|:secure_url)?|twitter:player:stream)["\'][^>]+content=["\']([^"\']+)["\']',
        body,
        re.I,
    ):
        add(og_m.group(1), priority=True)

    # 5. <video>, <source>, <audio> tags
    for m in re.finditer(
        r'<(?:video|source|audio)\b[^>]*\b(?:src|data-src)=["\']([^"\']+)["\']',
        body,
        re.I,
    ):
        add(m.group(1), priority=True)

    # 6. JSON-LD VideoObject
    for ld_m in re.finditer(
        r'<script[^>]+type=["\']application/ld\+json["\'][^>]*>(.*?)</script>',
        body,
        re.I | re.S,
    ):
        try:
            data = json.loads(ld_m.group(1).strip())
            nodes = data if isinstance(data, list) else [data]
            for node in nodes:
                if isinstance(node, dict):
                    v_url = node.get("contentUrl") or node.get("embedUrl")
                    if isinstance(v_url, str):
                        add(v_url, priority=True)
        except Exception:
            pass

    # 7. Next.js __NEXT_DATA__, App Router RSC __next_f payloads & Player JS configs
    unpacked = _unpack_packer_scripts(body)
    normalized_body = (
        (body + "\n" + unpacked)
        .replace(r'\"', '"')
        .replace(r"\/", "/")
        .replace(r"\u002F", "/")
        .replace(r"\u002f", "/")
        .replace(r"\u0026", "&")
        .replace(r"\x2F", "/")
    )
    for m in re.finditer(
        r"""(?:file|src|source|hls|dash|mp4|video_url|videoUrl|stream_url|streamUrl|download_url|downloadUrl|dlink|direct_link|play_url|playUrl|url)["']?\s*[:=]\s*['"]((?:https?:)?//[^'"\s<>\\]+(?:\.(?:m3u8|mpd|mp4|mkv|webm|mov|m4v|zip|rar|7z|apk)(?:\?[^'"\s<>\\]*)?|(?:/cloud/|/dl/|/download/|/stream/|workers\.dev|r2\.dev)[^'"\s<>\\]*)|/[^'"\s<>\\]+\.(?:m3u8|mpd|mp4|webm|mov|m4v)(?:\?[^'"\s<>\\]*)?)['"]""",
        normalized_body,
        re.I,
    ):
        add(m.group(1), priority=True)

    # 7b. data-url / data-href / data-link / onclick attributes on cloud download/stream buttons (filesdl, pdiskvideo, vplayer, openfile)
    for attr_m in re.finditer(
        r"""\b(?:data-url|data-href|data-link|data-download|data-stream|data-src)\s*=\s*['"]([^'"\s<>]+)['"]""",
        normalized_body,
        re.I,
    ):
        add(attr_m.group(1), priority=True)

    for onc_m in re.finditer(
        r"""onclick\s*=\s*['"][^'"]*(?:location\.href|window\.open|download|stream)\s*[=(]\s*\\?['"](https?://[^'"\\]+|/[^'"\\]+)['"]""",
        normalized_body,
        re.I,
    ):
        add(onc_m.group(1), priority=True)

    # Any raw .m3u8/.mpd/.mp4/.webm URL in HTML/scripts
    for m in re.finditer(
        r"""['"](https?://[^'"\s<>\\]+\.(?:m3u8|mpd|mp4|webm|mov|m4v)(?:\?[^'"\s<>\\]*)?)['"]""",
        normalized_body,
        re.I,
    ):
        add(m.group(1))

    # Base64 atob('aHR0c...') encoded stream URLs
    for b64_m in re.finditer(r"""atob\(\s*['"]([A-Za-z0-9+/=]{16,})['"]\s*\)""", body):
        try:
            decoded = base64.b64decode(b64_m.group(1)).decode("utf-8", errors="ignore")
            if decoded.startswith(("http://", "https://")):
                add(decoded, priority=True)
        except Exception:
            pass

    # 8. <a download href="...">
    for m in re.finditer(
        r'<a\b[^>]*\bdownload\b[^>]*\bhref=["\']([^"\']+)["\']|<a\b[^>]*\bhref=["\']([^"\']+)["\'][^>]*\bdownload\b',
        body,
        re.I,
    ):
        add(m.group(1) or m.group(2))

    # 9. Generic downloadable file extensions / download token links
    orig_name = Path(urlparse(base_url).path).name.lower()
    for m in re.finditer(
        r"""(?:href|src|url|file)\s*[:=]\s*['"]([^'"\s<>]+)['"]""",
        normalized_body,
        re.I,
    ):
        cand = m.group(1)
        lower_path = urlparse(cand).path.lower()
        ext = Path(lower_path).suffix
        if "/themes/" in lower_path or "/assets/" in lower_path or "/static/" in lower_path:
            continue
        if (orig_name and orig_name in cand.lower()) or ext in GENERIC_HTML_FILE_EXTS or any(
            tok in cand.lower() for tok in ("download_token=", "export=download", "dl=1", "/download/")
        ):
            add(cand)

    # 10. Nested <iframe src="..."> for embed wrappers
    for f_m in re.finditer(r'<iframe\b[^>]*\b(?:src|data-src)=["\']([^"\']+)["\']', body, re.I):
        add_embed(f_m.group(1))

    return candidates, embeds


async def resolve_html_download(
    url: str,
    referer: Optional[str] = None,
    _depth: int = 0,
) -> Optional[dict[str, Any]]:
    """Inspect an HTML landing or embed page to extract a direct file or HLS stream."""
    if _depth > 2:
        return None

    timeout = aiohttp.ClientTimeout(total=18, connect=10)
    headers = {"User-Agent": USER_AGENT}
    if referer:
        headers["Referer"] = referer
    jar = aiohttp.CookieJar(unsafe=True)

    async with aiohttp.ClientSession(
        timeout=timeout, headers=headers, cookie_jar=jar
    ) as session:
        final_page_url = url
        body = ""
        try:
            async with session.get(url, allow_redirects=True) as resp:
                if resp.status < 400:
                    final_page_url = str(resp.url)
                    ct = (resp.headers.get("Content-Type") or "").split(";")[0].strip().lower()
                    if ct and not is_html_content_type(ct) and ct != "text/plain":
                        return _build_result(
                            final_page_url, resp.status, resp.headers, jar, referer or final_page_url
                        )
                    body = await resp.text(errors="ignore")
        except Exception:
            body = ""

        if not body:
            st, f_u, f_hdrs, f_body = await fetch_page_smart(url, referer=referer, prefer_curl=True)
            if not f_body:
                return None
            final_page_url = f_u
            if st >= 400 and any(m in f_body.lower() for m in CAPTCHA_MARKERS):
                raise CaptchaBlockedError(
                    "This site requires human verification (CAPTCHA / Cloudflare Turnstile). Open the link in your browser to download it."
                )
            if st >= 400:
                return None
            ct_s = (f_hdrs.get("Content-Type") or f_hdrs.get("content-type") or "").split(";")[0].strip().lower()
            if ct_s and not is_html_content_type(ct_s) and ct_s != "text/plain":
                return _build_result(final_page_url, st, f_hdrs, jar, referer or final_page_url)
            body = f_body

        page_title = _extract_page_title(body)
        candidates, embeds = _extract_candidates_from_html(final_page_url, body)

        # Tier 1b: inspect same-origin <script src="..."> if inline HTML yielded no candidates
        if not candidates:
            final_host = (urlparse(final_page_url).hostname or "").lower()
            for sc_m in re.finditer(r'<script\b[^>]*\bsrc=["\']([^"\']+)["\']', body, re.I):
                sc_url = urljoin(final_page_url, html_lib.unescape(sc_m.group(1).strip()))
                if (urlparse(sc_url).hostname or "").lower() != final_host:
                    continue
                try:
                    async with session.get(sc_url, timeout=aiohttp.ClientTimeout(total=6)) as sr:
                        if sr.status < 400:
                            sc_txt = await sr.text(errors="ignore")
                            sc_cands, sc_embeds = _extract_candidates_from_html(final_page_url, sc_txt)
                            for c in sc_cands:
                                if c not in candidates:
                                    candidates.append(c)
                            for e in sc_embeds:
                                if e not in embeds:
                                    embeds.append(e)
                except Exception:
                    continue

        # Tier 2: Check candidates & nested embeds; if nothing resolved, run CDP sniffer
        async def _try_candidates(cand_list: list[str]) -> Optional[dict[str, Any]]:
            for cand in cand_list[:10]:
                ext = Path(urlparse(cand).path).suffix.lower()
                if ext in STREAM_EXTS:
                    req_headers = {"Referer": final_page_url}
                    cookies = jar.filter_cookies(cand)
                    if cookies:
                        cstr = "; ".join(f"{k}={v.value}" for k, v in cookies.items())
                        if cstr:
                            req_headers["Cookie"] = cstr
                    title = page_title or Path(urlparse(final_page_url).path).stem or "Embed Video"
                    return {
                        "stream_kind": "media",
                        "final_url": cand,
                        "title": title,
                        "filename": sanitize_filename(f"{title}.mp4"),
                        "content_type": "application/vnd.apple.mpegurl",
                        "filesize": None,
                        "supports_resume": True,
                        "request_headers": req_headers,
                    }

                try:
                    req_hdrs = {"Referer": final_page_url}
                    async with session.get(
                        cand,
                        headers={**req_hdrs, "Range": "bytes=0-0"},
                        allow_redirects=True,
                    ) as r2:
                        if r2.status >= 400:
                            continue
                        ct2 = (r2.headers.get("Content-Type") or "").split(";")[0].strip().lower()
                        cd2 = (r2.headers.get("Content-Disposition") or "").lower()
                        is_hls = ct2 in (
                            "application/vnd.apple.mpegurl",
                            "application/x-mpegurl",
                            "audio/mpegurl",
                        )
                        if is_hls:
                            title = page_title or "Embed Video"
                            return {
                                "stream_kind": "media",
                                "final_url": str(r2.url),
                                "title": title,
                                "filename": sanitize_filename(f"{title}.mp4"),
                                "content_type": ct2,
                                "filesize": None,
                                "supports_resume": True,
                                "request_headers": {"Referer": final_page_url},
                            }
                        is_file = "attachment" in cd2 or (
                            bool(ct2) and not is_html_content_type(ct2) and ct2 != "text/plain"
                        )
                        if is_file:
                            res = _build_result(
                                str(r2.url), r2.status, r2.headers, jar, final_page_url
                            )
                            has_cd_name = "filename" in cd2
                            if page_title and (
                                not has_cd_name
                                or Path(res["filename"]).stem.lower() in ("video", "stream", "file", "download")
                            ):
                                ext_s = Path(res["filename"]).suffix or ".mp4"
                                res["filename"] = sanitize_filename(f"{page_title}{ext_s}")
                            res["title"] = page_title or Path(res["filename"]).stem
                            return res
                except Exception:
                    continue
            return None

        hit = await _try_candidates(candidates)
        if hit:
            return hit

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
                    "request_headers": {"Referer": final_page_url},
                }
            nested = await resolve_html_download(emb, referer=final_page_url, _depth=_depth + 1)
            if nested:
                return nested

        # Tier 3: Hand off to deep multi-engine logic.py pipeline
        # (unpacker, TLS impersonation, Streamlink, gallery-dl, and CDP OOPiF sniffer)
        if _depth == 0:
            deep_hit = await resolve_complex_video_url(final_page_url, referer=referer)
            if deep_hit:
                return deep_hit

        lower_body = body.lower()
        if any(marker in lower_body for marker in CAPTCHA_MARKERS):
            raise CaptchaBlockedError(
                "This site requires human verification (CAPTCHA / anti-bot check). Open the link in your browser to download it."
            )

    return None


def _build_result(
    final_url: str,
    status: int,
    headers: Any,
    jar: aiohttp.CookieJar,
    referer: str,
) -> dict[str, Any]:
    ct = (headers.get("Content-Type") or "").split(";")[0].strip().lower()
    filename = extract_filename_from_headers(final_url, headers)

    filesize = None
    cr = headers.get("Content-Range")
    if cr and "/" in cr:
        total_part = cr.split("/")[-1].strip()
        if total_part.isdigit():
            filesize = int(total_part)
    if filesize is None:
        cl = headers.get("Content-Length")
        if cl and cl.isdigit():
            filesize = int(cl)

    accept_ranges = (headers.get("Accept-Ranges") or "").lower()
    supports_resume = status == 206 or "bytes" in accept_ranges or cr is not None

    req_headers: dict[str, str] = {"Referer": referer}
    cookies = jar.filter_cookies(final_url)
    if cookies:
        cookie_str = "; ".join(f"{k}={v.value}" for k, v in cookies.items())
        if cookie_str:
            req_headers["Cookie"] = cookie_str

    return {
        "stream_kind": "direct",
        "final_url": final_url,
        "title": Path(filename).stem or filename,
        "content_type": ct or None,
        "filename": filename,
        "filesize": filesize,
        "supports_resume": supports_resume,
        "request_headers": req_headers,
    }
