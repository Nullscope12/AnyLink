from __future__ import annotations

import asyncio
import json
import mimetypes
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Any, Mapping, Optional
from urllib.parse import unquote, urlparse

import aiohttp

INVALID_WIN_CHARS = re.compile(r'[<>:"/\\|?*\x00-\x1f]')


def get_resource_root() -> Path:
    """Return the root directory containing bundled assets (PyInstaller _MEIPASS or repo root)."""
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return Path(sys._MEIPASS)  # type: ignore[attr-defined]
    return Path(__file__).resolve().parent.parent


def get_app_data_dir() -> Path:
    """Return writable persistent data dir (AppData in frozen Windows app, backend/data in dev)."""
    if getattr(sys, "frozen", False):
        local_app_data = os.environ.get("LOCALAPPDATA") or str(Path.home() / "AppData" / "Local")
        data_dir = Path(local_app_data) / "AnyLink" / "data"
    else:
        data_dir = Path(__file__).resolve().parent / "data"
    data_dir.mkdir(parents=True, exist_ok=True)
    return data_dir


def build_module_command(module_name: str, unbuffered: bool = False) -> list[str]:
    """Build subprocess prefix for running a Python module in both source and frozen builds."""
    if getattr(sys, "frozen", False):
        return [sys.executable, "--anylink-worker", module_name]
    flags = ["-u", "-m", module_name] if unbuffered else ["-m", module_name]
    return [sys.executable, *flags]


def get_default_downloads_dir() -> str:
    """Return the default downloads folder and ensure standard subfolders exist."""
    if getattr(sys, "frozen", False):
        downloads = Path.home() / "Downloads" / "AnyLink"
    else:
        project_root = Path(__file__).resolve().parent.parent
        downloads = project_root / "downloads"
    for sub in ("", "Music", "Videos", "Pictures", "Files"):
        (downloads / sub if sub else downloads).mkdir(parents=True, exist_ok=True)
    return str(downloads)


def sanitize_filename(name: str, fallback: str = "download") -> str:
    """Sanitize a filename so it is safe on Windows and POSIX filesystems."""
    cleaned = INVALID_WIN_CHARS.sub("_", name or "").strip().strip(".")
    cleaned = re.sub(r"\s+", " ", cleaned)
    if not cleaned:
        return fallback
    # Keep filenames within reasonable path length limits
    stem, ext = os.path.splitext(cleaned)
    if len(stem) > 140:
        stem = stem[:140].rstrip()
    return f"{stem}{ext}"


def unique_filepath(directory: str | Path, filename: str) -> Path:
    """Return a non-colliding file path in directory by appending (1), (2), etc."""
    target_dir = Path(directory)
    target_dir.mkdir(parents=True, exist_ok=True)
    safe = sanitize_filename(filename)
    candidate = target_dir / safe
    if not candidate.exists():
        return candidate
    stem, ext = os.path.splitext(safe)
    counter = 1
    while True:
        alt = target_dir / f"{stem} ({counter}){ext}"
        if not alt.exists():
            return alt
        counter += 1


def extract_filename_from_headers(
    url: str, headers: Mapping[str, str]
) -> str:
    """Derive a clean filename from Content-Disposition, URL path, and Content-Type."""
    cd = headers.get("Content-Disposition") or headers.get("content-disposition") or ""
    if cd:
        # RFC 5987 filename*=UTF-8''...
        match_star = re.search(r"filename\*\s*=\s*(?:UTF-8''|utf-8'')?([^;\r\n]+)", cd)
        if match_star:
            raw = unquote(match_star.group(1).strip().strip('"').strip("'"))
            if raw:
                return sanitize_filename(os.path.basename(raw))
        match_plain = re.search(r'filename\s*=\s*"([^"]+)"|filename\s*=\s*([^;\r\n]+)', cd)
        if match_plain:
            raw = unquote((match_plain.group(1) or match_plain.group(2) or "").strip())
            if raw:
                return sanitize_filename(os.path.basename(raw))

    parsed = urlparse(url)
    path_name = unquote(os.path.basename(parsed.path.rstrip("/")))
    content_type = (
        (headers.get("Content-Type") or headers.get("content-type") or "")
        .split(";")[0]
        .strip()
        .lower()
    )

    if path_name:
        safe = sanitize_filename(path_name)
        _, ext = os.path.splitext(safe)
        if not ext and content_type:
            guessed = mimetypes.guess_extension(content_type)
            if guessed:
                safe = f"{safe}{guessed}"
        return safe

    ext = mimetypes.guess_extension(content_type) if content_type else None
    host = (parsed.hostname or "download").replace("www.", "")
    return sanitize_filename(f"{host}_file{ext or ''}")


def is_html_content_type(content_type: Optional[str]) -> bool:
    if not content_type:
        return False
    ct = content_type.split(";")[0].strip().lower()
    return ct in ("text/html", "application/xhtml+xml")


def kill_process_tree(pid: int) -> None:
    """Terminate a process and all child processes cleanly (Windows & POSIX)."""
    if not pid:
        return
    if os.name == "nt":
        try:
            subprocess.run(
                ["taskkill", "/F", "/T", "/PID", str(pid)],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                check=False,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
        except Exception:
            pass
    else:
        import signal

        try:
            os.kill(pid, signal.SIGTERM)
        except Exception:
            pass


def find_browser_binary() -> Optional[str]:
    """Locate a local Chrome or Edge binary for headless JS rendering."""
    candidates = [
        r"C:\Program Files\Google\Chrome\Application\chrome.exe",
        r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
        r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
        r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
    ]
    for path in candidates:
        if Path(path).exists():
            return path
    for name in ("chrome", "google-chrome", "chromium", "msedge"):
        found = shutil.which(name)
        if found:
            return found
    return None


async def render_dom_with_browser(url: str, timeout_s: int = 16) -> Optional[str]:
    """Render a JS-heavy page using headless Chrome/Edge and return its DOM HTML."""
    browser = find_browser_binary()
    if not browser:
        return None
    try:
        creationflags = 0x08000000 if os.name == "nt" else 0
        proc = await asyncio.create_subprocess_exec(
            browser,
            "--headless=new",
            "--disable-gpu",
            "--no-sandbox",
            "--no-first-run",
            "--disable-background-networking",
            "--disable-component-update",
            "--disable-sync",
            "--disable-default-apps",
            "--disable-domain-reliability",
            "--metrics-recording-only",
            "--virtual-time-budget=3200",
            "--dump-dom",
            url,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL,
            creationflags=creationflags,
        )
        stdout, _ = await asyncio.wait_for(proc.communicate(), timeout=timeout_s)
        if proc.returncode == 0 and stdout:
            return stdout.decode("utf-8", errors="replace")
    except Exception:
        pass
    return None


def _pick_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


async def sniff_media_with_browser(
    url: str,
    referer: Optional[str] = None,
    wait_seconds: float = 5.5,
) -> Optional[dict[str, Any]]:
    """Open an embed/player URL in ephemeral headless Chrome/Edge via CDP and sniff real media requests."""
    browser = find_browser_binary()
    if not browser:
        return None

    port = _pick_free_port()
    profile_dir = Path(tempfile.mkdtemp(prefix="anylink_cdp_"))
    proc = None
    try:
        creationflags = 0x08000000 if os.name == "nt" else 0
        proc = await asyncio.create_subprocess_exec(
            browser,
            "--headless=new",
            "--disable-gpu",
            "--no-sandbox",
            "--no-first-run",
            "--disable-background-networking",
            "--disable-component-update",
            "--disable-sync",
            "--disable-default-apps",
            "--disable-domain-reliability",
            "--metrics-recording-only",
            "--disable-site-isolation-trials",
            "--disable-features=IsolateOrigins,site-per-process",
            "--mute-audio",
            "--autoplay-policy=no-user-gesture-required",
            f"--remote-debugging-port={port}",
            f"--user-data-dir={profile_dir}",
            "about:blank",
            stdout=asyncio.subprocess.DEVNULL,
            stderr=asyncio.subprocess.DEVNULL,
            creationflags=creationflags,
        )

        ws_url = None
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=3)) as http_sess:
            for _ in range(25):
                try:
                    async with http_sess.get(f"http://127.0.0.1:{port}/json/list") as resp:
                        if resp.status == 200:
                            targets = await resp.json()
                            for t in targets:
                                if t.get("type") == "page" and t.get("webSocketDebuggerUrl"):
                                    ws_url = t["webSocketDebuggerUrl"]
                                    break
                            if ws_url:
                                break
                except Exception:
                    await asyncio.sleep(0.15)

        if not ws_url:
            return None

        captured_streams: list[dict[str, Any]] = []
        seen_urls: set[str] = set()
        page_title = ""
        rendered_html = ""
        cookies_header = ""

        async with aiohttp.ClientSession() as ws_sess:
            async with ws_sess.ws_connect(ws_url, max_msg_size=16 * 1024 * 1024) as ws:
                cmd_id = 1

                async def send_cdp(method: str, params: Optional[dict[str, Any]] = None) -> int:
                    nonlocal cmd_id
                    cid = cmd_id
                    cmd_id += 1
                    await ws.send_json({"id": cid, "method": method, "params": params or {}})
                    return cid

                await send_cdp("Network.enable")
                await send_cdp("Page.enable")
                await send_cdp("Runtime.enable")
                await send_cdp(
                    "Target.setAutoAttach",
                    {"autoAttach": True, "waitForDebuggerOnStart": False, "flatten": True},
                )
                nav_params: dict[str, Any] = {"url": url}
                if referer:
                    nav_params["referrer"] = referer
                await send_cdp("Page.navigate", nav_params)

                # Wait while sniffing network & trigger click on common play overlays midway
                loop = asyncio.get_running_loop()
                deadline = loop.time() + wait_seconds
                clicked_play = False
                eval_title_id = None
                eval_html_id = None
                cookies_id = None

                while loop.time() < deadline:
                    remaining = max(0.05, deadline - loop.time())
                    if not clicked_play and remaining < (wait_seconds - 1.8):
                        clicked_play = True
                        await send_cdp(
                            "Runtime.evaluate",
                            {
                                "expression": """
                                (() => {
                                  const sels = ['.vjs-big-play-button', '.jw-icon-display', '.plyr__control--overlaid', '[aria-label*="play" i]', '.play-btn', '.play-button', 'video'];
                                  for (const s of sels) {
                                    const el = document.querySelector(s);
                                    if (el) { try { el.click(); } catch(e) {} }
                                  }
                                })()
                                """
                            },
                        )

                    try:
                        msg = await asyncio.wait_for(ws.receive_json(), timeout=min(0.4, remaining))
                    except asyncio.TimeoutError:
                        # Only break early if we captured a high-confidence HLS master or verified non-ad MP4
                        if clicked_play and any(s.get("is_hls") for s in captured_streams):
                            break
                        continue

                    method = msg.get("method")
                    params = msg.get("params") or {}
                    if method == "Network.requestWillBeSent":
                        req = params.get("request") or {}
                        r_url = req.get("url") or ""
                        _record_if_media(r_url, "", req.get("headers") or {}, captured_streams, seen_urls, 0)
                    elif method == "Network.responseReceived":
                        resp_obj = params.get("response") or {}
                        r_url = resp_obj.get("url") or ""
                        mime = (resp_obj.get("mimeType") or "").lower()
                        cl_hdr = (resp_obj.get("headers") or {}).get("Content-Length") or (resp_obj.get("headers") or {}).get("content-length") or "0"
                        cl_int = int(cl_hdr) if str(cl_hdr).isdigit() else 0
                        _record_if_media(
                            r_url, mime, resp_obj.get("requestHeaders") or {}, captured_streams, seen_urls, cl_int
                        )
                    elif msg.get("id") == eval_title_id:
                        page_title = str(((msg.get("result") or {}).get("result") or {}).get("value") or "")
                    elif msg.get("id") == eval_html_id:
                        rendered_html = str(((msg.get("result") or {}).get("result") or {}).get("value") or "")
                    elif msg.get("id") == cookies_id:
                        ck_list = (msg.get("result") or {}).get("cookies") or []
                        cookies_header = "; ".join(f"{c['name']}={c['value']}" for c in ck_list if c.get("name"))

                eval_title_id = await send_cdp("Runtime.evaluate", {"expression": "document.title", "returnByValue": True})
                eval_html_id = await send_cdp("Runtime.evaluate", {"expression": "document.documentElement.outerHTML", "returnByValue": True})
                cookies_id = await send_cdp("Network.getAllCookies")

                for _ in range(12):
                    try:
                        msg = await asyncio.wait_for(ws.receive_json(), timeout=0.35)
                        if msg.get("id") == eval_title_id:
                            page_title = str(((msg.get("result") or {}).get("result") or {}).get("value") or "")
                        elif msg.get("id") == eval_html_id:
                            rendered_html = str(((msg.get("result") or {}).get("result") or {}).get("value") or "")
                        elif msg.get("id") == cookies_id:
                            ck_list = (msg.get("result") or {}).get("cookies") or []
                            cookies_header = "; ".join(f"{c['name']}={c['value']}" for c in ck_list if c.get("name"))
                        if page_title and rendered_html and cookies_header is not None:
                            if msg.get("id") in (eval_title_id, eval_html_id, cookies_id):
                                pass
                    except asyncio.TimeoutError:
                        break

        return {
            "streams": captured_streams,
            "page_title": page_title.strip(),
            "rendered_html": rendered_html,
            "cookie_header": cookies_header,
        }
    except Exception:
        return None
    finally:
        if proc and proc.pid:
            kill_process_tree(proc.pid)
        shutil.rmtree(profile_dir, ignore_errors=True)


def _record_if_media(
    r_url: str,
    mime: str,
    req_headers: dict[str, Any],
    captured: list[dict[str, Any]],
    seen: set[str],
    content_length: int = 0,
) -> None:
    if not r_url.startswith(("http://", "https://")):
        return
    lower = r_url.lower()
    ext = Path(urlparse(r_url).path).suffix.lower()
    if ext in (".ts", ".m4s", ".vtt", ".srt", ".jpg", ".jpeg", ".png", ".webp", ".gif", ".css", ".js", ".woff", ".woff2"):
        return
    # Skip tiny blank/beacon/ad placeholders when Content-Length is known and < 16 KB
    if content_length and content_length < 16384 and ext not in (".m3u8", ".mpd"):
        return
    if any(ad in lower for ad in ("doubleclick.net", "googlesyndication", "/ads/", "vast.xml", "preroll")):
        return
    is_hls = ext in (".m3u8", ".mpd") or mime in (
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "application/dash+xml",
        "audio/mpegurl",
    )
    is_direct_vid = ext in (".mp4", ".webm", ".mov", ".m4v", ".mkv") or mime.startswith("video/")
    if not (is_hls or is_direct_vid):
        return
    if r_url in seen:
        # Update content_length if responseReceived gave us exact size
        if content_length:
            for item in captured:
                if item["url"] == r_url and content_length > item.get("size", 0):
                    item["size"] = content_length
        return
    seen.add(r_url)
    captured.append(
        {
            "url": r_url,
            "is_hls": is_hls,
            "mime": mime,
            "size": content_length,
            "referer": req_headers.get("Referer") or req_headers.get("referer") or "",
            "origin": req_headers.get("Origin") or req_headers.get("origin") or "",
        }
    )
