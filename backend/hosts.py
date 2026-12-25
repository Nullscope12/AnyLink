from __future__ import annotations

import asyncio
import hashlib
import html as html_lib
import json
import random
import re
import time
from pathlib import Path
from typing import Any, Optional
from urllib.parse import parse_qs, unquote, urlencode, urljoin, urlparse

import aiohttp

from logic import (
    CAPTCHA_MARKERS,
    CaptchaBlockedError,
    HAS_CURL_CFFI,
    extract_clean_page_title,
    extract_embed_candidates_advanced,
)

if HAS_CURL_CFFI:
    from curl_cffi.requests import AsyncSession as CurlAsyncSession  # type: ignore
else:
    CurlAsyncSession = None  # type: ignore

from utils import (
    extract_filename_from_headers,
    is_html_content_type,
    render_dom_with_browser,
    sanitize_filename,
    sniff_media_with_browser,
)

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)

TERABOX_HOSTS = (
    "terabox.com",
    "1024terabox.com",
    "1024-terabox.com",
    "1024tera.com",
    "dm.1024tera.com",
    "teraboxapp.com",
    "terabox.app",
    "terabox.fun",
    "terabox1.com",
    "freeterabox.com",
    "mirrobox.com",
    "nephobox.com",
    "4funbox.com",
    "4funbox.co",
    "teraboxlink.com",
    "terasharelink.com",
    "terasharefile.com",
    "terafileshare.com",
    "teraboxshare.com",
    "teraboxsharefile.com",
    "teraboxfileshare.com",
    "teraboxurl.com",
    "teraboxurl1.com",
    "terashare.app",
    "momerybox.com",
    "tibibox.com",
    "dubox.com",
)

TERABOX_QUALITY_LADDER = (
    "M3U8_AUTO_1080",
    "M3U8_AUTO_720",
    "M3U8_AUTO_480",
    "M3U8_AUTO_360",
    "M3U8_720P",
    "M3U8_480P",
    "M3U8_360P",
)

DISKWALA_HOSTS = (
    "diskwala.com",
    "www.diskwala.com",
)


XFILESHARING_HOSTS = (
    "prefiles.com",
    "up-4ever.net",
    "up-4ever.org",
    "up4ever.download",
    "fileblade.com",
)

FILECR_HOSTS = (
    "s2-download.xyz",
    "filecr.com",
)


class _SmartHttpResponse:
    def __init__(self, status: int, url: str, headers: dict[str, str], body: bytes) -> None:
        self.status = status
        self.url = url
        self.headers = headers
        self._body = body

    @property
    def content_type(self) -> str:
        for k, v in self.headers.items():
            if k.lower() == "content-type":
                return v.split(";", 1)[0].strip().lower()
        return ""

    def header(self, name: str, default: str = "") -> str:
        nl = name.lower()
        for k, v in self.headers.items():
            if k.lower() == nl:
                return v
        return default

    def text(self) -> str:
        return self._body.decode("utf-8", errors="ignore")

    def json(self) -> Any:
        return json.loads(self._body.decode("utf-8", errors="replace"))


class _SmartHttpSession:
    """Cookie-persistent HTTP session using Chrome TLS (curl_cffi) with aiohttp fallback."""

    def __init__(
        self,
        headers: Optional[dict[str, str]] = None,
        prefer_curl: bool = True,
        timeout_s: int = 20,
    ) -> None:
        self.base_headers = {"User-Agent": USER_AGENT, **(headers or {})}
        self.prefer_curl = bool(prefer_curl and HAS_CURL_CFFI and CurlAsyncSession is not None)
        self.timeout_s = timeout_s
        self._aio_jar = aiohttp.CookieJar(unsafe=True)
        self._aio: Optional[aiohttp.ClientSession] = None
        self._curl: Any = None
        self.cookies_dict: dict[str, str] = {}

    async def __aenter__(self) -> "_SmartHttpSession":
        if self.prefer_curl:
            self._curl = CurlAsyncSession(impersonate="chrome", timeout=self.timeout_s)
            await self._curl.__aenter__()
        else:
            self._aio = aiohttp.ClientSession(
                timeout=aiohttp.ClientTimeout(total=self.timeout_s, connect=10),
                headers=self.base_headers,
                cookie_jar=self._aio_jar,
            )
        return self

    async def __aexit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        if self._curl is not None:
            await self._curl.__aexit__(exc_type, exc, tb)
        if self._aio is not None:
            await self._aio.close()

    def _capture_cookies(self, resp_headers: dict[str, str], target_url: str) -> None:
        for k, v in resp_headers.items():
            if k.lower() == "set-cookie" and "=" in v:
                pair = v.split(";", 1)[0].strip()
                if "=" in pair:
                    ck, cv = pair.split("=", 1)
                    self.cookies_dict[ck.strip()] = cv.strip()
        if self._aio is not None:
            for c in self._aio_jar.filter_cookies(target_url).values():
                self.cookies_dict[c.key] = c.value
        if self._curl is not None:
            try:
                for ck, cv in self._curl.cookies.items():
                    self.cookies_dict[str(ck)] = str(cv)
            except Exception:
                pass

    def build_cookie_header(self, url: str) -> str:
        merged = dict(self.cookies_dict)
        if self._aio is not None:
            for k, c in self._aio_jar.filter_cookies(url).items():
                merged[k] = c.value
        return "; ".join(f"{k}={v}" for k, v in merged.items() if v)

    async def request(
        self,
        method: str,
        url: str,
        *,
        params: Optional[dict[str, Any]] = None,
        data: Optional[dict[str, Any]] = None,
        headers: Optional[dict[str, str]] = None,
        allow_redirects: bool = True,
        read_body: bool = True,
    ) -> _SmartHttpResponse:
        req_hdrs = {**self.base_headers, **(headers or {})}
        if self._curl is not None:
            r = await self._curl.request(
                method,
                url,
                params=params,
                data=data,
                headers=req_hdrs,
                allow_redirects=allow_redirects,
                timeout=self.timeout_s,
            )
            hdrs = {str(k): str(v) for k, v in r.headers.items()}
            body = bytes(r.content) if read_body else b""
            self._capture_cookies(hdrs, str(r.url))
            return _SmartHttpResponse(int(r.status_code), str(r.url), hdrs, body)

        assert self._aio is not None
        async with self._aio.request(
            method,
            url,
            params=params,
            data=data,
            headers=req_hdrs,
            allow_redirects=allow_redirects,
        ) as resp:
            hdrs = {str(k): str(v) for k, v in resp.headers.items()}
            body = await resp.read() if read_body else b""
            self._capture_cookies(hdrs, str(resp.url))
            return _SmartHttpResponse(resp.status, str(resp.url), hdrs, body)


def is_terabox_url(url: str) -> bool:
    host = (urlparse(url).hostname or "").lower()
    return any(host == d or host.endswith(f".{d}") for d in TERABOX_HOSTS)


def _extract_terabox_surl(url: str) -> Optional[str]:
    parsed = urlparse(url)
    m = re.search(r"/s/([A-Za-z0-9_-]+)", parsed.path)
    if m:
        return m.group(1)
    qs = parse_qs(parsed.query)
    if qs.get("surl"):
        return qs["surl"][0]
    m2 = re.match(r"^/([A-Za-z0-9_-]{12,})/?$", parsed.path)
    if m2:
        return m2.group(1)
    return None


def build_terabox_streaming_url(
    origin: str,
    shareid: Any,
    uk: Any,
    sign: str,
    timestamp: Any,
    fs_id: Any,
    quality: str,
) -> str:
    return f"{origin}/share/streaming?" + urlencode(
        {
            "uk": str(uk),
            "shareid": str(shareid),
            "type": quality,
            "fid": str(fs_id),
            "sign": sign,
            "timestamp": str(timestamp),
            "jsToken": "",
            "esl": "1",
            "isplayer": "1",
            "ehps": "1",
            "clienttype": "0",
            "app_id": "250528",
            "web": "1",
            "channel": "dubox",
            "dp-logid": str(random.randint(400_000_000_000_000_000, 999_999_999_999_999_999)),
        }
    )


def _extract_terabox_tokens(body: str) -> tuple[str, str, dict[str, str]]:
    js_token = ""
    candidates = [body]
    try:
        u1 = unquote(body)
        candidates.append(u1)
        candidates.append(unquote(u1))
    except Exception:
        pass
    try:
        candidates.append(
            re.sub(r"\\x([0-9a-fA-F]{2})", lambda m: chr(int(m.group(1), 16)), body)
        )
    except Exception:
        pass

    for txt in candidates:
        if js_token:
            break
        for pat in (
            r'fn\("([A-Za-z0-9_-]{16,})"\)',
            r"fn\('([A-Za-z0-9_-]{16,})'\)",
            r'window\.jsToken\s*=\s*["\']([A-Za-z0-9_-]{16,})["\']',
            r'jsToken["\']?\s*[:=]\s*["\']([A-Za-z0-9_-]{16,})["\']',
        ):
            m = re.search(pat, txt)
            if m:
                js_token = m.group(1)
                break

    logid = ""
    for pat in (
        r'dp-logid=([0-9]+)',
        r'"dp-logid"\s*:\s*"([0-9]+)"',
        r'"logid"\s*:\s*"?([0-9]+)"?',
    ):
        m = re.search(pat, body)
        if m:
            logid = m.group(1)
            break
    if not logid:
        logid = str(random.randint(10**16, 10**17 - 1))

    yun_meta: dict[str, str] = {}
    for key in ("sign", "timestamp", "shareid", "uk"):
        m = re.search(rf'["\']?{key}["\']?\s*[:=]\s*["\']?([A-Za-z0-9_-]+)["\']?', body)
        if m and m.group(1) not in ("undefined", "null", ""):
            yun_meta[key] = m.group(1)

    return js_token, logid, yun_meta


async def resolve_terabox(
    url: str,
    ndus_cookie: Optional[str] = None,
    base_url_override: Optional[str] = None,
) -> dict[str, Any]:
    """Resolve TeraBox public share links directly via TeraBox's share endpoints."""
    headers = {
        "User-Agent": USER_AGENT,
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "en-US,en;q=0.9",
    }
    clean_ndus = ""
    if ndus_cookie:
        clean_ndus = ndus_cookie.strip()
        if clean_ndus.lower().startswith("ndus="):
            clean_ndus = clean_ndus.split("=", 1)[1]
        if clean_ndus:
            headers["Cookie"] = f"ndus={clean_ndus}; lang=en"

    prefer_curl = not bool(base_url_override or (urlparse(url).hostname or "") in ("127.0.0.1", "localhost"))
    async with _SmartHttpSession(headers=headers, prefer_curl=prefer_curl, timeout_s=10) as session:
        try:
            resp = await session.request("GET", url, allow_redirects=True)
            if resp.status >= 400:
                if any(m in resp.text().lower() for m in CAPTCHA_MARKERS):
                    raise CaptchaBlockedError(
                        "TeraBox triggered a CAPTCHA / Cloudflare challenge. Open the link in your browser once or provide your session 'ndus' cookie in Settings."
                    )
                final_url = url
                body = ""
            else:
                final_url = resp.url
                body = resp.text()
        except CaptchaBlockedError:
            raise
        except Exception:
            final_url = url
            body = ""

        parsed = urlparse(final_url)
        origin = base_url_override or f"{parsed.scheme}://{parsed.netloc}"
        surl = _extract_terabox_surl(final_url) or _extract_terabox_surl(url)
        if not surl and body:
            emb_m = re.search(
                r'(?:surl=|/s/)([A-Za-z0-9_-]{8,})',
                body,
            )
            if emb_m:
                surl = emb_m.group(1)
        if not surl:
            raise ValueError("Could not extract TeraBox share ID (surl) from link")

        js_token, logid, yun_meta = _extract_terabox_tokens(body)
        dead_initial_origin = not body and not base_url_override
        mirror_origins = (
            [origin]
            if base_url_override
            else list(
                dict.fromkeys(
                    ([] if dead_initial_origin else [origin])
                    + [
                        "https://dm.1024tera.com",
                        "https://www.1024terabox.com",
                        "https://www.terabox.app",
                    ]
                )
            )
        )
        if dead_initial_origin:
            origin = mirror_origins[0]
            final_url = f"{origin}/s/{surl}"
        # Fallback: /wap/share/filelist?surl=...&clearCache=1 (and mirror origins) often exposes clean jsToken even when desktop share page strips it or blocks
        if not js_token or not body:
            wap_short = surl[1:] if (surl.startswith("1") and len(surl) > 8) else surl
            for w_orig in mirror_origins:
                try:
                    wr = await session.request(
                        "GET",
                        f"{w_orig}/wap/share/filelist",
                        params={"surl": wap_short, "clearCache": "1"},
                        headers={"Referer": final_url},
                        allow_redirects=True,
                    )
                    if wr.status < 400:
                        wt, wlog, wym = _extract_terabox_tokens(wr.text())
                        if wt or (not body and wr.text()):
                            if wt:
                                js_token = wt
                            logid = wlog or logid
                            for k, v in wym.items():
                                yun_meta.setdefault(k, v)
                            if not body and not base_url_override:
                                origin = w_orig
                                final_url = wr.url
                            if js_token:
                                break
                except Exception:
                    continue

        api_headers = {
            "Referer": final_url,
            "Origin": origin,
            "X-Requested-With": "XMLHttpRequest",
            "Accept": "application/json, text/plain, */*",
        }

        surl_variants = [surl]
        if surl.startswith("1") and len(surl) > 8:
            surl_variants.append(surl[1:])
        elif not surl.startswith("1"):
            surl_variants.append(f"1{surl}")

        items: list[dict[str, Any]] = []
        last_errno = None
        last_errmsg = ""
        tpl_sign = yun_meta.get("sign", "")
        tpl_timestamp = yun_meta.get("timestamp", "")
        tpl_uk = yun_meta.get("uk", "")
        tpl_shareid = yun_meta.get("shareid", "")

        async def fetch_dir(
            target_origin: str, short_key: str, dir_path: str = "", root: str = "1"
        ) -> dict[str, Any]:
            params = {
                "app_id": "250528",
                "web": "1",
                "channel": "dubox",
                "clienttype": "0",
                "shorturl": short_key,
                "root": root,
                "page": "1",
                "num": "100",
                "dp-logid": logid,
            }
            if js_token:
                params["jsToken"] = js_token
            if dir_path:
                params["dir"] = dir_path
            r = await session.request(
                "GET",
                f"{target_origin}/share/list",
                params=params,
                headers={**api_headers, "Origin": target_origin},
            )
            return r.json()

        for cand_orig in mirror_origins:
            for sk in surl_variants:
                try:
                    data = await fetch_dir(cand_orig, sk, root="1")
                except Exception:
                    data = {}
                errno = data.get("errno")
                if errno == 0 and data.get("list"):
                    if not base_url_override:
                        origin = cand_orig
                        if not body:
                            final_url = f"{cand_orig}/s/{surl}"
                            api_headers["Referer"] = final_url
                    tpl_sign = tpl_sign or str(data.get("sign") or "")
                    tpl_timestamp = tpl_timestamp or str(data.get("timestamp") or "")
                    tpl_uk = tpl_uk or str(data.get("uk") or "")
                    tpl_shareid = tpl_shareid or str(data.get("share_id") or data.get("shareid") or "")
                    for entry in data["list"]:
                        if str(entry.get("isdir", 0)) == "1" and entry.get("path"):
                            try:
                                sub = await fetch_dir(cand_orig, sk, dir_path=entry["path"], root="0")
                                if sub.get("errno") == 0 and sub.get("list"):
                                    items.extend(
                                        f for f in sub["list"] if str(f.get("isdir", 0)) == "0"
                                    )
                            except Exception:
                                pass
                        else:
                            items.append(entry)
                    if items:
                        break
                last_errno = errno
                last_errmsg = str(data.get("errmsg") or "")
            if items:
                break

        # Fetch /share/tplconfig for fresh sign/timestamp/uk/shareid
        for sk in surl_variants:
            if tpl_sign and tpl_timestamp and tpl_uk and tpl_shareid:
                break
            try:
                t_params: dict[str, Any] = {
                    "app_id": "250528",
                    "shorturl": sk,
                    "web": "1",
                    "channel": "dubox",
                    "clienttype": "0",
                    "dp-logid": logid,
                }
                if js_token:
                    t_params["jsToken"] = js_token
                tr = await session.request(
                    "GET", f"{origin}/share/tplconfig", params=t_params, headers=api_headers
                )
                if tr.status < 400:
                    tdata = tr.json()
                    tinfo = tdata.get("data") or tdata
                    tpl_sign = tpl_sign or str(tinfo.get("sign") or "")
                    tpl_timestamp = tpl_timestamp or str(tinfo.get("timestamp") or "")
                    tpl_uk = tpl_uk or str(tinfo.get("uk") or "")
                    tpl_shareid = tpl_shareid or str(tinfo.get("shareid") or tinfo.get("share_id") or "")
            except Exception:
                pass

        # Fallback or token enrichment via /api/shorturlinfo (also provides sign/timestamp!)
        if not items or not (tpl_sign and tpl_timestamp and tpl_shareid and tpl_uk):
            for i_orig in mirror_origins:
                for sk in surl_variants:
                    try:
                        info_params: dict[str, Any] = {
                            "app_id": "250528",
                            "shorturl": sk,
                            "root": "1",
                            "web": "1",
                            "channel": "dubox",
                            "clienttype": "0",
                            "t": str(int(time.time())),
                            "dp-logid": logid,
                        }
                        if js_token:
                            info_params["jsToken"] = js_token
                        r2 = await session.request(
                            "GET",
                            f"{i_orig}/api/shorturlinfo",
                            params=info_params,
                            headers={**api_headers, "Origin": i_orig},
                        )
                        if r2.status >= 400:
                            continue
                        d2 = r2.json()
                        if d2.get("errno") == 0:
                            if not base_url_override:
                                origin = i_orig
                            tpl_sign = tpl_sign or str(d2.get("sign") or "")
                            tpl_timestamp = tpl_timestamp or str(d2.get("timestamp") or "")
                            tpl_uk = tpl_uk or str(d2.get("uk") or "")
                            tpl_shareid = tpl_shareid or str(d2.get("shareid") or d2.get("share_id") or "")
                            if not items and d2.get("list"):
                                items.extend(
                                    f for f in d2["list"] if str(f.get("isdir", 0)) == "0"
                                )
                            if items and tpl_sign and tpl_timestamp:
                                break
                        else:
                            last_errno = d2.get("errno")
                    except Exception:
                        pass
                if items and tpl_sign and tpl_timestamp:
                    break

        # Upgrade via /share/download with sign/timestamp & optional randsk/sekey -> full-file dlink (not 30s/60s preview)
        randsk_val = ""
        for ck_k, ck_v in session.cookies_dict.items():
            if ck_k.lower() == "randsk" and ck_v:
                randsk_val = unquote(ck_v)
                break
        if not randsk_val:
            qs_init = parse_qs(urlparse(final_url).query)
            if qs_init.get("randsk"):
                randsk_val = unquote(qs_init["randsk"][0])

        if items and tpl_sign and tpl_timestamp and tpl_shareid and tpl_uk:
            for entry in items:
                fs_id = entry.get("fs_id")
                if not fs_id:
                    continue
                dl_params: dict[str, Any] = {
                    "app_id": "250528",
                    "web": "1",
                    "channel": "dubox",
                    "clienttype": "0",
                    "product": "share",
                    "jsToken": js_token,
                    "dp-logid": logid,
                    "primaryid": tpl_shareid,
                    "uk": tpl_uk,
                    "sign": tpl_sign,
                    "timestamp": tpl_timestamp,
                    "fid_list": f"[{fs_id}]",
                }
                if randsk_val:
                    dl_params["extra"] = json.dumps({"sekey": randsk_val}, separators=(",", ":"))
                got_dlink = False
                for dl_orig in mirror_origins:
                    for method in ("POST", "GET"):
                        try:
                            dr = await session.request(
                                method,
                                f"{dl_orig}/share/download",
                                params=dl_params,
                                data={"fid_list": f"[{fs_id}]"} if method == "POST" else None,
                                headers={**api_headers, "Origin": dl_orig},
                            )
                            ddata = dr.json()
                            if ddata.get("errno") == 0 and ddata.get("dlink"):
                                entry["dlink"] = ddata["dlink"]
                                origin = dl_orig
                                got_dlink = True
                                break
                            if ddata.get("list") and ddata["list"][0].get("dlink"):
                                entry["dlink"] = ddata["list"][0]["dlink"]
                                origin = dl_orig
                                got_dlink = True
                                break
                        except Exception:
                            continue
                    if got_dlink:
                        break

        if not items:
            hint = (
                "TeraBox requires a session cookie (ndus) or blocked anonymous access"
                if last_errno in (-6, 400141, 9019, 105, -1) or not clean_ndus
                else f"TeraBox API error {last_errno}: {last_errmsg}"
            )
            raise ValueError(
                f"{hint}. Paste your temporary TeraBox 'ndus' cookie in Settings (held in RAM only, cleared when AnyLink closes)."
            )

        req_headers: dict[str, str] = {
            "Referer": final_url,
            "User-Agent": USER_AGENT,
        }
        cookie_hdr = session.build_cookie_header(final_url)
        if clean_ndus and "ndus=" not in cookie_hdr:
            cookie_hdr = f"ndus={clean_ndus}; {cookie_hdr}" if cookie_hdr else f"ndus={clean_ndus}"
        if cookie_hdr:
            req_headers["Cookie"] = cookie_hdr

        resolved_files: list[dict[str, Any]] = []
        saw_preview_only = False
        for entry in items:
            dlink = entry.get("dlink") or ""
            fname = sanitize_filename(entry.get("server_filename") or "terabox_file")
            sz = entry.get("size")
            thumbs = entry.get("thumbs") or {}
            thumb = thumbs.get("url3") or thumbs.get("url2") or thumbs.get("url1")
            fs_id = entry.get("fs_id")

            # Use direct dlink only when it's NOT a 30s preview streaming link
            if dlink and "share/streaming" not in dlink.lower() and "m3u8_auto" not in dlink.lower():
                resolved_files.append(
                    {
                        "id": str(fs_id or fname),
                        "title": Path(fname).stem or fname,
                        "filename": fname,
                        "url": dlink,
                        "filesize": int(sz) if sz is not None else None,
                        "thumbnail": thumb,
                        "request_headers": req_headers,
                        "max_threads": 4,
                    }
                )
                continue

            if dlink and ("share/streaming" in dlink.lower() or "m3u8_auto" in dlink.lower()):
                saw_preview_only = True

            # Fallback: TeraBox Traditional HLS Quality-Ladder + Full-Video Chunk Collector (bypasses 30s single-playlist cap!)
            is_video_name = Path(fname).suffix.lower() in {
                ".mp4", ".mkv", ".webm", ".mov", ".m4v", ".avi", ".flv", ".ts", "",
            }
            if is_video_name and fs_id and tpl_shareid and tpl_uk and tpl_sign and tpl_timestamp:
                working_q = ""
                first_m3u8 = ""
                first_stream_url = ""
                for q in TERABOX_QUALITY_LADDER:
                    s_url = build_terabox_streaming_url(
                        origin, tpl_shareid, tpl_uk, tpl_sign, tpl_timestamp, fs_id, q
                    )
                    try:
                        sr = await session.request("GET", s_url, headers={"Referer": final_url})
                        stxt = sr.text().strip()
                        if sr.status < 400 and stxt.startswith("#EXTM3U"):
                            working_q = q
                            first_m3u8 = stxt
                            first_stream_url = s_url
                            break
                    except Exception:
                        continue

                if working_q and first_stream_url:
                    out_fname = fname if fname.lower().endswith(".mp4") else f"{Path(fname).stem}.mp4"
                    resolved_files.append(
                        {
                            "id": str(fs_id or fname),
                            "title": Path(out_fname).stem or out_fname,
                            "filename": sanitize_filename(out_fname),
                            "url": first_stream_url,
                            "filesize": int(sz) if sz is not None else None,
                            "thumbnail": thumb,
                            "request_headers": req_headers,
                            "max_threads": 4,
                            "stream_meta": {
                                "engine": "terabox_hls_chunks",
                                "origin": origin,
                                "shareid": str(tpl_shareid),
                                "uk": str(tpl_uk),
                                "sign": tpl_sign,
                                "timestamp": str(tpl_timestamp),
                                "fs_id": str(fs_id),
                                "quality": working_q,
                                "surl": surl,
                                "initial_m3u8": first_m3u8,
                            },
                        }
                    )

        if not resolved_files:
            if saw_preview_only:
                raise ValueError(
                    "TeraBox only returned a 30-second preview stream without an authenticated session cookie. Add your temporary TeraBox 'ndus' cookie in Settings (RAM-only, cleared on exit) for the full file."
                )
            raise ValueError(
                "TeraBox returned file metadata without a full download link (dlink). Try adding your temporary 'ndus' cookie in Settings."
            )

        return {
            "host": parsed.hostname or "TeraBox",
            "page_url": final_url,
            "files": resolved_files,
        }


def is_diskwala_url(url: str) -> bool:
    host = (urlparse(url).hostname or "").lower()
    return any(host == d or host.endswith(f".{d}") for d in DISKWALA_HOSTS)


def extract_diskwala_id(text: str) -> Optional[str]:
    m = re.search(r"[a-fA-F0-9]{24}", text or "")
    return m.group(0) if m else None


async def resolve_diskwala(
    url: str,
    base_url_override: Optional[str] = None,
) -> Optional[dict[str, Any]]:
    """Resolve diskwala.com/app/<24-hex-id> links 100% locally with zero third-party proxy APIs."""
    parsed = urlparse(url)
    host = (parsed.hostname or "").lower()
    if not base_url_override and not is_diskwala_url(url):
        return None
    dw_id = extract_diskwala_id(url) or Path(parsed.path).name or "diskwala_video"
    prefer_curl = not bool(base_url_override or host in ("127.0.0.1", "localhost"))

    async with _SmartHttpSession(prefer_curl=prefer_curl, timeout_s=24) as session:
        resp = await session.request("GET", url, allow_redirects=True)
        final_url = resp.url
        ct = resp.content_type
        if resp.status < 400 and ct and not is_html_content_type(ct) and ct != "text/plain":
            fname = extract_filename_from_headers(final_url, resp.headers)
            cl = resp.header("content-length")
            return {
                "host": "Diskwala",
                "page_url": final_url,
                "files": [
                    {
                        "id": dw_id,
                        "title": Path(fname).stem or fname,
                        "filename": fname,
                        "url": final_url,
                        "filesize": int(cl) if cl.isdigit() else None,
                        "thumbnail": None,
                        "request_headers": {"Referer": final_url},
                        "max_threads": 4,
                    }
                ],
            }

        body = resp.text()
        if _has_interactive_captcha(body):
            raise CaptchaBlockedError(
                "Diskwala requested human CAPTCHA / Cloudflare Turnstile verification. Open the link in your browser first."
            )

        page_title = extract_clean_page_title(body)

        # Stage 1: Parse JSON/Next.js __NEXT_DATA__ or inline HTML5 <video>/JS streams directly
        def _extract_json_media(blob_txt: str) -> tuple[str, str, Optional[int], Optional[str]]:
            vid_u = ""
            fname = ""
            size_v: Optional[int] = None
            thumb_v: Optional[str] = None
            try:
                data = json.loads(blob_txt)
            except Exception:
                return vid_u, fname, size_v, thumb_v

            def walk(node: Any) -> None:
                nonlocal vid_u, fname, size_v, thumb_v
                if isinstance(node, dict):
                    for k in ("download_url", "stream_url", "video_url", "url", "src", "file"):
                        val = node.get(k)
                        if isinstance(val, str) and val.startswith(("http://", "https://", "/")):
                            vl = val.lower()
                            if any(ext in vl for ext in (".mp4", ".mkv", ".webm", ".m3u8", ".mpd", ".mov")) or k in ("download_url", "stream_url", "video_url"):
                                if not vid_u:
                                    vid_u = urljoin(final_url, val)
                    for nk in ("file_name", "filename", "name", "title"):
                        nv = node.get(nk)
                        if isinstance(nv, str) and len(nv.strip()) >= 2 and not fname:
                            fname = nv.strip()
                    sz_raw = node.get("size") or node.get("filesize")
                    if sz_raw and size_v is None and str(sz_raw).isdigit():
                        size_v = int(sz_raw)
                    th_raw = node.get("thumbnail") or node.get("poster")
                    if isinstance(th_raw, str) and th_raw.startswith(("http", "/")) and not thumb_v:
                        thumb_v = urljoin(final_url, th_raw)
                    for child in node.values():
                        walk(child)
                elif isinstance(node, list):
                    for child in node:
                        walk(child)

            walk(data)
            return vid_u, fname, size_v, thumb_v

        # Check __NEXT_DATA__ and inline JSON objects
        next_m = re.search(
            r'<script[^>]+id=["\']__NEXT_DATA__["\'][^>]*>(.*?)</script>', body, re.I | re.S
        )
        if next_m:
            v_u, j_name, j_sz, j_th = _extract_json_media(next_m.group(1).strip())
            if v_u:
                out_name = sanitize_filename(j_name or page_title or f"diskwala_{dw_id}.mp4")
                if not Path(out_name).suffix:
                    out_name = f"{out_name}.mp4"
                is_stream = any(ext in v_u.lower() for ext in (".m3u8", ".mpd"))
                return {
                    "host": "Diskwala",
                    "page_url": final_url,
                    "files": [
                        {
                            "id": dw_id,
                            "title": Path(out_name).stem,
                            "filename": out_name,
                            "url": v_u,
                            "filesize": j_sz,
                            "thumbnail": j_th,
                            "request_headers": {"Referer": final_url, "User-Agent": USER_AGENT},
                            "stream_kind": "media" if is_stream else "direct",
                            "max_threads": 4,
                        }
                    ],
                }

        # Stage 2: Extract HTML5/JS/API candidates locally
        streams, apis, embeds = extract_embed_candidates_advanced(final_url, body)
        for api_u in apis[:5]:
            try:
                ar = await session.request("GET", api_u, headers={"Referer": final_url, "Accept": "application/json"})
                if ar.status < 400:
                    v_u, j_name, j_sz, j_th = _extract_json_media(ar.text())
                    if v_u:
                        out_name = sanitize_filename(j_name or page_title or f"diskwala_{dw_id}.mp4")
                        if not Path(out_name).suffix:
                            out_name = f"{out_name}.mp4"
                        is_stream = any(ext in v_u.lower() for ext in (".m3u8", ".mpd"))
                        return {
                            "host": "Diskwala",
                            "page_url": final_url,
                            "files": [
                                {
                                    "id": dw_id,
                                    "title": Path(out_name).stem,
                                    "filename": out_name,
                                    "url": v_u,
                                    "filesize": j_sz,
                                    "thumbnail": j_th,
                                    "request_headers": {"Referer": final_url, "User-Agent": USER_AGENT},
                                    "stream_kind": "media" if is_stream else "direct",
                                    "max_threads": 4,
                                }
                            ],
                        }
            except Exception:
                continue

        if streams:
            cand = streams[0]
            ext_c = Path(urlparse(cand).path).suffix or ".mp4"
            out_name = sanitize_filename(f"{page_title or f'diskwala_{dw_id}'}{ext_c}")
            is_stream = any(ext in cand.lower() for ext in (".m3u8", ".mpd"))
            return {
                "host": "Diskwala",
                "page_url": final_url,
                "files": [
                    {
                        "id": dw_id,
                        "title": Path(out_name).stem,
                        "filename": out_name,
                        "url": cand,
                        "filesize": None,
                        "thumbnail": None,
                        "request_headers": {"Referer": final_url, "User-Agent": USER_AGENT},
                        "stream_kind": "media" if is_stream else "direct",
                        "max_threads": 4,
                    }
                ],
            }

        # Stage 3: Privacy-hardened local headless Chrome/Edge CDP DOM + Network sniffer (handles client-rendered SPA)
        sniffed = await sniff_media_with_browser(final_url, wait_ms=9000)
        if sniffed and sniffed.get("url"):
            m_url = sniffed["url"]
            b_title = sniffed.get("title") or page_title or f"diskwala_{dw_id}"
            is_stream = any(ext in m_url.lower() for ext in (".m3u8", ".mpd"))
            ext_s = ".mp4" if is_stream else (Path(urlparse(m_url).path).suffix or ".mp4")
            out_name = sanitize_filename(f"{b_title}{ext_s}")
            return {
                "host": "Diskwala",
                "page_url": final_url,
                "files": [
                    {
                        "id": dw_id,
                        "title": Path(out_name).stem,
                        "filename": out_name,
                        "url": m_url,
                        "filesize": None,
                        "thumbnail": None,
                        "request_headers": sniffed.get("request_headers") or {"Referer": final_url},
                        "stream_kind": "media" if is_stream else "direct",
                        "max_threads": 4,
                    }
                ],
            }

        rendered_html = await render_dom_with_browser(final_url)
        if rendered_html:
            r_streams, _, _ = extract_embed_candidates_advanced(final_url, rendered_html)
            if r_streams:
                cand = r_streams[0]
                is_stream = any(ext in cand.lower() for ext in (".m3u8", ".mpd"))
                out_name = sanitize_filename(f"{page_title or f'diskwala_{dw_id}'}.mp4")
                return {
                    "host": "Diskwala",
                    "page_url": final_url,
                    "files": [
                        {
                            "id": dw_id,
                            "title": Path(out_name).stem,
                            "filename": out_name,
                            "url": cand,
                            "filesize": None,
                            "thumbnail": None,
                            "request_headers": {"Referer": final_url, "User-Agent": USER_AGENT},
                            "stream_kind": "media" if is_stream else "direct",
                            "max_threads": 4,
                        }
                    ],
                }

    return None


_GOFILE_WT_SALTS = ("12af056dacea0b", "gf2026x", "4fd6sg8e")
_GOFILE_TOKEN_CACHE: dict[str, Any] = {"token": "", "ts": 0.0}


def natural_sort_key(text: str) -> str:
    return re.sub(r"\d+", lambda m: m.group(0).zfill(10), (text or "").lower())


def compute_gofile_website_token(
    user_agent: str,
    account_token: str,
    epoch_seconds: Optional[int] = None,
    salt: str = _GOFILE_WT_SALTS[0],
    language: str = "en-US",
) -> str:
    ts = int(epoch_seconds if epoch_seconds is not None else time.time())
    time_slot = ts // 14400
    raw = f"{user_agent}::{language}::{account_token}::{time_slot}::{salt}"
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


async def resolve_gofile(url: str) -> Optional[dict[str, Any]]:
    """Resolve gofile.io/d/<id> shares recursively using SHA-256 X-Website-Token."""
    parsed = urlparse(url)
    if "gofile.io" not in (parsed.hostname or "").lower():
        return None
    m = re.search(r"/d/([A-Za-z0-9_-]+)", parsed.path)
    if not m:
        return None
    content_id = m.group(1)

    base_headers = {
        "User-Agent": USER_AGENT,
        "Origin": "https://gofile.io",
        "Referer": "https://gofile.io/",
    }
    timeout = aiohttp.ClientTimeout(total=22, connect=10)
    async with aiohttp.ClientSession(timeout=timeout, headers=base_headers) as session:
        async def _get_token(force: bool = False) -> str:
            now = time.time()
            if not force and _GOFILE_TOKEN_CACHE["token"] and (now - _GOFILE_TOKEN_CACHE["ts"]) < 3600:
                return _GOFILE_TOKEN_CACHE["token"]
            async with session.post("https://api.gofile.io/accounts") as acc_resp:
                if acc_resp.status == 429 and _GOFILE_TOKEN_CACHE["token"]:
                    return _GOFILE_TOKEN_CACHE["token"]
                if acc_resp.status >= 400:
                    raise ValueError(f"Gofile API unavailable (HTTP {acc_resp.status}).")
                acc_data = await acc_resp.json(content_type=None)
            if acc_data.get("status") != "ok":
                raise ValueError("Could not initialize Gofile session.")
            tok = acc_data["data"]["token"]
            _GOFILE_TOKEN_CACHE["token"] = tok
            _GOFILE_TOKEN_CACHE["ts"] = now
            return tok

        token = await _get_token(False)
        active_salt = _GOFILE_WT_SALTS[0]
        token_refreshed = False
        root_error = ""
        root_name = "Gofile"
        files: list[dict[str, Any]] = []
        visited: set[str] = set()

        async def _fetch_page(folder_id: str, page: int) -> Optional[dict[str, Any]]:
            nonlocal token, active_salt, token_refreshed, root_error
            salts = list(dict.fromkeys([active_salt, *_GOFILE_WT_SALTS]))
            for salt in salts:
                rate_retried = False
                while True:
                    wt = compute_gofile_website_token(USER_AGENT, token, salt=salt)
                    api_url = (
                        f"https://api.gofile.io/contents/{folder_id}"
                        f"?page={page}&pageSize=1000&sortField=name&sortDirection=1"
                    )
                    hdrs = {
                        "Authorization": f"Bearer {token}",
                        "X-Website-Token": wt,
                        "X-BL": "en-US",
                        "Referer": "https://gofile.io/",
                        "Origin": "https://gofile.io",
                    }
                    try:
                        async with session.get(api_url, headers=hdrs) as resp:
                            if resp.status == 429 and not rate_retried:
                                rate_retried = True
                                await asyncio.sleep(0.75)
                                continue
                            if resp.status == 429:
                                root_error = "error-rateLimit"
                                return None
                            data = await resp.json(content_type=None)
                            if resp.status == 401 and not token_refreshed and data.get("status") == "error-notAuthorized":
                                token_refreshed = True
                                token = await _get_token(True)
                                continue
                    except Exception:
                        break
                    status = str(data.get("status") or "")
                    if status == "ok":
                        active_salt = salt
                        return data.get("data") or {}
                    if status in ("error-notFound", "error-passwordRequired"):
                        root_error = status
                        return None
                    if status == "error-rateLimit" and not rate_retried:
                        rate_retried = True
                        await asyncio.sleep(0.75)
                        continue
                    if status:
                        root_error = status
                    break
            return None

        async def _walk(folder_id: str, rel_path: str, depth: int) -> None:
            nonlocal root_name, root_error
            if depth > 6 or len(files) >= 500 or folder_id in visited:
                return
            visited.add(folder_id)
            req_hdrs = {"Cookie": f"accountToken={token}", "Referer": "https://gofile.io/", "User-Agent": USER_AGENT}
            page = 1
            seen_children = 0
            while page <= 10 and len(files) < 500:
                data_obj = await _fetch_page(folder_id, page)
                if not data_obj:
                    break
                if depth == 0 and page == 1:
                    if data_obj.get("name"):
                        root_name = str(data_obj["name"])
                    if data_obj.get("passwordStatus") == "passwordRequired":
                        root_error = "error-passwordRequired"
                        return
                    if data_obj.get("type") == "file" and data_obj.get("link"):
                        fname = sanitize_filename(data_obj.get("name") or "gofile_file")
                        files.append(
                            {
                                "id": str(data_obj.get("id") or fname),
                                "title": Path(fname).stem or fname,
                                "filename": fname,
                                "url": data_obj["link"],
                                "filesize": data_obj.get("size"),
                                "thumbnail": data_obj.get("thumbnail"),
                                "request_headers": req_hdrs,
                                "is_direct": True,
                                "folder_path": rel_path,
                            }
                        )
                        return
                children = data_obj.get("children") or data_obj.get("contents") or {}
                if not children:
                    break
                items_iter = children.values() if isinstance(children, dict) else children
                sub_folders: list[tuple[str, str]] = []
                for item in items_iter:
                    if len(files) >= 500 or not isinstance(item, dict):
                        continue
                    seen_children += 1
                    itype = item.get("type")
                    cname = sanitize_filename(item.get("name") or "file")
                    if itype == "folder" and item.get("id"):
                        next_rel = f"{rel_path}/{cname}" if rel_path else cname
                        sub_folders.append((str(item["id"]), next_rel))
                    elif itype == "file" and item.get("link"):
                        files.append(
                            {
                                "id": str(item.get("id") or cname),
                                "title": Path(cname).stem or cname,
                                "filename": cname,
                                "url": item["link"],
                                "filesize": item.get("size"),
                                "thumbnail": item.get("thumbnail"),
                                "request_headers": req_hdrs,
                                "is_direct": True,
                                "folder_path": rel_path,
                            }
                        )
                for sub_id, next_rel in sorted(sub_folders, key=lambda x: natural_sort_key(x[1])):
                    await _walk(sub_id, next_rel, depth + 1)
                reported = int(data_obj.get("childrenCount") or seen_children)
                has_next = str(data_obj.get("hasNextPage") or "").lower() == "true"
                if not has_next and seen_children >= reported:
                    break
                page += 1

        await _walk(content_id, "", 0)
        if not files:
            if root_error == "error-passwordRequired":
                raise ValueError("This Gofile share is password-protected.")
            if root_error == "error-notFound":
                raise ValueError("Gofile folder or file was deleted or does not exist.")
            if root_error == "error-rateLimit":
                raise ValueError("Gofile rate limit reached — please wait a few seconds and retry.")
            return None
        files.sort(key=lambda f: (natural_sort_key(f.get("folder_path", "")), natural_sort_key(f["filename"])))
        folder_cnt = len({f.get("folder_path", "") for f in files if f.get("folder_path")})
        col_title = (
            f"{root_name} ({folder_cnt} folders · {len(files)} files)"
            if folder_cnt
            else f"{root_name} ({len(files)} files)"
        )
        return {"host": "Gofile", "page_url": url, "files": files, "collection_title": col_title}


def extract_buzzheavier_candidates(body: str, page_url: str) -> list[str]:
    """Extract direct/second-hop download URLs from non-gated Buzzheavier/FuckingFast HTML."""
    candidates: list[str] = []
    # 1. Buzzheavier HTMX download button (hx-get="/.../download" returning Hx-Redirect header)
    for hx_m in re.finditer(r'hx-get=["\']([^"\']*?/download[^"\']*)["\']', body, re.I):
        candidates.append(urljoin(page_url, html_lib.unescape(hx_m.group(1))))
    # 2. JS window.open(...) / direct /dl/ URLs inside inline scripts
    for js_m in re.finditer(
        r'window\.open\(\s*["\']([^"\']+)["\']',
        body,
        re.I,
    ):
        cand = html_lib.unescape(js_m.group(1)).strip()
        if cand and not cand.startswith("javascript:") and ("/dl/" in cand.lower() or "download" in cand.lower() or cand.startswith("/")):
            candidates.append(urljoin(page_url, cand))
    for dl_m in re.finditer(
        r'https?://[^\s"\'<>\\]+/dl/[A-Za-z0-9._~:/?#@!$&()*+,;=%-]+',
        body,
        re.I,
    ):
        candidates.append(html_lib.unescape(dl_m.group(0)))
    # 3. Anchor tags & meta-refresh redirects
    for a_m in re.finditer(r'href=["\']([^"\']+)["\']', body, re.I):
        href = html_lib.unescape(a_m.group(1)).strip()
        if "/download" in href.lower() or "/dl/" in href.lower():
            candidates.append(urljoin(page_url, href))
    meta_m = re.search(
        r'<meta[^>]+http-equiv=["\']refresh["\'][^>]+content=["\'][^"\']*url=([^"\';\s]+)',
        body,
        re.I,
    )
    if meta_m:
        candidates.append(urljoin(page_url, html_lib.unescape(meta_m.group(1))))

    deduped: list[str] = []
    seen: set[str] = set()
    for c in candidates:
        if c not in seen and c.startswith(("http://", "https://")):
            seen.add(c)
            deduped.append(c)
    return deduped


async def resolve_buzzheavier(url: str) -> Optional[dict[str, Any]]:
    """Resolve non-gated buzzheavier.com / bzzhr.co / fuckingfast.co direct file links."""
    parsed = urlparse(url)
    host = (parsed.hostname or "").lower()
    if not any(h in host for h in ("buzzheavier.com", "bzzhr.co", "fuckingfast.co")):
        return None

    fragment_hint = unquote(parsed.fragment or "").strip()
    clean_url = url.split("#", 1)[0]

    timeout = aiohttp.ClientTimeout(total=18, connect=8)
    jar = aiohttp.CookieJar(unsafe=True)
    async with aiohttp.ClientSession(
        timeout=timeout, headers={"User-Agent": USER_AGENT}, cookie_jar=jar
    ) as session:
        async with session.get(clean_url, allow_redirects=True) as resp:
            final_url = str(resp.url)
            ct = (resp.headers.get("Content-Type") or "").lower()
            if not is_html_content_type(ct):
                if resp.status < 400:
                    cl = resp.headers.get("Content-Length")
                    cd = resp.headers.get("Content-Disposition") or resp.headers.get("content-disposition") or ""
                    fname = extract_filename_from_headers(final_url, resp.headers)
                    if fragment_hint and ("." in fragment_hint) and (not cd or fname == "download" or "." not in fname):
                        fname = sanitize_filename(fragment_hint)
                    return {
                        "host": host,
                        "page_url": final_url,
                        "files": [
                            {
                                "id": "buzz",
                                "title": Path(fname).stem or "download",
                                "filename": sanitize_filename(fname or "download"),
                                "url": final_url,
                                "filesize": int(cl) if cl and cl.isdigit() else None,
                                "thumbnail": None,
                                "request_headers": {"Referer": clean_url},
                            }
                        ],
                    }
                return None
            body = await resp.text(errors="ignore")
            if _has_interactive_captcha(body):
                raise CaptchaBlockedError(
                    f"{host} is gated by Cloudflare Turnstile / human verification. "
                    "Complete the check in your browser and send the direct /dl/ link (or use the AnyLink browser extension)."
                )
            if resp.status >= 400:
                return None

        candidates = extract_buzzheavier_candidates(body, final_url)
        for cand in candidates[:6]:
            try:
                async with session.get(
                    cand,
                    headers={"Referer": final_url, "HX-Request": "true", "HX-Current-URL": final_url},
                    allow_redirects=False,
                ) as r2:
                    hx_redir = r2.headers.get("Hx-Redirect") or r2.headers.get("Location")
                    target = urljoin(cand, hx_redir) if hx_redir else cand
                    if not hx_redir:
                        ct2 = (r2.headers.get("Content-Type") or "").lower()
                        if is_html_content_type(ct2):
                            body2 = await r2.text(errors="ignore")
                            if _has_interactive_captcha(body2):
                                raise CaptchaBlockedError(
                                    f"{host} download page is gated by Cloudflare Turnstile / human verification. "
                                    "Complete the check in your browser and send the direct /dl/ link (or use the AnyLink browser extension)."
                                )
                            # Follow one nested non-gated download page hop
                            nested = [u for u in extract_buzzheavier_candidates(body2, str(r2.url)) if u != cand]
                            if nested:
                                target = nested[0]
                            else:
                                continue
                    async with session.head(target, headers={"Referer": final_url}, allow_redirects=True) as hr:
                        if hr.status < 400 and not is_html_content_type(hr.headers.get("Content-Type")):
                            cl = hr.headers.get("Content-Length")
                            cd = hr.headers.get("Content-Disposition") or hr.headers.get("content-disposition") or ""
                            fname = extract_filename_from_headers(str(hr.url), hr.headers)
                            if fragment_hint and ("." in fragment_hint) and (not cd or fname == "download" or "." not in fname):
                                fname = sanitize_filename(fragment_hint)
                            return {
                                "host": host,
                                "page_url": final_url,
                                "files": [
                                    {
                                        "id": "buzz",
                                        "title": Path(fname).stem or "download",
                                        "filename": sanitize_filename(fname or "download"),
                                        "url": str(hr.url),
                                        "filesize": int(cl) if cl and cl.isdigit() else None,
                                        "thumbnail": None,
                                        "request_headers": {"Referer": final_url},
                                    }
                                ],
                            }
            except CaptchaBlockedError:
                raise
            except Exception:
                continue
    return None


async def resolve_krakenfiles(url: str) -> Optional[dict[str, Any]]:
    """Resolve krakenfiles.com view URLs via download-form POST token."""
    parsed = urlparse(url)
    if "krakenfiles.com" not in (parsed.hostname or "").lower():
        return None

    timeout = aiohttp.ClientTimeout(total=18, connect=8)
    jar = aiohttp.CookieJar(unsafe=True)
    async with aiohttp.ClientSession(
        timeout=timeout, headers={"User-Agent": USER_AGENT}, cookie_jar=jar
    ) as session:
        async with session.get(url, allow_redirects=True) as resp:
            if resp.status >= 400:
                return None
            final_url = str(resp.url)
            body = await resp.text(errors="ignore")

        form_m = re.search(
            r'<form[^>]+id=["\']download-form["\'][^>]+action=["\']([^"\']+)["\'][^>]*>(.*?)</form>',
            body,
            re.I | re.S,
        )
        if not form_m:
            return None
        action_url = urljoin(final_url, html_lib.unescape(form_m.group(1)))
        tok_m = re.search(
            r'<input[^>]+name=["\']token["\'][^>]+value=["\']([^"\']+)["\']',
            form_m.group(2),
            re.I,
        )
        if not tok_m:
            return None

        async with session.post(
            action_url,
            data={"token": tok_m.group(1)},
            headers={"Referer": final_url, "X-Requested-With": "XMLHttpRequest"},
        ) as pr:
            if pr.status >= 400:
                return None
            pdata = await pr.json(content_type=None)
        if pdata.get("status") != "success" or not pdata.get("url"):
            return None

        dl_url = pdata["url"]
        if dl_url.startswith("//"):
            dl_url = f"https:{dl_url}"
        fname = sanitize_filename(Path(urlparse(final_url).path).name or "krakenfile")
        if fname.endswith(".html"):
            fname = Path(urlparse(dl_url).path).name or "krakenfile"
        return {
            "host": "Krakenfiles",
            "page_url": final_url,
            "files": [
                {
                    "id": "kf",
                    "title": Path(fname).stem,
                    "filename": sanitize_filename(fname),
                    "url": dl_url,
                    "filesize": None,
                    "thumbnail": None,
                    "request_headers": {"Referer": final_url},
                }
            ],
        }


def _parse_xfs_form(body: str) -> tuple[str, dict[str, str]]:
    """Extract XFileSharing download form action and inputs without solving any CAPTCHA."""
    for form_m in re.finditer(r"<form\b([^>]*)>(.*?)</form>", body, re.I | re.S):
        attrs, inner = form_m.group(1), form_m.group(2)
        if 'name="op"' not in inner.lower() and "name='op'" not in inner.lower() and "download" not in inner.lower():
            continue
        act_m = re.search(r'\baction=["\']([^"\']*)["\']', attrs, re.I)
        action = html_lib.unescape(act_m.group(1)) if act_m else ""
        fields: dict[str, str] = {}
        for inp in re.finditer(r"<input\b([^>]+)>", inner, re.I):
            ia = inp.group(1)
            nm = re.search(r'\bname=["\']([^"\']+)["\']', ia, re.I)
            if not nm:
                continue
            name = html_lib.unescape(nm.group(1))
            tp_m = re.search(r'\btype=["\']([^"\']+)["\']', ia, re.I)
            itype = tp_m.group(1).lower() if tp_m else "text"
            if itype == "submit" and name != "method_free":
                continue
            vm = re.search(r'\bvalue=["\']([^"\']*)["\']', ia, re.I)
            fields[name] = html_lib.unescape(vm.group(1)) if vm else ""
        if fields.get("op") in ("download1", "download2") or (fields.get("id") and fields.get("rand")):
            return action, fields
    return "", {}


def _has_interactive_captcha(body: str) -> bool:
    low = body.lower()
    if any(m in low for m in CAPTCHA_MARKERS):
        return True
    if re.search(r'name=["\']code["\']', low) and ("captcha" in low or "/captchas/" in low):
        return True
    return False


async def resolve_xfilesharing(
    url: str,
    base_url_override: Optional[str] = None,
) -> Optional[dict[str, Any]]:
    """Resolve XFileSharing Pro hosts (up-4ever, prefiles, fileblade) & direct XFS CDN URLs."""
    parsed = urlparse(url)
    host = (parsed.hostname or "").lower()
    prefer_curl = not bool(base_url_override or host in ("127.0.0.1", "localhost"))

    async with _SmartHttpSession(prefer_curl=prefer_curl, timeout_s=24) as session:
        resp = await session.request("GET", url, allow_redirects=True)
        final_url = resp.url
        ct = resp.content_type
        cd = resp.header("content-disposition")

        # Direct CDN file URL (e.g., https://s9.up4ever.download:183/d/.../file.zip)
        if resp.status < 400 and (
            "attachment" in cd.lower()
            or (ct and not is_html_content_type(ct) and ct != "text/plain")
        ):
            fname = extract_filename_from_headers(final_url, resp.headers)
            cl = resp.header("content-length")
            req_hdrs = {"Referer": f"{urlparse(final_url).scheme}://{urlparse(final_url).netloc}/"}
            ck = session.build_cookie_header(final_url)
            if ck:
                req_hdrs["Cookie"] = ck
            return {
                "host": host or "Direct Host",
                "page_url": final_url,
                "files": [
                    {
                        "id": "xfs_direct",
                        "title": Path(fname).stem or fname,
                        "filename": fname,
                        "url": final_url,
                        "filesize": int(cl) if cl.isdigit() else None,
                        "thumbnail": None,
                        "request_headers": req_hdrs,
                        "single_connection": True,
                    }
                ],
            }

        body = resp.text()
        if resp.status >= 400:
            if _has_interactive_captcha(body):
                raise CaptchaBlockedError(
                    f"{host} requires human CAPTCHA / Cloudflare verification. Open the link in your browser to download or paste the final direct link into AnyLink."
                )
            return None

        # Multi-step XFileSharing HTML form walk (max 2 POST transitions, stopping cleanly if CAPTCHA appears)
        cur_url = final_url
        cur_body = body
        for _step in range(2):
            if _has_interactive_captcha(cur_body):
                raise CaptchaBlockedError(
                    f"{host} requires human CAPTCHA / Cloudflare verification to generate the download link. Complete it in your browser first, then paste the direct download link into AnyLink."
                )
            # Check for final generated direct link (/d/<token>/filename or downloadbtn)
            for pat in (
                r'<a\b[^>]*\b(?:id|class)=["\'][^"\']*downloadbtn[^"\']*["\'][^>]*\bhref=["\']([^"\']+)["\']',
                r'<a\b[^>]*\bhref=["\'](https?://[^"\']+/d/[A-Za-z0-9_-]+/[^"\']+)["\']',
            ):
                m = re.search(pat, cur_body, re.I)
                if m:
                    dl_u = urljoin(cur_url, html_lib.unescape(m.group(1)))
                    fname = sanitize_filename(Path(urlparse(dl_u).path).name or "download")
                    req_hdrs = {"Referer": cur_url}
                    ck = session.build_cookie_header(dl_u)
                    if ck:
                        req_hdrs["Cookie"] = ck
                    return {
                        "host": host or "XFileSharing",
                        "page_url": cur_url,
                        "files": [
                            {
                                "id": "xfs",
                                "title": Path(fname).stem or fname,
                                "filename": fname,
                                "url": dl_u,
                                "filesize": None,
                                "thumbnail": None,
                                "request_headers": req_hdrs,
                                "single_connection": True,
                            }
                        ],
                    }

            action, form_fields = _parse_xfs_form(cur_body)
            if not form_fields:
                break

            # Honor brief non-CAPTCHA countdown timers before submitting op=download2
            if form_fields.get("op") == "download2":
                wait_m = re.search(
                    r'(?:id=["\']countdown["\'][^>]*>\s*|Wait\s+)(\d{1,2})\s*(?:seconds|<)',
                    cur_body,
                    re.I,
                )
                if wait_m:
                    wait_s = min(15, int(wait_m.group(1)))
                    if wait_s > 0:
                        await asyncio.sleep(wait_s)

            post_url = urljoin(cur_url, action) if action else cur_url
            post_resp = await session.request(
                "POST",
                post_url,
                data=form_fields,
                headers={"Referer": cur_url, "Origin": f"{urlparse(cur_url).scheme}://{urlparse(cur_url).netloc}"},
                allow_redirects=False,
            )
            loc = post_resp.header("location")
            if loc and post_resp.status in (301, 302, 303, 307, 308):
                next_u = urljoin(post_url, loc)
                if "/d/" in next_u or not next_u.endswith(".html"):
                    fname = sanitize_filename(Path(urlparse(next_u).path).name or "download")
                    req_hdrs = {"Referer": cur_url}
                    ck = session.build_cookie_header(next_u)
                    if ck:
                        req_hdrs["Cookie"] = ck
                    return {
                        "host": host or "XFileSharing",
                        "page_url": cur_url,
                        "files": [
                            {
                                "id": "xfs_redir",
                                "title": Path(fname).stem or fname,
                                "filename": fname,
                                "url": next_u,
                                "filesize": None,
                                "thumbnail": None,
                                "request_headers": req_hdrs,
                                "single_connection": True,
                            }
                        ],
                    }
                follow = await session.request("GET", next_u, allow_redirects=True)
                cur_url = follow.url
                cur_body = follow.text()
            else:
                cur_url = post_resp.url
                cur_body = post_resp.text()

        return None


async def resolve_filecr_worker(
    url: str,
    base_url_override: Optional[str] = None,
) -> Optional[dict[str, Any]]:
    """Resolve FileCR & s2-download.xyz worker links with Chrome TLS impersonation and single-connection guard."""
    parsed = urlparse(url)
    host = (parsed.hostname or "").lower()
    prefer_curl = not bool(base_url_override or host in ("127.0.0.1", "localhost"))
    ref_hdr = "https://filecr.com/" if "s2-download" in host else f"{parsed.scheme}://{parsed.netloc}/"

    async with _SmartHttpSession(
        headers={"Referer": ref_hdr, "Accept": "*/*"},
        prefer_curl=prefer_curl,
        timeout_s=24,
    ) as session:
        # Probe first without downloading huge binary payloads
        resp = await session.request(
            "GET",
            url,
            headers={"Referer": ref_hdr, "Range": "bytes=0-1023"},
            allow_redirects=True,
        )
        final_url = resp.url
        ct = resp.content_type
        cd = resp.header("content-disposition")

        if resp.status < 400 and (
            "attachment" in cd.lower()
            or (ct and not is_html_content_type(ct) and ct != "text/plain")
        ):
            fname = extract_filename_from_headers(final_url, resp.headers)
            total_sz: Optional[int] = None
            cr = resp.header("content-range")
            if cr and "/" in cr:
                tp = cr.split("/")[-1].strip()
                if tp.isdigit():
                    total_sz = int(tp)
            if total_sz is None and resp.header("content-length").isdigit():
                total_sz = int(resp.header("content-length"))
            req_hdrs = {"Referer": ref_hdr}
            ck = session.build_cookie_header(final_url)
            if ck:
                req_hdrs["Cookie"] = ck
            return {
                "host": host or "FileCR",
                "page_url": url,
                "files": [
                    {
                        "id": "filecr_direct",
                        "title": Path(fname).stem or fname,
                        "filename": fname,
                        "url": final_url,
                        "filesize": total_sz,
                        "thumbnail": None,
                        "request_headers": req_hdrs,
                        "single_connection": True,
                    }
                ],
            }

        body = resp.text()
        if _has_interactive_captcha(body):
            raise CaptchaBlockedError(
                f"{host} is gated by Cloudflare Turnstile / CAPTCHA verification. Complete it in your browser to obtain the direct download link."
            )

        # Look for worker meta-refresh, JS redirect, or direct archive link on HTML wrapper page
        for pat in (
            r'<meta[^>]+http-equiv=["\']refresh["\'][^>]+content=["\'][^"\']*url=([^"\';\s]+)',
            r'(?:window\.location(?:\.href)?|location\.replace)\s*(?:=|\()\s*["\'](https?://[^"\']+)["\']',
            r'<a\b[^>]*\b(?:id|class)=["\'][^"\']*download[^"\']*["\'][^>]*\bhref=["\'](https?://[^"\']+)["\']',
            r'href=["\'](https?://[^"\']+\.(?:zip|rar|7z|exe|msi|iso|dmg|apk|tar\.gz)(?:\?[^"\']*)?)["\']',
        ):
            m = re.search(pat, body, re.I)
            if m:
                dl_u = urljoin(final_url, html_lib.unescape(m.group(1)))
                fname = sanitize_filename(Path(urlparse(dl_u).path).name or "filecr_download")
                req_hdrs = {"Referer": final_url}
                ck = session.build_cookie_header(dl_u)
                if ck:
                    req_hdrs["Cookie"] = ck
                return {
                    "host": host or "FileCR",
                    "page_url": final_url,
                    "files": [
                        {
                            "id": "filecr",
                            "title": Path(fname).stem or fname,
                            "filename": fname,
                            "url": dl_u,
                            "filesize": None,
                            "thumbnail": None,
                            "request_headers": req_hdrs,
                            "single_connection": True,
                        }
                    ],
                }
    return None


def _extract_pinterest_items_from_data(data: dict[str, Any], referer: str) -> list[dict[str, Any]]:
    """Extract highest-quality video (progressive MP4 or HLS) or full-res image/carousel items from Pinterest Pin JSON."""
    if not isinstance(data, dict):
        return []

    raw_title = (
        (data.get("title") or "").strip()
        or (data.get("grid_title") or "").strip()
        or (data.get("seo_title") or "").strip()
        or (data.get("description") or "").strip()[:80]
        or f"pinterest_{data.get('id') or 'pin'}"
    )
    title = sanitize_filename(raw_title, "pinterest_pin")
    images = data.get("images") or {}
    thumb = None
    if isinstance(images, dict):
        for tk in ("736x", "564x", "474x", "orig", "236x"):
            item = images.get(tk)
            if isinstance(item, dict) and item.get("url"):
                thumb = item["url"]
                break

    def _pick_best_video(video_list: Any) -> Optional[tuple[str, bool, Optional[float]]]:
        if not isinstance(video_list, dict):
            return None
        mp4s: list[tuple[int, str, Optional[float]]] = []
        hls_list: list[tuple[int, str, Optional[float]]] = []
        for k, v in video_list.items():
            if not isinstance(v, dict):
                continue
            vu = (v.get("url") or "").strip()
            if not vu.startswith("http"):
                continue
            w = int(v.get("width") or 0)
            h = int(v.get("height") or 0)
            score = max(w, h)
            if score == 0:
                km = re.search(r"(\d{3,4})", str(k))
                score = int(km.group(1)) if km else 0
            dur_raw = v.get("duration")
            dur = float(dur_raw) / 1000.0 if isinstance(dur_raw, (int, float)) and dur_raw > 1000 else (float(dur_raw) if isinstance(dur_raw, (int, float)) else None)
            if ".m3u8" in vu.lower() or "hls" in str(k).lower():
                hls_list.append((score, vu, dur))
            else:
                mp4s.append((score, vu, dur))
        if mp4s:
            mp4s.sort(key=lambda x: x[0], reverse=True)
            _, best_u, best_d = mp4s[0]
            return best_u, False, best_d
        if hls_list:
            hls_list.sort(key=lambda x: x[0], reverse=True)
            _, best_u, best_d = hls_list[0]
            return best_u, True, best_d
        return None

    def _pick_best_image(img_map: Any) -> Optional[str]:
        if not isinstance(img_map, dict):
            return None
        for k in ("orig", "1200x", "736x", "564x", "474x"):
            item = img_map.get(k)
            if isinstance(item, dict) and item.get("url"):
                return str(item["url"])
        best_u = None
        best_area = -1
        for item in img_map.values():
            if isinstance(item, dict) and item.get("url"):
                area = int(item.get("width") or 0) * int(item.get("height") or 0)
                if area >= best_area:
                    best_area = area
                    best_u = str(item["url"])
        return best_u

    items: list[dict[str, Any]] = []
    headers = {"Referer": referer}

    # 1. Standard video pin
    top_vid = _pick_best_video((data.get("videos") or {}).get("video_list"))
    if top_vid:
        vu, is_hls, dur = top_vid
        items.append(
            {
                "id": str(data.get("id") or "pin_vid"),
                "title": title,
                "filename": sanitize_filename(f"{title}.mp4"),
                "url": vu,
                "filesize": None,
                "thumbnail": thumb,
                "duration": dur,
                "supports_resume": not is_hls,
                "stream_kind": "media" if is_hls else "direct",
                "content_type": "application/vnd.apple.mpegurl" if is_hls else "video/mp4",
                "request_headers": headers,
            }
        )
        return items

    # 2. Story / Idea Pins (multi-page blocks of video or images)
    story = data.get("story_pin_data")
    if isinstance(story, dict):
        pages = story.get("pages") or []
        for p_idx, page in enumerate(pages, start=1):
            if not isinstance(page, dict):
                continue
            for block in page.get("blocks") or []:
                if not isinstance(block, dict):
                    continue
                bv = _pick_best_video((block.get("video") or {}).get("video_list"))
                if bv:
                    vu, is_hls, dur = bv
                    suffix = f"_{p_idx}" if len(pages) > 1 else ""
                    items.append(
                        {
                            "id": f"story_v_{p_idx}",
                            "title": f"{title}{suffix}",
                            "filename": sanitize_filename(f"{title}{suffix}.mp4"),
                            "url": vu,
                            "filesize": None,
                            "thumbnail": thumb,
                            "duration": dur,
                            "supports_resume": not is_hls,
                            "stream_kind": "media" if is_hls else "direct",
                            "content_type": "application/vnd.apple.mpegurl" if is_hls else "video/mp4",
                            "request_headers": headers,
                        }
                    )
                    continue
                bi = _pick_best_image((block.get("image") or {}).get("images"))
                if bi:
                    ext = Path(urlparse(bi).path).suffix.lower() or ".jpg"
                    suffix = f"_{p_idx}" if len(pages) > 1 else ""
                    items.append(
                        {
                            "id": f"story_i_{p_idx}",
                            "title": f"{title}{suffix}",
                            "filename": sanitize_filename(f"{title}{suffix}{ext}"),
                            "url": bi,
                            "filesize": None,
                            "thumbnail": bi,
                            "supports_resume": True,
                            "stream_kind": "direct",
                            "content_type": "image/jpeg",
                            "request_headers": headers,
                        }
                    )
        if items:
            return items

    # 3. Carousel pin
    carousel = data.get("carousel_data")
    if isinstance(carousel, dict):
        slots = carousel.get("carousel_slots") or []
        for c_idx, slot in enumerate(slots, start=1):
            if not isinstance(slot, dict):
                continue
            ci = _pick_best_image(slot.get("images"))
            if ci:
                ext = Path(urlparse(ci).path).suffix.lower() or ".jpg"
                items.append(
                    {
                        "id": f"carousel_{c_idx}",
                        "title": f"{title}_{c_idx}",
                        "filename": sanitize_filename(f"{title}_{c_idx}{ext}"),
                        "url": ci,
                        "filesize": None,
                        "thumbnail": ci,
                        "supports_resume": True,
                        "stream_kind": "direct",
                        "content_type": "image/jpeg",
                        "request_headers": headers,
                    }
                )
        if items:
            return items

    # 4. Single full-resolution image / GIF pin
    best_img = _pick_best_image(images)
    if best_img:
        ext = Path(urlparse(best_img).path).suffix.lower()
        if ext not in {".jpg", ".jpeg", ".png", ".webp", ".gif"}:
            ext = ".jpg"
        items.append(
            {
                "id": str(data.get("id") or "pin_img"),
                "title": title,
                "filename": sanitize_filename(f"{title}{ext}"),
                "url": best_img,
                "filesize": None,
                "thumbnail": best_img,
                "supports_resume": True,
                "stream_kind": "direct",
                "content_type": "image/gif" if ext == ".gif" else "image/jpeg",
                "request_headers": headers,
            }
        )
    return items


async def resolve_pinterest(url: str) -> Optional[dict[str, Any]]:
    """Resolve Pinterest pins (videos, pin.it shortlinks, images, GIFs, Idea/Story pins, and carousels)."""
    parsed = urlparse(url)
    host = (parsed.hostname or "").lower()
    if "pinterest." not in host and "pin.it" not in host and "pinimg.com" not in host:
        return None

    async with _SmartHttpSession(
        headers={
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language": "en-US,en;q=0.9",
        },
        prefer_curl=True,
        timeout_s=18,
    ) as session:
        page_url = url
        page_text = ""
        try:
            resp = await session.request("GET", url, allow_redirects=True)
            page_url = resp.url
            if resp.status < 400:
                page_text = resp.text()
        except Exception:
            pass

        # Extract numeric Pin ID from expanded URL or page meta/canonical URL
        pin_id = None
        for candidate in (page_url, url):
            pm = re.search(r"/pin/(?:[^/?#]+--)?(\d{6,})", candidate)
            if pm:
                pin_id = pm.group(1)
                break
        if not pin_id and page_text:
            pm = re.search(r"/pin/(?:[^/?#\"']+--)?(\d{6,})", page_text)
            if pm:
                pin_id = pm.group(1)

        # Primary: official PinResource JSON endpoint (works reliably even on pin.it & image/story pins)
        if pin_id:
            try:
                api_url = (
                    "https://www.pinterest.com/resource/PinResource/get/?"
                    + urlencode({"data": json.dumps({"options": {"id": pin_id, "field_set_key": "detailed"}})})
                )
                api_resp = await session.request(
                    "GET",
                    api_url,
                    headers={
                        "X-Pinterest-PWS-Handler": "www/pin/[id].js",
                        "Accept": "application/json, text/javascript, */*; q=0.01",
                        "Referer": "https://www.pinterest.com/",
                    },
                    allow_redirects=True,
                )
                if api_resp.status < 400:
                    payload = api_resp.json()
                    pin_data = (payload.get("resource_response") or {}).get("data")
                    if isinstance(pin_data, dict):
                        # If external YouTube/Vimeo embed, let yt-dlp handle it cleanly
                        embed_src = ((pin_data.get("embed") or {}).get("src") or "").strip()
                        domain_s = (pin_data.get("domain") or "").strip().lower()
                        if embed_src and domain_s and domain_s != "uploaded by user":
                            return None
                        items = _extract_pinterest_items_from_data(pin_data, page_url)
                        if items:
                            return {
                                "host": "Pinterest",
                                "page_url": page_url,
                                "files": items,
                            }
            except Exception:
                pass

        # Fallback: parse hydrated HTML / __PWS_DATA__ / meta tags
        if page_text:
            clean_txt = (
                page_text.replace(r"\/", "/")
                .replace(r"\u002F", "/")
                .replace(r"\u002f", "/")
                .replace(r"\u0026", "&")
            )
            title = extract_clean_page_title(clean_txt) or f"pinterest_{pin_id or 'pin'}"
            for pat in (
                r'"url"\s*:\s*"(https?://v\d*\.pinimg\.com/videos/[^"]+\.mp4[^"]*)"',
                r'(https?://v\d*\.pinimg\.com/videos/[^\s"\'\\<>]+\.mp4(?:\?[^\s"\'\\<>]*)?)',
                r'"url"\s*:\s*"(https?://v\d*\.pinimg\.com/videos/[^"]+\.m3u8[^"]*)"',
                r'<meta[^>]+property=["\']og:video(?::secure_url)?["\'][^>]+content=["\']([^"\']+)["\']',
                r'<video[^>]+src=["\']([^"\']+)["\']',
            ):
                vm = re.search(pat, clean_txt, re.I)
                if vm:
                    vu = html_lib.unescape(vm.group(1))
                    is_hls = ".m3u8" in vu.lower()
                    return {
                        "host": "Pinterest",
                        "page_url": page_url,
                        "files": [
                            {
                                "id": pin_id or "pin_vid",
                                "title": title,
                                "filename": sanitize_filename(f"{title}.mp4"),
                                "url": vu,
                                "filesize": None,
                                "thumbnail": None,
                                "supports_resume": not is_hls,
                                "stream_kind": "media" if is_hls else "direct",
                                "content_type": "application/vnd.apple.mpegurl" if is_hls else "video/mp4",
                                "request_headers": {"Referer": page_url},
                            }
                        ],
                    }

            for pat in (
                r'"orig"\s*:\s*\{[^}]*"url"\s*:\s*"(https?://i\.pinimg\.com/originals/[^"]+)"',
                r'(https?://i\.pinimg\.com/originals/[^\s"\'\\<>]+\.(?:jpg|jpeg|png|webp|gif))',
                r'<meta[^>]+property=["\']og:image["\'][^>]+content=["\']([^"\']+)["\']',
            ):
                im = re.search(pat, clean_txt, re.I)
                if im:
                    iu = html_lib.unescape(im.group(1))
                    ext = Path(urlparse(iu).path).suffix.lower() or ".jpg"
                    return {
                        "host": "Pinterest",
                        "page_url": page_url,
                        "files": [
                            {
                                "id": pin_id or "pin_img",
                                "title": title,
                                "filename": sanitize_filename(f"{title}{ext}"),
                                "url": iu,
                                "filesize": None,
                                "thumbnail": iu,
                                "supports_resume": True,
                                "stream_kind": "direct",
                                "content_type": "image/jpeg",
                                "request_headers": {"Referer": page_url},
                            }
                        ],
                    }

    return None


_X_HOSTS = (
    "x.com",
    "twitter.com",
    "mobile.twitter.com",
    "fxtwitter.com",
    "vxtwitter.com",
    "fixupx.com",
    "twittpr.com",
    "t.co",
)


def is_x_twitter_url(url: str) -> bool:
    host = (urlparse(url).hostname or "").lower()
    return any(host == d or host.endswith(f".{d}") for d in _X_HOSTS)


def parse_fxtwitter_json(raw_json: str, source_url: str) -> Optional[dict[str, Any]]:
    try:
        root = json.loads(raw_json)
    except Exception:
        return None
    tweet = root.get("tweet") if isinstance(root, dict) else None
    if not isinstance(tweet, dict):
        return None
    author = ((tweet.get("author") or {}).get("screen_name")) or ""
    raw_text = re.sub(r"https?://t\.co/\S+", "", str(tweet.get("text") or "")).strip()
    title_stem = sanitize_filename(
        raw_text[:60] or (f"x_{author}_{tweet.get('id') or ''}" if author else "x_video"),
        "x_video",
    )
    media = tweet.get("media")
    if not isinstance(media, dict):
        return None
    all_items = [x for x in (media.get("all") or []) if isinstance(x, dict)]
    videos = [x for x in (media.get("videos") or []) if isinstance(x, dict)]
    photos = [x for x in (media.get("photos") or []) if isinstance(x, dict)]
    hdrs = {"User-Agent": USER_AGENT, "Referer": "https://x.com/"}

    def _pick_video(v_obj: dict[str, Any]) -> tuple[Optional[str], Optional[str]]:
        mp4s: list[tuple[int, str]] = []
        m3u8: Optional[str] = None
        for vo in (v_obj.get("variants") or v_obj.get("formats") or []):
            if not isinstance(vo, dict):
                continue
            u = str(vo.get("url") or "")
            if not u.startswith("http"):
                continue
            ct = str(vo.get("content_type") or "").lower()
            container = str(vo.get("container") or "").lower()
            if "m3u8" in container or "mpegurl" in ct or ".m3u8" in u.lower():
                if not m3u8:
                    m3u8 = u
                continue
            if container == "mp4" or "mp4" in ct or ".mp4" in u.lower():
                mp4s.append((int(vo.get("bitrate") or 0), u))
        mp4s.sort(key=lambda x: x[0], reverse=True)
        best_mp4 = mp4s[0][1] if mp4s else (str(v_obj["url"]) if str(v_obj.get("url") or "").startswith("http") else None)
        return best_mp4, m3u8

    candidates = all_items or (videos + photos)
    files: list[dict[str, Any]] = []
    for idx, item in enumerate(candidates):
        itype = str(item.get("type") or "").lower()
        is_vid = itype in ("video", "gif") or bool(item.get("variants") or item.get("formats"))
        if is_vid:
            best_mp4, m3u8 = _pick_video(item)
            u = best_mp4 or m3u8
            if not u:
                continue
            suffix = f"_{idx + 1}" if len(candidates) > 1 else ""
            files.append(
                {
                    "id": str(item.get("id") or f"vid_{idx}"),
                    "title": title_stem if not suffix else f"{title_stem}{suffix}",
                    "filename": sanitize_filename(f"{title_stem}{suffix}.mp4"),
                    "url": u,
                    "duration": item.get("duration"),
                    "thumbnail": item.get("thumbnail_url"),
                    "stream_kind": "direct" if best_mp4 else "media",
                    "supports_resume": bool(best_mp4),
                    "is_direct": bool(best_mp4),
                    "request_headers": hdrs,
                }
            )
        else:
            img_u = str(item.get("url") or "")
            if not img_u.startswith("http"):
                continue
            ext = urlparse(img_u).path.rsplit(".", 1)[-1] if "." in urlparse(img_u).path else "jpg"
            suffix = f"_{idx + 1}" if len(candidates) > 1 else ""
            files.append(
                {
                    "id": str(item.get("id") or f"img_{idx}"),
                    "title": title_stem if not suffix else f"{title_stem}{suffix}",
                    "filename": sanitize_filename(f"{title_stem}{suffix}.{ext}"),
                    "url": img_u,
                    "thumbnail": img_u,
                    "stream_kind": "direct",
                    "supports_resume": True,
                    "is_direct": True,
                    "request_headers": hdrs,
                }
            )
    if not files:
        return None
    return {"host": "x", "page_url": source_url, "files": files}


async def resolve_x_twitter(url: str) -> Optional[dict[str, Any]]:
    working = url
    timeout = aiohttp.ClientTimeout(total=12, connect=6)
    async with aiohttp.ClientSession(timeout=timeout, headers={"User-Agent": USER_AGENT}) as session:
        if "t.co" in (urlparse(working).hostname or "").lower():
            try:
                async with session.get(working, allow_redirects=True) as r0:
                    working = str(r0.url)
            except Exception:
                pass
        sm = re.search(r"/(?:status|statuses)/(\d+)", working)
        if not sm:
            return None
        sid = sm.group(1)
        for api_u in (
            f"https://api.fxtwitter.com/i/status/{sid}",
            f"https://api.vxtwitter.com/i/status/{sid}",
        ):
            try:
                async with session.get(api_u, headers={"Accept": "application/json"}) as resp:
                    if resp.status < 400:
                        txt = await resp.text(errors="ignore")
                        parsed = parse_fxtwitter_json(txt, url)
                        if parsed:
                            return parsed
            except Exception:
                continue
    return None


async def resolve_known_file_host(
    url: str,
    terabox_ndus: Optional[str] = None,
) -> Optional[dict[str, Any]]:
    """Dispatch to specialized native file-host & social resolvers when URL matches."""
    if is_terabox_url(url):
        return await resolve_terabox(url, ndus_cookie=terabox_ndus)
    if is_diskwala_url(url):
        return await resolve_diskwala(url)
    if is_x_twitter_url(url):
        return await resolve_x_twitter(url)
    host = (urlparse(url).hostname or "").lower()
    if "pinterest." in host or "pin.it" in host or "pinimg.com" in host:
        return await resolve_pinterest(url)
    if any(h == host or host.endswith(f".{h}") for h in FILECR_HOSTS):
        return await resolve_filecr_worker(url)
    if any(h == host or host.endswith(f".{h}") for h in XFILESHARING_HOSTS):
        return await resolve_xfilesharing(url)
    if "gofile.io" in host:
        return await resolve_gofile(url)
    if any(h in host for h in ("buzzheavier.com", "bzzhr.co", "fuckingfast.co")):
        return await resolve_buzzheavier(url)
    if "krakenfiles.com" in host:
        return await resolve_krakenfiles(url)
    return None


_IG_APP_ID = "936619743392459"
_IG_DOC_ID = "27130156389949648"
_IG_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"


def instagram_shortcode_to_pk(shortcode: str) -> Optional[str]:
    sc = (shortcode or "").strip()
    if not sc or any(ch not in _IG_ALPHABET for ch in sc):
        return None
    pk = 0
    for ch in sc:
        pk = pk * 64 + _IG_ALPHABET.index(ch)
    return str(pk)


def _find_xig_polaris_media(node: Any) -> Optional[dict[str, Any]]:
    if isinstance(node, dict):
        if "xig_polaris_media" in node and isinstance(node["xig_polaris_media"], dict):
            return node["xig_polaris_media"]
        for v in node.values():
            hit = _find_xig_polaris_media(v)
            if hit:
                return hit
    elif isinstance(node, list):
        for item in node:
            hit = _find_xig_polaris_media(item)
            if hit:
                return hit
    return None


def _extract_ig_product_items(product: dict[str, Any], page_url: str) -> list[dict[str, Any]]:
    cap_obj = product.get("caption")
    raw_cap = cap_obj.get("text") if isinstance(cap_obj, dict) else (cap_obj or "")
    first_line = (raw_cap or "").strip().splitlines()[0] if (raw_cap or "").strip() else ""
    base_title = sanitize_filename(
        first_line[:80] or f"instagram_{product.get('code') or 'media'}",
        "instagram_media",
    )
    items: list[dict[str, Any]] = []

    def _from_node(node: dict[str, Any], idx: int) -> Optional[dict[str, Any]]:
        vvs = node.get("video_versions") or []
        imgs = (node.get("image_versions2") or {}).get("candidates") or []
        thumb = imgs[0].get("url") if imgs and isinstance(imgs[0], dict) else node.get("display_uri")
        if vvs:
            best_v = max(
                (v for v in vvs if isinstance(v, dict) and v.get("url")),
                key=lambda v: ((v.get("width") or 0) * (v.get("height") or 0), v.get("type") or 0),
                default=None,
            )
            if best_v and best_v.get("url"):
                name = f"{base_title}_{idx + 1}.mp4" if idx >= 0 else f"{base_title}.mp4"
                return {
                    "id": str(node.get("pk") or node.get("id") or f"ig_{idx}"),
                    "title": base_title if idx < 0 else f"{base_title} ({idx + 1})",
                    "filename": sanitize_filename(name),
                    "url": str(best_v["url"]),
                    "content_type": "video/mp4",
                    "stream_kind": "direct",
                    "thumbnail": thumb,
                    "supports_resume": True,
                    "request_headers": {"Referer": page_url, "User-Agent": USER_AGENT},
                }
        if imgs:
            best_i = max(
                (im for im in imgs if isinstance(im, dict) and im.get("url")),
                key=lambda im: (im.get("width") or 0) * (im.get("height") or 0),
                default=None,
            )
            if best_i and best_i.get("url"):
                name = f"{base_title}_{idx + 1}.jpg" if idx >= 0 else f"{base_title}.jpg"
                return {
                    "id": str(node.get("pk") or node.get("id") or f"ig_img_{idx}"),
                    "title": base_title if idx < 0 else f"{base_title} ({idx + 1})",
                    "filename": sanitize_filename(name),
                    "url": str(best_i["url"]),
                    "content_type": "image/jpeg",
                    "stream_kind": "direct",
                    "thumbnail": str(best_i["url"]),
                    "supports_resume": True,
                    "request_headers": {"Referer": page_url, "User-Agent": USER_AGENT},
                }
        return None

    carousel = product.get("carousel_media") or []
    if isinstance(carousel, list) and carousel:
        for i, node in enumerate(carousel):
            if isinstance(node, dict):
                entry = _from_node(node, i)
                if entry:
                    items.append(entry)
    else:
        entry = _from_node(product, -1)
        if entry:
            items.append(entry)
    return items


async def resolve_instagram_media(url: str) -> Optional[dict[str, Any]]:
    """Extract Instagram Reels/Posts/TV/Carousels via curl_cffi Chrome TLS + Polaris GraphQL."""
    if not HAS_CURL_CFFI or CurlAsyncSession is None:
        return None
    try:
        async with CurlAsyncSession(impersonate="chrome", timeout=18) as cs:
            target_url = url
            # Expand /share/reel/... or /share/p/... redirect shortlinks first
            if "/share/" in target_url.lower():
                r_share = await cs.get(target_url, allow_redirects=True)
                target_url = str(r_share.url)
            parsed = urlparse(target_url)
            m = re.search(r"/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)", parsed.path)
            if not m:
                return None
            shortcode = m.group(1)
            media_id = instagram_shortcode_to_pk(shortcode)
            canon_url = f"https://www.instagram.com/reel/{shortcode}/" if "/reel" in parsed.path.lower() else f"https://www.instagram.com/p/{shortcode}/"
            if media_id:
                await cs.get(
                    f"https://www.instagram.com/api/v1/web/get_ruling_for_content/?content_type=MEDIA&target_id={media_id}",
                    headers={
                        "X-IG-App-ID": _IG_APP_ID,
                        "X-ASBD-ID": "359341",
                        "X-IG-WWW-Claim": "0",
                        "Origin": "https://www.instagram.com",
                        "Accept": "*/*",
                    },
                )
            csrf = cs.cookies.get("csrftoken") or ""
            rp = await cs.get(canon_url, allow_redirects=True)
            html_txt = rp.text or ""
            # 1. Fast path: parse ScheduledServerJS xig_polaris_media directly from page HTML
            for s_m in re.finditer(r'<script[^>]+type=["\']application/json["\'][^>]*>(.*?)</script>', html_txt, re.S | re.I):
                blob = s_m.group(1)
                if "xig_polaris_media" not in blob:
                    continue
                try:
                    data_obj = json.loads(blob)
                    media = _find_xig_polaris_media(data_obj)
                    product = (media or {}).get("if_not_gated_logged_out")
                    if isinstance(product, dict):
                        items = _extract_ig_product_items(product, canon_url)
                        if items:
                            return {"host": "instagram.com", "page_url": canon_url, "files": items}
                except Exception:
                    continue
            # 2. Polaris Logged-Out GraphQL query (doc_id=27130156389949648)
            lsd_m = re.search(r'"LSD",\[\],\{"token":"([^"]+)"', html_txt)
            lsd = lsd_m.group(1) if lsd_m else ""
            if media_id:
                gql_hdrs = {
                    "X-IG-App-ID": _IG_APP_ID,
                    "X-ASBD-ID": "359341",
                    "X-IG-WWW-Claim": "0",
                    "Origin": "https://www.instagram.com",
                    "Referer": canon_url,
                    "Accept": "*/*",
                    "X-FB-Friendly-Name": "PolarisLoggedOutDesktopWWWPostRootContentQuery",
                    "X-Requested-With": "XMLHttpRequest",
                }
                if csrf:
                    gql_hdrs["X-CSRFToken"] = csrf
                if lsd:
                    gql_hdrs["X-FB-LSD"] = lsd
                rg = await cs.post(
                    "https://www.instagram.com/api/graphql",
                    headers=gql_hdrs,
                    data={
                        "lsd": lsd,
                        "fb_api_caller_class": "RelayModern",
                        "fb_api_req_friendly_name": "PolarisLoggedOutDesktopWWWPostRootContentQuery",
                        "server_timestamps": "true",
                        "variables": json.dumps({"media_id": media_id}, separators=(",", ":")),
                        "doc_id": _IG_DOC_ID,
                    },
                )
                if rg.status_code == 200 and (rg.text or "").lstrip().startswith("{"):
                    data = rg.json()
                    media = ((data.get("data") or {}).get("xig_polaris_media")) or {}
                    product = media.get("if_not_gated_logged_out")
                    if isinstance(product, dict):
                        items = _extract_ig_product_items(product, canon_url)
                        if items:
                            return {"host": "instagram.com", "page_url": canon_url, "files": items}
    except Exception:
        return None
    return None


async def resolve_social_and_cloud_fallback(url: str) -> Optional[dict[str, Any]]:
    """Native fallback extractors for Meta (Instagram/Threads), Pinterest, Vimeo, Dailymotion, Douyin, Kuaishou, Bilibili."""
    parsed = urlparse(url)
    host = (parsed.hostname or "").lower()

    # 0. Dedicated Instagram Polaris GraphQL + ScheduledServerJS extractor (curl_cffi Chrome TLS)
    if "instagram.com" in host or "instagr.am" in host:
        ig_res = await resolve_instagram_media(url)
        if ig_res and ig_res.get("files"):
            first = ig_res["files"][0]
            return {
                "stream_kind": first.get("stream_kind") or "direct",
                "final_url": first["url"],
                "title": first.get("title") or "instagram_media",
                "filename": first.get("filename") or "instagram_media.mp4",
                "content_type": first.get("content_type") or "video/mp4",
                "supports_resume": True,
                "request_headers": first.get("request_headers") or {"Referer": ig_res.get("page_url") or url},
            }

    async with _SmartHttpSession(prefer_curl=True, timeout_s=18) as session:
        # 1. Vimeo player config (supports unlisted vimeo.com/<id>/<hash> links!)
        if "vimeo.com" in host:
            vm = re.search(r"/(?:video/)?(\d{5,})(?:/([A-Za-z0-9]{6,}))?", parsed.path)
            if vm:
                vid = vm.group(1)
                h_param = vm.group(2) or parse_qs(parsed.query).get("h", [None])[0]
                cfg_url = (
                    f"https://player.vimeo.com/video/{vid}/config?h={h_param}"
                    if h_param
                    else f"https://player.vimeo.com/video/{vid}/config"
                )
                try:
                    cr = await session.request(
                        "GET",
                        cfg_url,
                        headers={"Referer": "https://vimeo.com/"},
                    )
                    if cr.status < 400:
                        cfg = cr.json()
                        title = sanitize_filename(((cfg.get("video") or {}).get("title")) or f"vimeo_{vid}")
                        files = ((cfg.get("request") or {}).get("files") or {})
                        prog = sorted(files.get("progressive") or [], key=lambda x: x.get("height") or 0)
                        if prog:
                            best = prog[-1]
                            return {
                                "stream_kind": "direct",
                                "final_url": best["url"],
                                "title": title,
                                "filename": sanitize_filename(f"{title}.mp4"),
                                "content_type": "video/mp4",
                                "filesize": None,
                                "supports_resume": True,
                                "request_headers": {"Referer": "https://player.vimeo.com/"},
                            }
                        hls_cdns = (files.get("hls") or {}).get("cdns") or {}
                        for cdn in hls_cdns.values():
                            if isinstance(cdn, dict) and cdn.get("url"):
                                return {
                                    "stream_kind": "media",
                                    "final_url": cdn["url"],
                                    "title": title,
                                    "filename": sanitize_filename(f"{title}.mp4"),
                                    "content_type": "application/vnd.apple.mpegurl",
                                    "supports_resume": True,
                                    "request_headers": {"Referer": "https://player.vimeo.com/"},
                                }
                except Exception:
                    pass

        # 2. Dailymotion metadata API
        if "dailymotion.com" in host or "dai.ly" in host:
            dm_u = url
            if "dai.ly" in host:
                try:
                    r0 = await session.request("GET", url, allow_redirects=True)
                    dm_u = r0.url
                except Exception:
                    pass
            dm_m = re.search(r"(?:/video/|dai\.ly/)([A-Za-z0-9]+)", dm_u)
            if dm_m:
                vid = dm_m.group(1)
                try:
                    mr = await session.request(
                        "GET",
                        f"https://www.dailymotion.com/player/metadata/video/{vid}",
                        headers={"Referer": "https://www.dailymotion.com/"},
                    )
                    if mr.status < 400:
                        md = mr.json()
                        title = sanitize_filename(md.get("title") or f"dailymotion_{vid}")
                        quals = md.get("qualities") or {}
                        for qk in ("1080", "720", "480", "380", "auto"):
                            arr = quals.get(qk)
                            if isinstance(arr, list) and arr and isinstance(arr[0], dict) and arr[0].get("url"):
                                return {
                                    "stream_kind": "media",
                                    "final_url": arr[0]["url"],
                                    "title": title,
                                    "filename": sanitize_filename(f"{title}.mp4"),
                                    "content_type": "application/vnd.apple.mpegurl",
                                    "supports_resume": True,
                                    "request_headers": {"Referer": "https://www.dailymotion.com/"},
                                }
                except Exception:
                    pass

        # 3. Instagram & Threads (Reels/Posts embed & mobile fallback)
        if any(h in host for h in ("instagram.com", "instagr.am", "threads.net", "threads.com")):
            targets = [url]
            ig_m = re.search(r"/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)", parsed.path)
            if ig_m:
                targets.insert(0, f"https://www.instagram.com/reel/{ig_m.group(1)}/embed/captioned/")
            for tgt in targets:
                try:
                    ir = await session.request("GET", tgt, allow_redirects=True)
                    if ir.status >= 400:
                        continue
                    txt = ir.text().replace(r"\/", "/").replace(r"\u0026", "&")
                    title = extract_clean_page_title(txt) or "instagram_media"
                    for pat in (
                        r'"video_url"\s*:\s*"(https?://[^"]+)"',
                        r'"url"\s*:\s*"(https?://[^"]+\.mp4[^"]*)"',
                        r'<meta[^>]+property=["\']og:video(?::secure_url)?["\'][^>]+content=["\']([^"\']+)["\']',
                        r'<video[^>]+src=["\']([^"\']+)["\']',
                    ):
                        vm = re.search(pat, txt, re.I)
                        if vm:
                            v_u = html_lib.unescape(vm.group(1))
                            return {
                                "stream_kind": "direct",
                                "final_url": v_u,
                                "title": title,
                                "filename": sanitize_filename(f"{title}.mp4"),
                                "content_type": "video/mp4",
                                "supports_resume": True,
                                "request_headers": {"Referer": tgt},
                            }
                except Exception:
                    continue

        # 4. Pinterest / pin.it
        if "pinterest." in host or "pin.it" in host or "pinimg.com" in host:
            pin_res = await resolve_pinterest(url)
            if pin_res and pin_res.get("files"):
                first = pin_res["files"][0]
                return {
                    "stream_kind": first.get("stream_kind") or "direct",
                    "final_url": first["url"],
                    "title": first.get("title") or "pinterest_pin",
                    "filename": first.get("filename") or "pinterest_pin.mp4",
                    "content_type": first.get("content_type") or "video/mp4",
                    "filesize": first.get("filesize"),
                    "supports_resume": first.get("supports_resume", True),
                    "request_headers": first.get("request_headers") or {"Referer": pin_res.get("page_url") or url},
                }

        # 4.5. Facebook public Watch / Reel / Video fallback
        if any(h in host for h in ("facebook.com", "fb.watch", "fb.com", "fb.gg")):
            try:
                fr = await session.request(
                    "GET",
                    url,
                    headers={
                        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                        "Accept-Language": "en-US,en;q=0.9",
                    },
                    allow_redirects=True,
                )
                if fr.status < 400:
                    raw = (
                        fr.text()
                        .replace(r"\/", "/")
                        .replace(r"\u0025", "%")
                        .replace(r"\u0026", "&")
                        .replace("&amp;", "&")
                    )
                    title = extract_clean_page_title(raw) or "facebook_video"
                    for pat in (
                        r'"browser_native_hd_url"\s*:\s*"(https?://[^"]+)"',
                        r'"playable_url_quality_hd"\s*:\s*"(https?://[^"]+)"',
                        r'"browser_native_sd_url"\s*:\s*"(https?://[^"]+)"',
                        r'"playable_url"\s*:\s*"(https?://[^"]+)"',
                        r'<meta[^>]+property=["\']og:video(?::secure_url)?["\'][^>]+content=["\']([^"\']+)["\']',
                    ):
                        fm = re.search(pat, raw, re.I)
                        if fm:
                            v_u = html_lib.unescape(fm.group(1))
                            if "fbcdn.net" in v_u.lower() or ".mp4" in v_u.lower():
                                return {
                                    "stream_kind": "direct",
                                    "final_url": v_u,
                                    "title": title,
                                    "filename": sanitize_filename(f"{title}.mp4"),
                                    "content_type": "video/mp4",
                                    "supports_resume": True,
                                    "request_headers": {"Referer": fr.url},
                                }
            except Exception:
                pass

        # 5. Chinese media (Bilibili / b23.tv, Douyin / v.douyin.com, Kuaishou / v.kuaishou.com)
        if any(h in host for h in ("douyin.com", "iesdouyin.com", "kuaishou.com", "bilibili.com", "b23.tv")):
            try:
                cr = await session.request(
                    "GET",
                    url,
                    headers={
                        "User-Agent": "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
                    },
                    allow_redirects=True,
                )
                if cr.status < 400:
                    txt = (
                        cr.text()
                        .replace(r"\/", "/")
                        .replace(r"\u002F", "/")
                        .replace(r"\u002f", "/")
                        .replace(r"\u0026", "&")
                    )
                    title = extract_clean_page_title(txt) or "media_video"
                    for pat in (
                        r'"playAddr"\s*:\s*\[\s*\{\s*"src"\s*:\s*"(https?://[^"]+)"',
                        r'"videoUrl"\s*:\s*"(https?://[^"]+)"',
                        r'"play_url"\s*:\s*"(https?://[^"]+)"',
                        r'<video[^>]+src=["\']([^"\']+)["\']',
                    ):
                        cm = re.search(pat, txt, re.I)
                        if cm:
                            v_u = html_lib.unescape(cm.group(1))
                            return {
                                "stream_kind": "direct",
                                "final_url": v_u,
                                "title": title,
                                "filename": sanitize_filename(f"{title}.mp4"),
                                "content_type": "video/mp4",
                                "supports_resume": True,
                                "request_headers": {"Referer": cr.url},
                            }
            except Exception:
                pass

    return None
