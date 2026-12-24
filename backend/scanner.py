from __future__ import annotations

import asyncio
import html as html_lib
import json
import re
import uuid
from collections import deque
from pathlib import Path
from typing import Any, Callable, Coroutine, Optional
from urllib.parse import unquote, urljoin, urlparse

import aiohttp

from logic import (
    CAPTCHA_MARKERS,
    CaptchaBlockedError,
    extract_embed_candidates_advanced,
    fetch_page_smart,
    unpack_packer_scripts,
)
from utils import is_html_content_type, render_dom_with_browser, sanitize_filename

DIRECT_VIDEO_EXTS = {".mp4", ".webm", ".mov", ".m4v", ".mkv", ".avi", ".flv", ".ts"}
STREAM_EXTS = {".m3u8", ".mpd"}
ALL_VIDEO_EXTS = DIRECT_VIDEO_EXTS | STREAM_EXTS

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)

EMBED_HOST_PATTERNS = (
    "youtube.com/embed",
    "youtube-nocookie.com/embed",
    "youtu.be/",
    "youtube.com/watch",
    "player.vimeo.com",
    "vimeo.com/",
    "dailymotion.com/embed",
    "dai.ly/",
    "streamable.com/",
    "fast.wistia.net",
    "fast.wistia.com",
    "iframe.mediadelivery.net",
    "videodelivery.net",
    "player.twitch.tv",
    "rumble.com/embed",
    "bitchute.com/embed",
)

SKIP_LINK_EXTS = {
    ".css", ".js", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico",
    ".woff", ".woff2", ".ttf", ".eot", ".pdf", ".zip", ".rar", ".7z", ".xml", ".json",
}


def _clean_text(raw: str) -> str:
    txt = re.sub(r"<[^>]+>", " ", raw or "")
    txt = html_lib.unescape(txt)
    return re.sub(r"\s+", " ", txt).strip()


def _infer_title(candidate_title: str, page_title: str, url: str) -> str:
    bad = {"video", "index", "watch", "embed", "stream", "playlist", "uc", "preview", "view", "player", "download", "play"}
    if candidate_title and len(candidate_title.strip()) >= 2 and candidate_title.strip().lower() not in bad:
        return candidate_title.strip()[:140]
    path_name = unquote(Path(urlparse(url).path).stem)
    if path_name and path_name.lower() not in bad and not path_name.isdigit():
        return path_name[:140]
    if page_title and page_title.strip().lower() not in bad:
        return page_title.strip()[:140]
    if path_name:
        return path_name[:140]
    return "Video"


def _normalize_video_url(url: str) -> str:
    m = re.search(r"youtube(?:-nocookie)?\.com/embed/([A-Za-z0-9_-]{6,})", url)
    if m:
        return f"https://www.youtube.com/watch?v={m.group(1)}"
    gd = re.search(r"drive\.google\.com/file/d/([A-Za-z0-9_-]{20,})", url)
    if gd:
        return f"https://drive.google.com/uc?export=download&id={gd.group(1)}&confirm=t"
    return url


def _extract_page_title(body: str) -> str:
    m = re.search(r"<title[^>]*>(.*?)</title>", body, re.I | re.S)
    if m:
        return _clean_text(m.group(1))
    h1 = re.search(r"<h1[^>]*>(.*?)</h1>", body, re.I | re.S)
    if h1:
        return _clean_text(h1.group(1))
    return ""


def _extract_og_image(base_url: str, body: str) -> Optional[str]:
    m = re.search(
        r'<meta[^>]+property=["\']og:image["\'][^>]+content=["\']([^"\']+)["\']',
        body,
        re.I,
    )
    if m:
        return urljoin(base_url, html_lib.unescape(m.group(1).strip()))
    return None


def _make_video_item(
    page_url: str,
    raw_url: str,
    title: str = "",
    page_title: str = "",
    thumb: Optional[str] = None,
    force_media: bool = False,
) -> Optional[dict[str, Any]]:
    if not raw_url:
        return None
    cleaned = html_lib.unescape(raw_url.strip().strip('"').strip("'")).replace(r"\/", "/")
    if not cleaned or cleaned.startswith(("blob:", "data:", "javascript:", "#")):
        return None
    abs_url = urljoin(page_url, cleaned)
    if not abs_url.startswith(("http://", "https://")):
        return None
    abs_url = _normalize_video_url(abs_url)

    lower_url = abs_url.lower()
    ext = Path(urlparse(abs_url).path).suffix.lower()
    is_drive_dl = "drive.google.com/uc" in lower_url
    is_stream = ext in STREAM_EXTS
    is_embed = (
        force_media
        or any(pat in lower_url for pat in EMBED_HOST_PATTERNS)
        or "/embed/" in lower_url
        or "/player/" in lower_url
    )
    kind = "media" if (is_stream or is_embed) else "direct"
    ext_label = (
        "HLS"
        if ext == ".m3u8"
        else (
            "DRIVE"
            if is_drive_dl
            else (
                "EMBED"
                if is_embed and ext not in DIRECT_VIDEO_EXTS
                else (ext.lstrip(".").upper() or "VIDEO")
            )
        )
    )
    resolved_title = _infer_title(title, page_title, abs_url)
    file_ext = ext.lstrip(".") if ext in DIRECT_VIDEO_EXTS else "mp4"
    return {
        "id": uuid.uuid4().hex[:10],
        "title": resolved_title,
        "url": abs_url,
        "source_page": page_url,
        "kind": kind,
        "ext": ext_label,
        "filename": sanitize_filename(f"{resolved_title}.{file_ext}"),
        "thumbnail": thumb,
        "filesize": None,
        "request_headers": {"Referer": page_url},
    }


def _extract_videos_from_html(page_url: str, body: str) -> list[dict[str, Any]]:
    found: list[dict[str, Any]] = []
    page_title = _extract_page_title(body)
    og_thumb = _extract_og_image(page_url, body)

    def push(
        raw_url: str,
        title: str = "",
        thumb: Optional[str] = None,
        force_media: bool = False,
    ) -> None:
        item = _make_video_item(
            page_url,
            raw_url,
            title=title,
            page_title=page_title,
            thumb=thumb or og_thumb,
            force_media=force_media,
        )
        if item:
            found.append(item)

    # 1. <video ...> blocks
    for v_m in re.finditer(r"<video\b([^>]*)>(.*?)</video>", body, re.I | re.S):
        attrs, inner = v_m.group(1), v_m.group(2)
        poster_m = re.search(r'\bposter=["\']([^"\']+)["\']', attrs, re.I)
        poster = urljoin(page_url, html_lib.unescape(poster_m.group(1))) if poster_m else None
        title_m = re.search(r'\b(?:title|aria-label|data-title)=["\']([^"\']+)["\']', attrs, re.I)
        v_title = _clean_text(title_m.group(1)) if title_m else ""
        src_m = re.search(r'\b(?:src|data-src)=["\']([^"\']+)["\']', attrs, re.I)
        if src_m:
            push(src_m.group(1), title=v_title, thumb=poster)
        for s_m in re.finditer(r'<source\b[^>]*\b(?:src|data-src)=["\']([^"\']+)["\']', inner, re.I):
            push(s_m.group(1), title=v_title, thumb=poster)

    # Standalone <source> tags
    for s_m in re.finditer(r'<source\b[^>]*\b(?:src|data-src)=["\']([^"\']+)["\']', body, re.I):
        cand = s_m.group(1)
        if Path(urlparse(cand).path).suffix.lower() in ALL_VIDEO_EXTS:
            push(cand)

    # Data attributes carrying video URLs
    for d_m in re.finditer(
        r'\b(?:data-video(?:-url)?|data-mp4|data-hls|data-stream)\s*=\s*["\']([^"\']+)["\']',
        body,
        re.I,
    ):
        push(d_m.group(1))

    # 2. <a href="..."> pointing to video files, Drive file URLs, or /embed/ player links
    for a_m in re.finditer(r'<a\b([^>]*?)>(.*?)</a>', body, re.I | re.S):
        attrs, inner = a_m.group(1), a_m.group(2)
        href_m = re.search(r'\bhref=["\']([^"\']+)["\']', attrs, re.I)
        if not href_m:
            continue
        href = href_m.group(1)
        lower_href = href.lower()
        ext = Path(urlparse(href).path).suffix.lower()
        is_direct_video = (
            ext in ALL_VIDEO_EXTS
            or "drive.google.com/file/d/" in lower_href
            or "drive.google.com/uc?" in lower_href
        )
        is_embed_link = "/embed/" in lower_href or any(
            pat in lower_href for pat in EMBED_HOST_PATTERNS
        )
        if is_direct_video or is_embed_link:
            title_m = re.search(r'\btitle=["\']([^"\']+)["\']', attrs, re.I)
            alt_m = re.search(r'\balt=["\']([^"\']+)["\']', inner, re.I)
            link_title = (
                _clean_text(inner)
                or (_clean_text(title_m.group(1)) if title_m else "")
                or (_clean_text(alt_m.group(1)) if alt_m else "")
            )
            push(href, title=link_title, force_media=is_embed_link and not is_direct_video)

    # 3. <iframe> / <embed> players
    for f_m in re.finditer(r'<(?:iframe|embed)\b([^>]*)>', body, re.I):
        attrs = f_m.group(1)
        src_m = re.search(r'\b(?:src|data-src)=["\']([^"\']+)["\']', attrs, re.I)
        if not src_m:
            continue
        src = src_m.group(1)
        lower_src = src.lower()
        if any(pat in lower_src for pat in EMBED_HOST_PATTERNS) or any(
            tok in lower_src for tok in ("/embed/", "/player/")
        ):
            title_m = re.search(r'\btitle=["\']([^"\']+)["\']', attrs, re.I)
            push(src, title=_clean_text(title_m.group(1)) if title_m else "", force_media=True)

    # 4. Meta og:video / twitter:player:stream
    for m_tag in re.finditer(
        r'<meta\b[^>]+(?:property|name)=["\'](?:og:video(?::url|:secure_url)?|twitter:player:stream)["\'][^>]+content=["\']([^"\']+)["\']',
        body,
        re.I,
    ):
        push(m_tag.group(1))

    # 5. JSON-LD VideoObject
    for ld_m in re.finditer(
        r'<script[^>]+type=["\']application/ld\+json["\'][^>]*>(.*?)</script>',
        body,
        re.I | re.S,
    ):
        try:
            data = json.loads(ld_m.group(1).strip())
            nodes = data if isinstance(data, list) else [data]
            for node in nodes:
                if not isinstance(node, dict):
                    continue
                if node.get("@type") == "VideoObject" or node.get("contentUrl"):
                    v_url = node.get("contentUrl") or node.get("embedUrl")
                    if v_url:
                        push(
                            v_url,
                            title=str(node.get("name") or ""),
                            thumb=node.get("thumbnailUrl")
                            if isinstance(node.get("thumbnailUrl"), str)
                            else None,
                        )
        except Exception:
            pass

    # 6. Inline <script> JSON/Next.js __NEXT_DATA__ / obfuscated packed scripts / video URLs
    for sc_m in re.finditer(r"<script\b([^>]*)>(.*?)</script>", body, re.I | re.S):
        attrs, inner = sc_m.group(1), sc_m.group(2)
        if re.search(r'\bsrc\s*=', attrs, re.I):
            continue
        if len(inner) > 20 and len(inner) < 2_500_000:
            unpacked_js = unpack_packer_scripts(inner)
            combined_js = inner + ("\n" + unpacked_js if unpacked_js else "")
            if any(
                k in combined_js.lower()
                for k in (".mp4", ".m3u8", ".mpd", ".webm", ".mov", "youtube.com", "youtu.be", "vimeo.com", "drive.google.com", "streamable.com")
            ):
                found.extend(_extract_videos_from_script_text(page_url, page_title, combined_js))
                streams, _, embeds = extract_embed_candidates_advanced(page_url, combined_js)
                for s_u in streams:
                    push(s_u)
                for e_u in embeds:
                    push(e_u, force_media=True)

    return found


def _extract_videos_from_script_text(
    page_url: str, page_title: str, script_text: str
) -> list[dict[str, Any]]:
    """Discover video URLs & video catalog arrays inside client-side JS/JSON bundles."""
    found: list[dict[str, Any]] = []
    norm = script_text.replace(r"\/", "/")

    for m in re.finditer(
        r"""['"]((?:https?:)?//[^'"\s<>\\]+\.(?:mp4|webm|m3u8|mov|m4v)(?:\?[^'"\s<>\\]*)?|/[^'"\s<>\\]+\.(?:mp4|webm|m3u8|mov|m4v)(?:\?[^'"\s<>\\]*)?)['"]""",
        norm,
        re.I,
    ):
        url_str = m.group(1)
        ctx = norm[max(0, m.start() - 140) : min(len(norm), m.end() + 140)]
        t_m = re.search(r"""(?:title|name|label)["']?\s*[:=]\s*['"]([^'"]{2,90})['"]""", ctx, re.I)
        item = _make_video_item(
            page_url,
            url_str,
            title=t_m.group(1) if t_m else "",
            page_title=page_title,
        )
        if item:
            found.append(item)

    for m in re.finditer(
        r"""['"](https?://(?:www\.)?(?:youtube\.com/(?:watch\?v=|embed/)|youtu\.be/|vimeo\.com/|player\.vimeo\.com/video/|streamable\.com/|drive\.google\.com/(?:file/d/[A-Za-z0-9_-]{10,}|uc\?[^'"\s<>\\]*id=[A-Za-z0-9_-]{10,}))[^'"\s<>\\]*)['"]""",
        norm,
        re.I,
    ):
        url_str = m.group(1)
        if url_str.endswith(("=", "?", "&")):
            continue
        ctx = norm[max(0, m.start() - 140) : min(len(norm), m.end() + 140)]
        t_m = re.search(r"""(?:title|name|label)["']?\s*[:=]\s*['"]([^'"]{2,90})['"]""", ctx, re.I)
        item = _make_video_item(
            page_url,
            url_str,
            title=t_m.group(1) if t_m else "",
            page_title=page_title,
        )
        if item:
            found.append(item)

    if "drive.google.com" in script_text:
        for pair in re.finditer(
            r"""\[\s*['"]([A-Za-z0-9_-]{24,48})['"]\s*,\s*['"]([^'"\r\n]{2,100})['"]\s*(?:,[^\]]*)?\]""",
            script_text,
        ):
            drive_id, title = pair.group(1), pair.group(2)
            dl_url = f"https://drive.google.com/uc?export=download&id={drive_id}&confirm=t"
            thumb = f"https://drive.google.com/thumbnail?id={drive_id}&sz=w800"
            item = _make_video_item(
                page_url, dl_url, title=title, page_title=page_title, thumb=thumb
            )
            if item:
                found.append(item)

        for obj in re.finditer(
            r"""\{\s*[^}]*?\bid\s*:\s*['"]([A-Za-z0-9_-]{24,48})['"][^}]*?(?:title|name)\s*:\s*['"]([^'"\r\n]{2,100})['"][^}]*\}""",
            script_text,
        ):
            drive_id, title = obj.group(1), obj.group(2)
            dl_url = f"https://drive.google.com/uc?export=download&id={drive_id}&confirm=t"
            thumb = f"https://drive.google.com/thumbnail?id={drive_id}&sz=w800"
            item = _make_video_item(
                page_url, dl_url, title=title, page_title=page_title, thumb=thumb
            )
            if item:
                found.append(item)

    return found


def _extract_script_urls(root_url: str, body: str) -> list[str]:
    root_host = (urlparse(root_url).hostname or "").lower()
    urls: list[str] = []
    seen: set[str] = set()
    for m in re.finditer(r'<script\b[^>]*\bsrc=["\']([^"\']+)["\']', body, re.I):
        abs_u = urljoin(root_url, html_lib.unescape(m.group(1).strip()))
        p = urlparse(abs_u)
        if p.scheme not in ("http", "https"):
            continue
        if (p.hostname or "").lower() != root_host:
            continue
        if "/.netlify/" in p.path:
            continue
        if abs_u not in seen:
            seen.add(abs_u)
            urls.append(abs_u)
    return urls[:16]


def _extract_subpage_links(
    page_url: str, root_host: str, body: str, visited: set[str], limit: int = 120
) -> list[str]:
    """Collect prioritized same-origin pagination, category, and video subpage links."""
    scored: list[tuple[int, str]] = []
    local_seen: set[str] = set()

    for next_m in re.finditer(
        r'<link\b[^>]*\brel=["\']next["\'][^>]*\bhref=["\']([^"\']+)["\']', body, re.I
    ):
        abs_u = urljoin(page_url, html_lib.unescape(next_m.group(1).strip())).split("#")[0]
        norm = abs_u.rstrip("/")
        if norm not in visited and (urlparse(abs_u).hostname or "").lower() == root_host:
            local_seen.add(norm)
            scored.append((100, abs_u))

    for a_m in re.finditer(r'<a\b([^>]*?)>(.*?)</a>', body, re.I | re.S):
        attrs, inner = a_m.group(1), a_m.group(2)
        href_m = re.search(r'\bhref=["\']([^"\']+)["\']', attrs, re.I)
        if not href_m:
            continue
        raw = html_lib.unescape(href_m.group(1).strip())
        if not raw or raw.startswith(("#", "javascript:", "mailto:", "tel:")):
            continue
        abs_url = urljoin(page_url, raw).split("#")[0]
        p = urlparse(abs_url)
        if p.scheme not in ("http", "https") or (p.hostname or "").lower() != root_host:
            continue
        ext = Path(p.path).suffix.lower()
        if ext in SKIP_LINK_EXTS or ext in ALL_VIDEO_EXTS:
            continue
        norm = abs_url.rstrip("/")
        if norm in visited or norm in local_seen:
            continue
        local_seen.add(norm)

        low = f"{abs_url} {_clean_text(inner)}".lower()
        if any(bad in low for bad in ("login", "signin", "signup", "register", "privacy", "terms", "cookie", "logout")):
            continue

        score = 0
        if re.search(r"(?:[?&](?:page|p|pg|offset|start)=|/page/\d+)", abs_url, re.I):
            score += 12
        if 'rel="next"' in attrs.lower() or "next" in _clean_text(inner).lower():
            score += 10
        for kw in ("video", "watch", "lesson", "episode", "clip", "lecture", "course", "media", "play", "movie", "tutorial", "work", "motion", "reel", "embed", "category", "tag", "channel"):
            if kw in low:
                score += 3
        scored.append((score, abs_url))

    scored.sort(key=lambda item: item[0], reverse=True)
    return [u for _, u in scored[:limit]]


async def _discover_sitemap_urls(
    session: aiohttp.ClientSession,
    root_url: str,
    root_host: str,
    root_body: str,
    limit: int = 400,
) -> tuple[list[str], list[dict[str, Any]]]:
    """Fetch /sitemap.xml and robots.txt sitemaps to seed whole-site page & video discovery."""
    parsed_root = urlparse(root_url)
    origin = f"{parsed_root.scheme}://{parsed_root.netloc}"
    sitemap_candidates: list[str] = []

    for m in re.finditer(r'<link\b[^>]*\brel=["\']sitemap["\'][^>]*\bhref=["\']([^"\']+)["\']', root_body, re.I):
        sitemap_candidates.append(urljoin(root_url, html_lib.unescape(m.group(1).strip())))
    sitemap_candidates.append(f"{origin}/sitemap.xml")
    sitemap_candidates.append(f"{origin}/sitemap_index.xml")

    # Check robots.txt for Sitemap: entries
    try:
        async with session.get(f"{origin}/robots.txt", timeout=aiohttp.ClientTimeout(total=4)) as rr:
            if rr.status < 400:
                robots = await rr.text(errors="ignore")
                for line in robots.splitlines():
                    if line.lower().startswith("sitemap:"):
                        sm_u = line.split(":", 1)[1].strip()
                        if sm_u.startswith(("http://", "https://")):
                            sitemap_candidates.append(sm_u)
    except Exception:
        pass

    page_urls: list[str] = []
    direct_videos: list[dict[str, Any]] = []
    seen_sm: set[str] = set()
    seen_pages: set[str] = set()

    async def parse_sitemap(sm_url: str, depth: int = 0) -> None:
        if depth > 1 or sm_url in seen_sm or len(page_urls) >= limit:
            return
        seen_sm.add(sm_url)
        try:
            async with session.get(sm_url, timeout=aiohttp.ClientTimeout(total=6)) as sr:
                if sr.status >= 400:
                    return
                xml_txt = await sr.text(errors="ignore")
        except Exception:
            return
        if "<urlset" not in xml_txt and "<sitemapindex" not in xml_txt:
            return

        # Video sitemap direct entries (<video:content_loc> / <video:player_loc>)
        for v_loc in re.finditer(r"<video:(?:content_loc|player_loc)>\s*(https?://[^<\s]+)\s*</video:(?:content_loc|player_loc)>", xml_txt, re.I):
            item = _make_video_item(root_url, html_lib.unescape(v_loc.group(1)))
            if item:
                direct_videos.append(item)

        # Nested sitemap indexes
        if "<sitemapindex" in xml_txt:
            sub_sitemaps = re.findall(r"<loc>\s*(https?://[^<\s]+)\s*</loc>", xml_txt, re.I)
            for sub in sub_sitemaps[:6]:
                await parse_sitemap(html_lib.unescape(sub), depth + 1)
            return

        for loc in re.findall(r"<loc>\s*(https?://[^<\s]+)\s*</loc>", xml_txt, re.I):
            u = html_lib.unescape(loc.strip())
            p = urlparse(u)
            if (p.hostname or "").lower() != root_host:
                continue
            ext = Path(p.path).suffix.lower()
            if ext in ALL_VIDEO_EXTS:
                item = _make_video_item(root_url, u)
                if item:
                    direct_videos.append(item)
            elif ext not in SKIP_LINK_EXTS and u not in seen_pages:
                seen_pages.add(u)
                page_urls.append(u)
                if len(page_urls) >= limit:
                    break

    for sm in dict.fromkeys(sitemap_candidates):
        if len(page_urls) >= limit:
            break
        await parse_sitemap(sm)

    return page_urls, direct_videos


_GENERIC_SCAN_TITLES = {
    "", "video", "embed", "stream", "watch", "player", "download", "untitled", "index", "play", "media",
}


def _norm_scan_title(title: str) -> str:
    cleaned = re.sub(r"[^a-z0-9]+", " ", (title or "").lower()).strip()
    return "" if (cleaned in _GENERIC_SCAN_TITLES or cleaned.isdigit() or len(cleaned) < 4) else cleaned


def _extract_structural_id(url: str) -> str:
    p = urlparse(url)
    host = (p.hostname or "").lower()
    m = re.search(r"/(?:embed|video|watch|player|v)/([A-Za-z0-9_-]{4,})", p.path, re.I)
    if m:
        return f"{host}:{m.group(1).lower()}"
    return ""


def _rank_scanned_item(item: dict[str, Any]) -> int:
    u_l = (item.get("url") or "").lower()
    ext_u = Path(urlparse(u_l).path).suffix.lower()
    if item.get("kind") == "direct" and ext_u in DIRECT_VIDEO_EXTS and "/embed/" not in u_l:
        return 4
    if ext_u in STREAM_EXTS or item.get("ext") in ("HLS", "MPD"):
        return 3
    if any(pat in u_l for pat in EMBED_HOST_PATTERNS) and "/embed/" not in u_l:
        return 2
    if item.get("ext") == "EMBED" or "/embed/" in u_l or "/player/" in u_l:
        return 1
    return 3 if item.get("kind") == "direct" else 2


def _deduplicate_scanned_videos(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Collapse duplicate video+embed pairs into one entry, saving alternates in fallback_urls."""
    n = len(items)
    if n <= 1:
        for it in items:
            it.setdefault("fallback_urls", [])
        return items

    parent = list(range(n))

    def find(x: int) -> int:
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    def union(a: int, b: int) -> None:
        ra, rb = find(a), find(b)
        if ra != rb:
            parent[rb] = ra

    norm_titles = [_norm_scan_title(it.get("title", "")) for it in items]
    urls_norm = [(it.get("url") or "").rstrip("/").lower() for it in items]
    srcs_norm = [(it.get("source_page") or "").rstrip("/").lower() for it in items]
    struct_ids = [_extract_structural_id(it.get("url", "")) for it in items]

    # Map indices by non-generic title, source URL -> item, and structural ID
    title_first: dict[str, int] = {}
    url_to_idx: dict[str, int] = {}
    struct_first: dict[str, int] = {}
    src_page_generics: dict[str, int] = {}

    for i in range(n):
        if urls_norm[i] and urls_norm[i] not in url_to_idx:
            url_to_idx[urls_norm[i]] = i
        if norm_titles[i]:
            if norm_titles[i] in title_first:
                union(title_first[norm_titles[i]], i)
            else:
                title_first[norm_titles[i]] = i
        if struct_ids[i]:
            if struct_ids[i] in struct_first:
                j = struct_first[struct_ids[i]]
                if not norm_titles[i] or not norm_titles[j] or norm_titles[i] == norm_titles[j]:
                    union(j, i)
            else:
                struct_first[struct_ids[i]] = i

    for i in range(n):
        # If item i was extracted from inside an embed page URL already in our list -> merge!
        if srcs_norm[i] and srcs_norm[i] in url_to_idx:
            parent_idx = url_to_idx[srcs_norm[i]]
            if not norm_titles[i] or not norm_titles[parent_idx] or norm_titles[i] == norm_titles[parent_idx]:
                union(parent_idx, i)
        # If multiple items share source_page and at least one has a generic title -> merge with first on page
        if srcs_norm[i] and not norm_titles[i]:
            if srcs_norm[i] in src_page_generics:
                union(src_page_generics[srcs_norm[i]], i)
            else:
                src_page_generics[srcs_norm[i]] = i

    groups: dict[int, list[int]] = {}
    for i in range(n):
        groups.setdefault(find(i), []).append(i)

    deduped: list[dict[str, Any]] = []
    for idxs in groups.values():
        ranked = sorted(idxs, key=lambda idx: (_rank_scanned_item(items[idx]), -idx), reverse=True)
        winner = dict(items[ranked[0]])
        fallbacks: list[str] = []
        best_title = winner.get("title") or ""
        best_thumb = winner.get("thumbnail")
        best_size = winner.get("filesize")

        for r_idx in ranked[1:]:
            alt = items[r_idx]
            alt_u = alt.get("url")
            if alt_u and alt_u != winner["url"] and alt_u not in fallbacks:
                fallbacks.append(alt_u)
            if not _norm_scan_title(best_title) and _norm_scan_title(alt.get("title", "")):
                best_title = alt["title"]
            if not best_thumb and alt.get("thumbnail"):
                best_thumb = alt["thumbnail"]
            if not best_size and alt.get("filesize"):
                best_size = alt["filesize"]

        winner["title"] = best_title
        winner["thumbnail"] = best_thumb
        winner["filesize"] = best_size
        winner["fallback_urls"] = fallbacks
        if fallbacks:
            ext_tag = winner.get("ext") or "VIDEO"
            if "+" not in ext_tag and len(fallbacks) > 0:
                winner["ext"] = f"{ext_tag}"
        deduped.append(winner)

    return deduped


async def scan_website_videos(
    raw_url: str,
    deep_scan: bool = True,
    max_pages: int = 75,
    max_videos: int = 5000,
    on_progress: Optional[Callable[[dict[str, Any]], Coroutine[Any, Any, None]]] = None,
    cancel_event: Optional[asyncio.Event] = None,
) -> dict[str, Any]:
    """Scan a webpage, its JS bundles/DOM, sitemaps, pagination, and subpages for videos."""
    root_url = raw_url.strip()
    if not re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*://", root_url):
        root_url = f"https://{root_url}"

    # max_pages == 0 means "Whole Site (Full Crawl)" -> up to 1000 pages
    is_whole_site = int(max_pages) == 0
    page_limit = 1000 if is_whole_site else max(1, min(1000, int(max_pages)))
    if not deep_scan:
        page_limit = 1

    timeout = aiohttp.ClientTimeout(total=18, connect=8)
    jar = aiohttp.CookieJar(unsafe=True)
    headers = {
        "User-Agent": USER_AGENT,
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language": "en-US,en;q=0.9",
        "Upgrade-Insecure-Requests": "1",
        "Sec-Fetch-Dest": "document",
        "Sec-Fetch-Mode": "navigate",
        "Sec-Fetch-Site": "none",
    }

    collected: list[dict[str, Any]] = []
    seen_video_urls: set[str] = set()
    pages_scanned = 0

    def add_videos(items: list[dict[str, Any]]) -> None:
        for item in items:
            key = item["url"].strip()
            if key not in seen_video_urls:
                seen_video_urls.add(key)
                collected.append(item)

    async def emit(queue_len: int, cur_url: str) -> None:
        if on_progress:
            try:
                await on_progress(
                    {
                        "pages_scanned": pages_scanned,
                        "videos_found": len(collected),
                        "queue_remaining": queue_len,
                        "current_url": cur_url,
                    }
                )
            except Exception:
                pass

    async with aiohttp.ClientSession(
        timeout=timeout, headers=headers, cookie_jar=jar
    ) as session:
        final_root = root_url
        root_body = ""
        root_status = 0
        try:
            async with session.get(root_url, allow_redirects=True) as resp:
                root_status = resp.status
                if resp.status < 400:
                    final_root = str(resp.url)
                    ct = (resp.headers.get("Content-Type") or "").split(";")[0].strip().lower()
                    if ct and not is_html_content_type(ct):
                        ext = Path(urlparse(final_root).path).suffix.lower().lstrip(".") or "VIDEO"
                        cl = resp.headers.get("Content-Length")
                        return {
                            "root_url": final_root,
                            "pages_scanned": 1,
                            "videos": [
                                {
                                    "id": uuid.uuid4().hex[:10],
                                    "title": Path(urlparse(final_root).path).stem or "Video",
                                    "url": final_root,
                                    "source_page": final_root,
                                    "kind": "direct",
                                    "ext": ext.upper(),
                                    "filename": sanitize_filename(Path(urlparse(final_root).path).name or "video.mp4"),
                                    "thumbnail": None,
                                    "filesize": int(cl) if cl and cl.isdigit() else None,
                                    "request_headers": {},
                                    "fallback_urls": [],
                                }
                            ],
                        }
                    root_body = await resp.text(errors="ignore")
        except Exception:
            root_status = 0
            root_body = ""

        if root_status >= 400 or not root_body:
            # Fallback 1: Chrome TLS impersonation (curl_cffi)
            st2, f_root2, _, body2 = await fetch_page_smart(root_url, prefer_curl=True)
            if body2 and any(m in body2.lower() for m in CAPTCHA_MARKERS):
                raise CaptchaBlockedError(
                    "This website is protected by a CAPTCHA / Cloudflare Turnstile check."
                )
            if st2 < 400 and body2:
                final_root = f_root2
                root_body = body2
            else:
                # Fallback 2: Headless Chrome/Edge DOM render (handles JS challenges & SPA walls, never bypasses CAPTCHAs)
                rendered_root = await render_dom_with_browser(root_url)
                if rendered_root and not any(m in rendered_root.lower() for m in CAPTCHA_MARKERS):
                    root_body = rendered_root
                    final_root = root_url
                else:
                    if rendered_root and any(m in rendered_root.lower() for m in CAPTCHA_MARKERS):
                        raise CaptchaBlockedError(
                            "This website is protected by a CAPTCHA / anti-bot check."
                        )
                    raise ValueError(
                        f"Website blocked crawler requests (HTTP {st2 or root_status or 'blocked'})"
                    )
        pages_scanned += 1

        root_host = (urlparse(final_root).hostname or "").lower()
        root_title = _extract_page_title(root_body)
        add_videos(_extract_videos_from_html(final_root, root_body))
        await emit(0, final_root)

        # 1. Scan same-origin JS bundles referenced on root page
        script_urls = _extract_script_urls(final_root, root_body)
        if script_urls:
            async def fetch_script(sc_url: str) -> list[dict[str, Any]]:
                try:
                    async with session.get(sc_url, timeout=aiohttp.ClientTimeout(total=8)) as sr:
                        if sr.status >= 400:
                            return []
                        cl = sr.headers.get("Content-Length")
                        if cl and cl.isdigit() and int(cl) > 3_000_000:
                            return []
                        js_txt = await sr.text(errors="ignore")
                        return _extract_videos_from_script_text(final_root, root_title, js_txt)
                except Exception:
                    return []

            script_results = await asyncio.gather(*(fetch_script(u) for u in script_urls))
            for items in script_results:
                add_videos(items)

        visited: set[str] = {final_root.rstrip("/")}
        queue: deque[str] = deque()

        initial_links = _extract_subpage_links(final_root, root_host, root_body, visited, limit=page_limit * 2)
        if (not collected or (deep_scan and len(initial_links) < 2)) and script_urls:
            rendered = await render_dom_with_browser(final_root)
            if rendered:
                add_videos(_extract_videos_from_html(final_root, rendered))
                if not initial_links:
                    initial_links = _extract_subpage_links(final_root, root_host, rendered, visited, limit=page_limit * 2)

        for link in initial_links:
            norm = link.rstrip("/")
            if norm not in visited:
                visited.add(norm)
                queue.append(link)

        # 2. For large / Whole Site crawls, also seed queue from sitemap.xml & robots.txt
        if deep_scan and (is_whole_site or page_limit >= 100):
            sm_pages, sm_videos = await _discover_sitemap_urls(
                session, final_root, root_host, root_body, limit=page_limit
            )
            add_videos(sm_videos)
            for sm_u in sm_pages:
                norm = sm_u.rstrip("/")
                if norm not in visited:
                    visited.add(norm)
                    queue.append(sm_u)

        # 3. High-throughput BFS crawl across pagination, categories & video pages
        if deep_scan and page_limit > 1 and queue:
            concurrency = 12 if (is_whole_site or page_limit >= 100) else 8
            batch_cap = 16 if (is_whole_site or page_limit >= 100) else 10
            sem = asyncio.Semaphore(concurrency)

            async def fetch_page(page_u: str) -> tuple[str, str]:
                async with sem:
                    if cancel_event and cancel_event.is_set():
                        return page_u, ""
                    try:
                        async with session.get(
                            page_u,
                            headers={"Referer": final_root},
                            allow_redirects=True,
                        ) as r:
                            if r.status in (403, 429, 503) or r.status >= 400:
                                if r.status == 429:
                                    await asyncio.sleep(0.4)
                                st_c, f_u, _, f_body = await fetch_page_smart(
                                    page_u, referer=final_root, timeout_s=12, prefer_curl=True
                                )
                                if st_c < 400 and f_body:
                                    return f_u, f_body
                                return page_u, ""
                            sub_ct = (r.headers.get("Content-Type") or "").split(";")[0].strip().lower()
                            if sub_ct and not is_html_content_type(sub_ct):
                                return str(r.url), ""
                            txt = await r.text(errors="ignore")
                            return str(r.url), txt
                    except Exception:
                        st_c, f_u, _, f_body = await fetch_page_smart(
                            page_u, referer=final_root, timeout_s=10, prefer_curl=True
                        )
                        return (f_u, f_body) if st_c < 400 and f_body else (page_u, "")

            while queue and pages_scanned < page_limit and len(collected) < max_videos:
                if cancel_event and cancel_event.is_set():
                    break
                batch_size = min(batch_cap, page_limit - pages_scanned, len(queue))
                batch = [queue.popleft() for _ in range(batch_size)]
                results = await asyncio.gather(*(fetch_page(u) for u in batch))
                pages_scanned += len(batch)

                for actual_url, txt in results:
                    if not txt:
                        continue
                    vids = _extract_videos_from_html(actual_url, txt)
                    if not vids and not collected:
                        r_dom = await render_dom_with_browser(actual_url)
                        if r_dom:
                            txt = r_dom
                            vids = _extract_videos_from_html(actual_url, r_dom)
                    add_videos(vids)

                    if len(queue) < page_limit * 2 and len(collected) < max_videos:
                        more_links = _extract_subpage_links(actual_url, root_host, txt, visited, limit=50)
                        for nxt in more_links:
                            norm = nxt.rstrip("/")
                            if norm not in visited:
                                visited.add(norm)
                                queue.append(nxt)

                await emit(len(queue), batch[-1] if batch else final_root)

        if not collected:
            lower = root_body.lower()
            if any(m in lower for m in CAPTCHA_MARKERS):
                raise CaptchaBlockedError(
                    "This website is protected by a CAPTCHA / anti-bot check."
                )

        for item in collected:
            cookies = jar.filter_cookies(item["url"])
            if cookies and item["kind"] == "direct":
                cstr = "; ".join(f"{k}={v.value}" for k, v in cookies.items())
                if cstr:
                    item["request_headers"]["Cookie"] = cstr

        # Deduplicate pairs (e.g. direct video + embed iframe of the same video) while saving backups in fallback_urls
        collected = _deduplicate_scanned_videos(collected)

        # Fast concurrent HEAD check for direct video file sizes (first 40 direct items)
        size_sem = asyncio.Semaphore(10)

        async def enrich_size(item: dict[str, Any]) -> None:
            if item["kind"] != "direct":
                return
            async with size_sem:
                try:
                    async with session.head(
                        item["url"],
                        headers=item.get("request_headers") or {},
                        allow_redirects=True,
                        timeout=aiohttp.ClientTimeout(total=3.0),
                    ) as hr:
                        if hr.status < 400:
                            cl = hr.headers.get("Content-Length")
                            if cl and cl.isdigit():
                                item["filesize"] = int(cl)
                except Exception:
                    pass

        direct_items = [v for v in collected if v["kind"] == "direct"][:40]
        if direct_items:
            await asyncio.gather(*(enrich_size(v) for v in direct_items))

    return {
        "root_url": final_root,
        "pages_scanned": pages_scanned,
        "videos": collected[:max_videos],
        "stopped_early": bool(cancel_event and cancel_event.is_set()),
    }
