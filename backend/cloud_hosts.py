"""Dedicated cloud-host & multi-server movie/download resolver for AnyLink Web & Desktop.

Mirrors the Android CloudHostResolver:
  - HubCloud (`hubcloud.*`, `gamerxyt.com`) -> live download servers (FSL/R2/10Gbps/Pixel/Buzz/TBOX)
  - HubDrive (`hubdrive.*`) -> unwraps HubCloud / Pixeldrain / GDFlix mirrors
  - GreenMotors / GadgetsWeb / HBLinks -> Base64/ROT13 redirect decoding
  - 4KHDHub (`4khdhub.*`) -> parallel quality-card server resolution
  - Pixeldrain (`pixeldrain.{dev,net,com}`) -> host-preserving API + HTTP 451 takedown check
  - VidBox (`vidbox.*`) -> parallel Flux & Crate iframe server extraction
  - GDFlix / FilePress / VCloud / FastDL -> multi-server button extraction
"""
from __future__ import annotations

import asyncio
import base64
import codecs
import html as html_lib
import json
import re
from typing import Any, Optional
from urllib.parse import urljoin, urlparse

import aiohttp

from utils import sanitize_filename

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)

HUBCLOUD_MIRRORS = (
    "hubcloud.mov",
    "hubcloud.one",
    "hubcloud.dad",
    "hubcloud.foo",
    "hubcloud.fans",
    "hubcloud.bz",
    "hubcloud.ink",
    "hubcloud.club",
)

_AD_NOISE = (
    "winexch.com",
    "t.me/",
    "telegram.me",
    "a-ads.com",
    "snvhost.com",
    "tinyurl.com",
    "google.com/search",
    "one.one.one.one",
    "hdhub4u.ms",
    "hdhub4u.download",
    "/drive/admin",
    "/login",
    "/register",
    "create an account",
    "how to download",
    "tutorial",
    "play4u.pages.dev",
    "popads",
    "exoclick",
    "doubleclick",
    "googletagmanager",
    "cloudflareinsights",
)

EMBED_PLAYER_HOSTS = (
    "embedo.cc",
    "vidcore.io",
    "vidup.to",
    "vidfast.vc",
    "vidfast.pro",
    "vidy.st",
    "vidnest.fun",
    "vidnext.pro",
    "vidrock.to",
    "vsembed.ru",
    "vidsrc.sh",
    "vidsrc-embed.",
    "vidlink.pro",
    "cinesrc.st",
    "stellarconductornexus.com",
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


def is_embed_player_host(url: str) -> bool:
    host = (urlparse(url).hostname or "").lower()
    if not host:
        return False
    return any(
        host == h or host.endswith(f".{h}") or (h.endswith(".") and h in host)
        for h in EMBED_PLAYER_HOSTS
    )


def can_handle_cloud_host(url: str) -> bool:
    host = (urlparse(url).hostname or "").lower()
    if not host:
        return False
    return any(
        (
            "hubcloud." in host or host == "gamerxyt.com",
            "hubdrive." in host,
            "greenmotors." in host or "gadgetsweb." in host or "hblinks." in host,
            "4khdhub." in host,
            is_pixeldrain_host(host),
            "vidbox." in host,
            "gdflix." in host or "filepress." in host or "vcloud." in host or "fastdl." in host,
        )
    )


def _strip_tags(raw: str) -> str:
    txt = re.sub(r"<[^>]+>", " ", raw or "")
    return re.sub(r"\s+", " ", html_lib.unescape(txt)).strip()


def _b64_decode_flex(raw: str) -> Optional[str]:
    cleaned = (raw or "").strip().replace("\n", "").replace("\r", "").replace("-", "+").replace("_", "/")
    if not cleaned:
        return None
    pad = (4 - (len(cleaned) % 4)) % 4
    try:
        return base64.b64decode(cleaned + ("=" * pad)).decode("utf-8", errors="ignore")
    except Exception:
        return None


def decode_greenmotors_url(html: str) -> Optional[str]:
    """Decode GreenMotors/GadgetsWeb `s('o', '<b64(b64(rot13(b64(json))))>')` payload."""
    m = re.search(r"""s\(\s*['"]o['"]\s*,\s*['"]([^'"]+)['"]""", html or "")
    if not m:
        return None
    s1 = _b64_decode_flex(m.group(1))
    if not s1:
        return None
    s2 = _b64_decode_flex(s1)
    if not s2:
        return None
    s3 = codecs.decode(s2, "rot_13")
    s4 = _b64_decode_flex(s3)
    if not s4:
        return None
    try:
        obj = json.loads(s4)
        o_field = str((obj or {}).get("o") or "").strip()
        if o_field.startswith(("http://", "https://")):
            return o_field
        dec = _b64_decode_flex(o_field)
        if dec and dec.strip().startswith(("http://", "https://")):
            return dec.strip()
    except Exception:
        pass
    s4_clean = s4.strip()
    return s4_clean if s4_clean.startswith(("http://", "https://")) else None


def _is_noise_link(href: str, label: str) -> bool:
    hl = (href or "").lower()
    ll = (label or "").lower()
    if not hl.startswith(("http://", "https://")):
        return True
    return any(tok in hl or tok in ll for tok in _AD_NOISE)


def parse_hubcloud_server_links(
    html: str, page_url: str, fallback_title: str = "HubCloud File"
) -> list[dict[str, Any]]:
    seen: set[str] = set()
    out: list[dict[str, Any]] = []
    for m in re.finditer(r"""<a\b[^>]*href=["']([^"']+)["'][^>]*>(.*?)</a>""", html or "", re.I | re.S):
        raw_href = html_lib.unescape(m.group(1)).strip()
        abs_href = urljoin(page_url, raw_href)
        label = _strip_tags(m.group(2))
        if _is_noise_link(abs_href, label):
            continue
        ll = label.lower()
        hl = abs_href.lower()
        is_btn = any(
            tok in ll
            for tok in ("download", "server", "fsl", "pixel", "buzz", "10gbps", "instant", "tbox", "zipdisk")
        ) or any(
            tok in hl
            for tok in (
                "r2.cloudflarestorage.com",
                "r2.dev",
                "workers.dev",
                "pixeldrain.",
                "hubcdn.",
                "fsl",
                "/drive/zd/",
            )
        )
        if not is_btn or abs_href in seen:
            continue
        seen.add(abs_href)
        clean_label = re.sub(r"^Download\s*", "", label, flags=re.I).strip().strip("[]") or fallback_title
        is_direct = not any(
            tok in hl for tok in ("/drive/zd/", "hubcloud.", "hubdrive.", "gdflix.", "pixeldrain.")
        )
        out.append({"label": clean_label, "url": abs_href, "is_direct": is_direct})

    def _rank(srv: dict[str, Any]) -> int:
        l = srv["label"].lower()
        u = srv["url"].lower()
        if "r2.cloudflarestorage.com" in u or "r2.dev" in u or "fsl" in l:
            return 100
        if "10gbps" in l or "instant" in l:
            return 90
        if "pixel" in l:
            return 85
        if "buzz" in l:
            return 80
        if srv["is_direct"]:
            return 70
        if "tbox" in l:
            return 40
        return 10

    return sorted(out, key=_rank, reverse=True)


def parse_4khdhub_cards(html: str, page_url: str) -> list[dict[str, Any]]:
    matches = list(
        re.finditer(r"""<div[^>]+class=["'][^"']*file-title[^"']*["'][^>]*>(.*?)</div>""", html or "", re.I | re.S)
    )
    cards: list[dict[str, Any]] = []
    for i, tm in enumerate(matches):
        raw_title = _strip_tags(tm.group(1))
        if not raw_title:
            continue
        block_start = tm.end()
        block_end = matches[i + 1].start() if i + 1 < len(matches) else min(len(html), block_start + 6000)
        block = html[block_start:block_end]

        seen: set[str] = set()
        links: list[tuple[str, str]] = []
        for lm in re.finditer(r"""<a\b[^>]*href=["']([^"']+)["'][^>]*>(.*?)</a>""", block, re.I | re.S):
            abs_href = urljoin(page_url, html_lib.unescape(lm.group(1)).strip())
            lbl = _strip_tags(lm.group(2)) or "Server"
            hl = abs_href.lower()
            if any(
                tok in hl
                for tok in (
                    "greenmotors.",
                    "gadgetsweb.",
                    "hblinks.",
                    "hubcloud.",
                    "hubdrive.",
                    "gdflix.",
                    "pixeldrain.",
                    "gofile.",
                )
            ) and abs_href not in seen:
                seen.add(abs_href)
                links.append((lbl, abs_href))
        if not links:
            continue

        up = raw_title.upper()
        res_m = re.search(r"\b(2160P|4K|1440P|1080P|720P|480P)\b", up)
        res = res_m.group(1) if res_m else ""
        if "DV" in up and "HDR" in up:
            codec = "DV HDR"
        elif "HDR" in up:
            codec = "HDR"
        elif "H.265" in up or "HEVC" in up:
            codec = "HEVC"
        elif "AV1" in up:
            codec = "AV1"
        elif "H.264" in up or "AVC" in up:
            codec = "H.264"
        else:
            codec = ""
        prefix = " ".join(p for p in (res, codec) if p) or raw_title[:40]
        folder = re.sub(r"\s+", " ", f"{prefix} · {raw_title[:36].rstrip('.')}".replace("/", " ").replace("\\", " ")).strip()
        cards.append({"file_title": raw_title, "quality_folder": folder, "links": links})
    return cards


def extract_vidbox_sources(html: str, page_url: str) -> list[dict[str, str]]:
    m = re.search(r"""data-sources='([^']+)'""", html or "", re.I)
    if not m:
        m = re.search(r'''data-sources="([^"]+)"''', html or "", re.I)
    if not m:
        return []
    raw_attr = html_lib.unescape(m.group(1))
    try:
        arr = json.loads(raw_attr)
    except Exception:
        return []
    out: list[dict[str, str]] = []
    for el in arr if isinstance(arr, list) else []:
        if not isinstance(el, dict):
            continue
        name = str(el.get("name") or "Server").strip() or "Server"
        raw_u = str(el.get("url") or "").strip()
        abs_u = urljoin(page_url, raw_u)
        if abs_u.startswith(("http://", "https://")):
            out.append({"name": name, "url": abs_u})
    return out


def extract_vidbox_inner_servers(iframe_html: str, source_name: str) -> list[dict[str, str]]:
    out: list[dict[str, str]] = []
    # Crate style: "u":["https://...","https://..."]
    list_m = re.search(r"""["']u["']\s*:\s*\[([^\]]+)\]""", iframe_html or "")
    if list_m:
        urls = [
            u.replace(r"\/", "/").replace(r"\u0026", "&")
            for u in re.findall(r'"(https?:[^"]+)"', list_m.group(1))
        ]
        labels = [lbl.strip() for lbl in re.findall(r"<b>([^<]{2,24})</b>", iframe_html or "")]
        for idx, u in enumerate(urls):
            host = (urlparse(u).hostname or f"server{idx + 1}").removeprefix("www.")
            lbl = labels[idx] if idx < len(labels) and labels[idx] else host
            out.append({"name": f"{lbl} ({host})", "url": u})
        if out:
            return out
    # Flux style: "u":"https://embedo.cc/..."
    single_m = re.search(r"""["']u["']\s*:\s*"(https?:[^"]+)""", iframe_html or "")
    if single_m:
        u = single_m.group(1).replace(r"\/", "/").replace(r"\u0026", "&")
        host = (urlparse(u).hostname or source_name).removeprefix("www.")
        out.append({"name": f"{source_name} ({host})", "url": u})
    return out


def _parse_human_size(text: str) -> Optional[int]:
    m = re.search(r"([\d.]+)\s*(TB|GB|MB|KB)", text or "", re.I)
    if not m:
        return None
    val = float(m.group(1))
    mult = {"TB": 1024**4, "GB": 1024**3, "MB": 1024**2, "KB": 1024}[m.group(2).upper()]
    size = int(val * mult)
    return size if size > 0 else None


def _parse_page_title(html: str, fallback: str) -> str:
    m = re.search(r"<title[^>]*>(.*?)</title>", html or "", re.I | re.S)
    if not m:
        return sanitize_filename(fallback)
    t = _strip_tags(m.group(1))
    t = re.sub(r"\s*[-|–]\s*HubCloud.*$", "", t, flags=re.I).strip()
    if not t or t.lower() in ("hubcloud", "just a moment..."):
        t = fallback
    return sanitize_filename(t, fallback)


async def _fetch_html(
    session: aiohttp.ClientSession,
    url: str,
    referer: Optional[str] = None,
    extra_headers: Optional[dict[str, str]] = None,
) -> tuple[int, str, str]:
    hdrs = {
        "User-Agent": USER_AGENT,
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "en-US,en;q=0.9",
        **(extra_headers or {}),
    }
    if referer:
        hdrs["Referer"] = referer
    async with session.get(url, headers=hdrs, allow_redirects=True) as resp:
        return resp.status, str(resp.url), await resp.text(errors="ignore")


async def _resolve_pixeldrain_checked(url: str, session: aiohttp.ClientSession) -> dict[str, Any]:
    parsed = urlparse(url)
    path = parsed.path
    hosts = list(dict.fromkeys([parsed.hostname or "pixeldrain.dev", "pixeldrain.dev", "pixeldrain.net", "pixeldrain.com"]))

    list_m = re.search(r"/l/([A-Za-z0-9_-]+)", path)
    if list_m:
        list_id = list_m.group(1)
        for pd_host in hosts:
            try:
                async with session.get(f"https://{pd_host}/api/list/{list_id}", headers={"User-Agent": USER_AGENT}) as r:
                    if r.status >= 400:
                        continue
                    data = await r.json(content_type=None)
                title = sanitize_filename(data.get("title") or f"Pixeldrain_{list_id}")
                files = []
                for fo in data.get("files") or []:
                    fid = fo.get("id")
                    if not fid:
                        continue
                    fn = sanitize_filename(fo.get("name") or f"file_{fid}")
                    files.append(
                        {
                            "id": str(fid),
                            "title": title if len(data.get("files") or []) == 1 else fn,
                            "filename": fn,
                            "url": f"https://{pd_host}/api/file/{fid}?download",
                            "filesize": int(fo["size"]) if fo.get("size") else None,
                            "thumbnail": f"https://{pd_host}/api/file/{fid}/thumbnail",
                            "request_headers": {"User-Agent": USER_AGENT, "Referer": f"https://{pd_host}/l/{list_id}"},
                            "is_direct": True,
                            "folder_path": title,
                        }
                    )
                if files:
                    return {"host": "pixeldrain", "page_url": url, "files": files, "collection_title": f"{title} ({len(files)} files)"}
            except Exception:
                continue
        raise ValueError("Could not load Pixeldrain list (it may be deleted or blocked).")

    file_m = re.search(r"/(?:u|api/file)/([A-Za-z0-9_-]+)", path)
    if not file_m:
        raise ValueError("Invalid Pixeldrain file link.")
    file_id = file_m.group(1)
    last_reason = ""
    for pd_host in hosts:
        dl_url = f"https://{pd_host}/api/file/{file_id}?download"
        hdrs = {"User-Agent": USER_AGENT, "Referer": f"https://{pd_host}/u/{file_id}"}
        try:
            async with session.get(dl_url, headers={**hdrs, "Range": "bytes=0-0"}, allow_redirects=True) as resp:
                code = resp.status
                if code in (403, 404, 410, 451):
                    txt = await resp.text(errors="ignore")
                    try:
                        last_reason = str((json.loads(txt) or {}).get("message") or txt[:140])
                    except Exception:
                        last_reason = txt[:140] or f"HTTP {code}"
                    continue
                if code in (200, 206):
                    cr = resp.headers.get("Content-Range") or ""
                    range_total = int(cr.split("/")[-1]) if "/" in cr and cr.split("/")[-1].strip().isdigit() else None
                    info = None
                    try:
                        async with session.get(f"https://{pd_host}/api/file/{file_id}/info", headers={"User-Agent": USER_AGENT}) as ir:
                            if ir.status < 400:
                                info = await ir.json(content_type=None)
                    except Exception:
                        info = None
                    fn = sanitize_filename((info or {}).get("name") or f"pixeldrain_{file_id}")
                    sz = (info or {}).get("size") or range_total
                    return {
                        "host": "pixeldrain",
                        "page_url": url,
                        "files": [
                            {
                                "id": file_id,
                                "title": fn.rsplit(".", 1)[0] if "." in fn else fn,
                                "filename": fn,
                                "url": dl_url,
                                "filesize": int(sz) if sz else None,
                                "thumbnail": f"https://{pd_host}/api/file/{file_id}/thumbnail",
                                "request_headers": hdrs,
                                "is_direct": True,
                            }
                        ],
                    }
        except Exception:
            continue
    raise ValueError(
        f"Pixeldrain unavailable: {last_reason}" if last_reason else "Could not connect to Pixeldrain mirrors right now."
    )


async def _resolve_hubcloud(
    url: str,
    session: aiohttp.ClientSession,
    folder_label: str = "",
    custom_filename: Optional[str] = None,
) -> dict[str, Any]:
    parsed = urlparse(url)
    path_q = parsed.path + (f"?{parsed.query}" if parsed.query else "")
    is_gamerxyt = (parsed.hostname or "").lower() == "gamerxyt.com"
    candidates = [url] if is_gamerxyt else list(dict.fromkeys([url] + [f"https://{m}{path_q}" for m in HUBCLOUD_MIRRORS]))

    code, final_url, body = 0, url, ""
    for cand in candidates[:4]:
        try:
            code, final_url, body = await _fetch_html(cand, referer="https://hubcloud.mov/" if is_gamerxyt else None)
        except Exception:
            continue
        low = body.lower()
        if code in (403, 404, 410) and any(t in low for t in ("expired", "deleted", "not found")):
            raise ValueError("This HubCloud file has expired or was deleted.")
        if 200 <= code < 300 and len(body) > 500:
            break

    low = body.lower()
    if code in (403, 404, 410) and any(t in low for t in ("expired", "deleted", "not found")):
        raise ValueError("This HubCloud file has expired or was deleted.")
    if not body or code >= 400:
        raise ValueError(f"HubCloud returned HTTP {code} — the file may be expired or unavailable.")
    if "just a moment" in low and "cf-challenge" in low:
        raise ValueError("HubCloud is gated by a browser security check — please open it in your browser.")

    file_title = sanitize_filename(custom_filename) if custom_filename else _parse_page_title(body, "hubcloud_file")
    server_html, server_page_url = body, final_url
    if not is_gamerxyt:
        gen_m = (
            re.search(r"""var\s+url\s*=\s*['"]([^'"]+)['"]""", body, re.I)
            or re.search(r"""window\.location(?:\.href)?\s*=\s*['"]([^'"]+)['"]""", body, re.I)
            or re.search(r"""<a[^>]+href=["'](https?://gamerxyt\.com/[^"']+)["']""", body, re.I)
            or re.search(r"""<a[^>]+href=["']([^"']+)["'][^>]*>[^<]*Generate Direct""", body, re.I)
        )
        if gen_m:
            gen_url = urljoin(final_url, html_lib.unescape(gen_m.group(1)))
            try:
                g_code, g_url, g_body = await _fetch_html(gen_url, referer=final_url)
                if 200 <= g_code < 300 and len(g_body) > 200:
                    server_page_url, server_html = g_url, g_body
            except Exception:
                pass

    servers = parse_hubcloud_server_links(server_html, server_page_url, file_title)
    if not servers:
        raise ValueError("No downloadable server links found on this HubCloud page.")

    size_m = re.search(r"""id=["']size["'][^>]*>([^<]+)<""", body + "\n" + server_html, re.I)
    filesize = _parse_human_size(size_m.group(1)) if size_m else None

    files = []
    for idx, srv in enumerate(servers):
        fname = f"{srv['label']} - {file_title}" if "." in file_title else f"{srv['label']} - {file_title}.mkv"
        files.append(
            {
                "id": f"hc_{idx}_{abs(hash(srv['url'])) % 100000}",
                "title": f"{srv['label']} · {file_title.rsplit('.', 1)[0]}",
                "filename": sanitize_filename(fname),
                "url": srv["url"],
                "filesize": filesize,
                "request_headers": {"Referer": server_page_url, "User-Agent": USER_AGENT},
                "is_direct": srv["is_direct"],
                "folder_path": folder_label or "Available Servers",
            }
        )
    return {
        "host": "hubcloud",
        "page_url": url,
        "files": files,
        "collection_title": f"{file_title.rsplit('.', 1)[0]} ({len(files)} servers)" if len(files) > 1 else file_title.rsplit(".", 1)[0],
    }


async def _resolve_generic_cloud_servers(
    url: str,
    extractor_name: str,
    session: aiohttp.ClientSession,
    preloaded_html: Optional[str] = None,
    preloaded_url: Optional[str] = None,
) -> dict[str, Any]:
    if preloaded_html is not None and preloaded_url is not None:
        code, final_url, html = 200, preloaded_url, preloaded_html
    else:
        code, final_url, html = await _fetch_html(url)
    if code >= 400 or not html:
        raise ValueError(f"{extractor_name} returned HTTP {code}.")
    file_title = _parse_page_title(html, f"{extractor_name}_file")
    servers = parse_hubcloud_server_links(html, final_url, file_title)
    if not servers:
        raise ValueError(f"No downloadable server links found on this {extractor_name} page.")
    files = [
        {
            "id": f"{extractor_name}_{idx}",
            "title": f"{srv['label']} - {file_title}",
            "filename": sanitize_filename(f"{srv['label']} - {file_title}"),
            "url": srv["url"],
            "request_headers": {"Referer": final_url, "User-Agent": USER_AGENT},
            "is_direct": srv["is_direct"],
            "folder_path": "Available Servers",
        }
        for idx, srv in enumerate(servers)
    ]
    return {"host": extractor_name, "page_url": url, "files": files}


async def _resolve_hubdrive(
    url: str,
    session: aiohttp.ClientSession,
    folder_label: str = "",
    custom_filename: Optional[str] = None,
) -> dict[str, Any]:
    code, final_url, html = await _fetch_html(url)
    if code >= 400 or not html:
        raise ValueError(f"HubDrive returned HTTP {code} — link may be expired or unavailable.")
    hc_m = re.search(r"""href=["'](https?://[^"']*hubcloud\.[^"']+)["']""", html, re.I)
    if hc_m:
        res = await _resolve_hubcloud(html_lib.unescape(hc_m.group(1)), session, folder_label, custom_filename)
        res["page_url"] = url
        return res
    pd_m = re.search(r"""href=["'](https?://[^"']*pixeldrain\.[^"']+)["']""", html, re.I)
    if pd_m:
        res = await _resolve_pixeldrain_checked(html_lib.unescape(pd_m.group(1)), session)
        res["page_url"] = url
        return res
    gd_m = re.search(r"""href=["'](https?://[^"']*gdflix\.[^"']+)["']""", html, re.I)
    if gd_m:
        res = await _resolve_generic_cloud_servers(html_lib.unescape(gd_m.group(1)), "gdflix", session)
        res["page_url"] = url
        return res
    return await _resolve_generic_cloud_servers(url, "hubdrive", session, html, final_url)


async def _resolve_redirector_chain(
    url: str,
    session: aiohttp.ClientSession,
    referer: Optional[str] = None,
    folder_label: str = "",
    custom_filename: Optional[str] = None,
) -> dict[str, Any]:
    code, final_url, html = await _fetch_html(url, referer=referer)
    if code >= 400 or not html:
        raise ValueError(f"Redirect link returned HTTP {code}.")
    decoded = decode_greenmotors_url(html)
    if not decoded:
        am = re.search(r"""<a[^>]+href=["'](https?://[^"']*(?:hubcloud|hubdrive|gdflix|pixeldrain)[^"']*)["']""", html, re.I)
        if am:
            decoded = html_lib.unescape(am.group(1))
    if not decoded:
        mm = re.search(r"""<meta[^>]+http-equiv=["']refresh["'][^>]+content=["'][^"']*url=([^"';\s]+)""", html, re.I)
        if mm:
            decoded = html_lib.unescape(mm.group(1))
    if not decoded:
        raise ValueError("Could not unwrap redirect link.")
    decoded = urljoin(final_url, decoded)
    dl = decoded.lower()
    if "hubcloud." in dl:
        res = await _resolve_hubcloud(decoded, session, folder_label, custom_filename)
        res["page_url"] = url
        return res
    if "hubdrive." in dl:
        res = await _resolve_hubdrive(decoded, session, folder_label, custom_filename)
        res["page_url"] = url
        return res
    if "pixeldrain." in dl:
        res = await _resolve_pixeldrain_checked(decoded, session)
        res["page_url"] = url
        return res
    if "gdflix." in dl:
        res = await _resolve_generic_cloud_servers(decoded, "gdflix", session)
        res["page_url"] = url
        return res
    return {
        "host": urlparse(decoded).hostname or "redirect",
        "page_url": url,
        "files": [
            {
                "id": f"redir_{abs(hash(decoded)) % 100000}",
                "title": sanitize_filename(custom_filename or urlparse(decoded).path.rsplit("/", 1)[-1] or "download"),
                "filename": sanitize_filename(custom_filename or urlparse(decoded).path.rsplit("/", 1)[-1] or "download"),
                "url": decoded,
                "request_headers": {"Referer": final_url, "User-Agent": USER_AGENT},
                "is_direct": True,
                "folder_path": folder_label,
            }
        ],
    }


async def _resolve_4khdhub(url: str, session: aiohttp.ClientSession) -> dict[str, Any]:
    code, final_url, html = await _fetch_html(url)
    if code >= 400 or not html:
        raise ValueError(f"4KHDHub returned HTTP {code}.")
    tm = re.search(r"<title[^>]*>(.*?)</title>", html, re.I | re.S)
    page_title = re.sub(r"\s*[-|–]\s*4K-?HDHub.*$", "", _strip_tags(tm.group(1)), flags=re.I).strip() if tm else "4KHDHub"
    cards = parse_4khdhub_cards(html, final_url)
    if not cards:
        raise ValueError("No download qualities or servers found on this 4KHDHub page.")

    async def _resolve_card(card: dict[str, Any]) -> list[dict[str, Any]]:
        def _link_prio(pair: tuple[str, str]) -> int:
            ll, ul = pair[0].lower(), pair[1].lower()
            if "hubcloud" in ll or "hubcloud." in ul:
                return 100
            if "greenmotors." in ul:
                return 90
            if "hubdrive" in ll or "hubdrive." in ul:
                return 80
            return 50

        ordered = sorted(card["links"], key=_link_prio, reverse=True)
        for _, link_url in ordered[:2]:
            try:
                ll = link_url.lower()
                if any(h in ll for h in ("greenmotors.", "gadgetsweb.", "hblinks.")):
                    res = await _resolve_redirector_chain(link_url, session, final_url, card["quality_folder"], card["file_title"])
                elif "hubcloud." in ll:
                    res = await _resolve_hubcloud(link_url, session, card["quality_folder"], card["file_title"])
                elif "hubdrive." in ll:
                    res = await _resolve_hubdrive(link_url, session, card["quality_folder"], card["file_title"])
                elif "pixeldrain." in ll:
                    res = await _resolve_pixeldrain_checked(link_url, session)
                else:
                    continue
                if res.get("files"):
                    return [{**f, "folder_path": card["quality_folder"]} for f in res["files"]]
            except Exception:
                continue
        return []

    batches = await asyncio.gather(*(_resolve_card(c) for c in cards[:6]))
    all_files = [item for batch in batches for item in batch]
    if not all_files:
        raise ValueError("All cloud links on this 4KHDHub page are expired or blocked.")
    folder_count = len({f.get("folder_path", "") for f in all_files})
    return {
        "host": "4khdhub",
        "page_url": url,
        "files": all_files,
        "collection_title": f"{page_title} ({folder_count} qualities · {len(all_files)} servers)",
    }


async def _resolve_vidbox(url: str, session: aiohttp.ClientSession) -> dict[str, Any]:
    code, final_url, html = await _fetch_html(url)
    if code >= 400 or not html:
        raise ValueError(f"VidBox returned HTTP {code}.")
    tm = re.search(r"<title[^>]*>(.*?)</title>", html, re.I | re.S)
    title = _strip_tags(tm.group(1)) if tm else "VidBox Stream"
    title = re.sub(r"^Watch\s+", "", title, flags=re.I)
    title = re.sub(r"\s+Online Free.*$", "", title, flags=re.I).strip() or "VidBox Stream"

    sources = extract_vidbox_sources(html, final_url)
    if not sources:
        raise ValueError("No streaming servers found on this VidBox page.")

    async def _fetch_source(src: dict[str, str]) -> list[tuple[dict[str, str], str]]:
        try:
            ic, iu, ih = await _fetch_html(
                src["url"],
                referer=final_url,
                extra_headers={
                    "Sec-Fetch-Dest": "iframe",
                    "Sec-Fetch-Mode": "navigate",
                    "Sec-Fetch-Site": "same-origin",
                },
            )
            if not (200 <= ic < 300):
                return []
            return [(srv, iu) for srv in extract_vidbox_inner_servers(ih, src["name"])]
        except Exception:
            return []

    batches = await asyncio.gather(*(_fetch_source(s) for s in sources))
    seen: set[str] = set()
    files: list[dict[str, Any]] = []
    for batch in batches:
        for srv, iframe_origin in batch:
            if srv["url"] in seen:
                continue
            seen.add(srv["url"])
            files.append(
                {
                    "id": f"vb_{len(files)}_{abs(hash(srv['url'])) % 100000}",
                    "title": f"{srv['name']} · {title}",
                    "filename": f"{srv['name']} · {title}",
                    "url": srv["url"],
                    "request_headers": {"Referer": iframe_origin, "User-Agent": USER_AGENT},
                    "is_direct": False,
                    "stream_kind": "media",
                    "folder_path": "Streaming Servers",
                }
            )
    if not files:
        raise ValueError("VidBox servers did not return playable player URLs.")
    return {
        "host": "vidbox",
        "page_url": url,
        "files": files,
        "collection_title": f"{title} ({len(files)} servers)",
    }


async def resolve_cloud_host(url: str) -> Optional[dict[str, Any]]:
    """Resolve HubCloud, HubDrive, 4KHDHub, GreenMotors, Pixeldrain, VidBox, GDFlix, FilePress."""
    if not can_handle_cloud_host(url):
        return None
    parsed = urlparse(url)
    host = (parsed.hostname or "").lower()
    lower = url.lower()
    timeout = aiohttp.ClientTimeout(total=22, connect=10)
    connector = aiohttp.TCPConnector(limit=24, limit_per_host=12)
    async with aiohttp.ClientSession(timeout=timeout, connector=connector) as session:
        if is_pixeldrain_host(host) and any(tok in lower for tok in ("/l/", "/u/", "/api/file/")):
            return await _resolve_pixeldrain_checked(url, session)
        if "4khdhub." in host:
            return await _resolve_4khdhub(url, session)
        if "hubcloud." in host or host == "gamerxyt.com":
            return await _resolve_hubcloud(url, session)
        if "hubdrive." in host:
            return await _resolve_hubdrive(url, session)
        if any(h in host for h in ("greenmotors.", "gadgetsweb.", "hblinks.")):
            return await _resolve_redirector_chain(url, session)
        if "vidbox." in host:
            return await _resolve_vidbox(url, session)
        if any(h in host for h in ("gdflix.", "filepress.", "vcloud.", "fastdl.")):
            return await _resolve_generic_cloud_servers(url, host.split(".", 1)[0], session)
    return None
