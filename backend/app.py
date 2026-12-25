from __future__ import annotations

import asyncio
import atexit
from contextlib import asynccontextmanager
import mimetypes
import os
import re
import shutil
import subprocess
import sys
import uuid
from pathlib import Path
from typing import Any
from urllib.parse import quote, urljoin

import aiohttp
from fastapi import FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, Response, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

BACKEND_DIR = Path(__file__).resolve().parent
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

from downloader import DownloadManager
from models import BatchCreateRequest, CreateDownloadRequest, ProbeRequest, SiteScanRequest
from resolver import CaptchaBlockedError, classify_stream_bytes, with_origin_if_needed
from scanner import scan_website_videos
from utils import get_resource_root

manager = DownloadManager()
active_scan_cancel: asyncio.Event | None = None
_inline_streams: dict[str, dict[str, Any]] = {}
_desktop_pick_folder_cb: Any = None
_desktop_show_cb: Any = None


def _clear_all_ephemeral() -> None:
    _inline_streams.clear()
    manager.clear_session_data()


atexit.register(_clear_all_ephemeral)


def set_desktop_callbacks(pick_folder_cb: Any = None, show_window_cb: Any = None) -> None:
    """Register native desktop window callbacks when running inside the Windows app shell."""
    global _desktop_pick_folder_cb, _desktop_show_cb
    _desktop_pick_folder_cb = pick_folder_cb
    _desktop_show_cb = show_window_cb


@asynccontextmanager
async def lifespan(_app: FastAPI):
    yield
    _clear_all_ephemeral()


app = FastAPI(title="AnyLink Universal Downloader", version="2.0.0", lifespan=lifespan)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


class InlineStreamRequest(BaseModel):
    url: str
    audio_only: bool = False
    target_url: str | None = None
    title: str | None = None
    request_headers: dict[str, str] | None = None


class SettingsUpdate(BaseModel):
    save_dir: str | None = None
    theme: str | None = None
    default_mp3_bitrate: str | None = None
    max_concurrent: int | None = None
    speed_limit_kbps: int | None = None
    turbo_threads: int | None = None
    auto_sort_folders: bool | None = None
    site_scanner_enabled: bool | None = None
    custom_theme: dict[str, Any] | None = None
    terabox_ndus: str | None = None


@app.get("/api/health")
async def health() -> dict[str, Any]:
    return {
        "status": "ok",
        "service": "AnyLink",
        "version": "2.0.0",
        "desktop": bool(_desktop_show_cb or _desktop_pick_folder_cb),
    }


@app.post("/api/desktop/show")
async def desktop_show_window() -> dict[str, Any]:
    """Bring the desktop window to front (used by single-instance launcher)."""
    if _desktop_show_cb:
        await asyncio.to_thread(_desktop_show_cb)
        return {"ok": True}
    return {"ok": False}


@app.post("/api/probe")
async def probe_link(req: ProbeRequest):
    try:
        return await manager.probe_url(req.url)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:
        raise HTTPException(status_code=500, detail=str(exc)) from exc


@app.post("/api/scan-site")
async def scan_site(req: SiteScanRequest):
    global active_scan_cancel
    if not manager.settings.site_scanner_enabled:
        raise HTTPException(
            status_code=403,
            detail="Site Video Scanner is disabled. Toggle it on in Settings first.",
        )
    cancel_evt = asyncio.Event()
    active_scan_cancel = cancel_evt

    async def on_progress(info: dict[str, Any]) -> None:
        event = {"type": "scan_progress", **info}
        for cb in list(manager._listeners):
            try:
                await cb(event)
            except Exception:
                pass

    try:
        max_p = 0 if req.max_pages == 0 else max(1, min(1000, req.max_pages))
        return await scan_website_videos(
            req.url,
            deep_scan=req.deep_scan,
            max_pages=max_p,
            on_progress=on_progress,
            cancel_event=cancel_evt,
        )
    except CaptchaBlockedError as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:
        raise HTTPException(status_code=500, detail=str(exc)) from exc
    finally:
        if active_scan_cancel is cancel_evt:
            active_scan_cancel = None


@app.post("/api/scan-site/stop")
async def stop_scan_site():
    if active_scan_cancel is not None:
        active_scan_cancel.set()
        return {"stopping": True}
    return {"stopping": False}


@app.get("/api/downloads")
async def list_downloads():
    return [j.model_dump() for j in manager.list_jobs()]


@app.post("/api/downloads")
async def start_download(req: CreateDownloadRequest):
    try:
        job = await manager.create_download(req)
        return job.model_dump()
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:
        raise HTTPException(status_code=500, detail=str(exc)) from exc


@app.post("/api/downloads/batch")
async def start_batch_downloads(req: BatchCreateRequest):
    created = []
    errors = []
    for raw_url in req.urls:
        u = raw_url.strip()
        if not u:
            continue
        try:
            job = await manager.create_download(
                CreateDownloadRequest(
                    url=u,
                    mode=req.mode,
                    mp3_bitrate=req.mp3_bitrate,
                    download_subtitles=req.download_subtitles,
                    save_thumbnail=req.save_thumbnail,
                )
            )
            created.append(job.model_dump())
        except Exception as exc:
            errors.append({"url": u, "error": str(exc)})
    return {"created": created, "errors": errors}


@app.post("/api/downloads/pause-all")
async def pause_all():
    count = await manager.pause_all()
    return {"paused": count}


@app.post("/api/downloads/resume-all")
async def resume_all():
    count = await manager.resume_all()
    return {"resumed": count}


@app.post("/api/downloads/retry-all")
async def retry_all():
    count = await manager.retry_all()
    return {"retried": count}


@app.post("/api/downloads/{job_id}/pause")
async def pause_download(job_id: str):
    try:
        job = await manager.pause_job(job_id)
        return job.model_dump()
    except KeyError as exc:
        raise HTTPException(status_code=404, detail="Download not found") from exc


@app.post("/api/downloads/{job_id}/resume")
async def resume_download(job_id: str):
    try:
        job = await manager.resume_job(job_id)
        return job.model_dump()
    except KeyError as exc:
        raise HTTPException(status_code=404, detail="Download not found") from exc


@app.post("/api/downloads/{job_id}/cancel")
async def cancel_download(job_id: str):
    try:
        job = await manager.cancel_job(job_id)
        return job.model_dump()
    except KeyError as exc:
        raise HTTPException(status_code=404, detail="Download not found") from exc


@app.delete("/api/downloads/{job_id}")
async def delete_download(job_id: str, delete_file: bool = False):
    try:
        await manager.delete_job(job_id, delete_file=delete_file)
        return {"ok": True}
    except KeyError as exc:
        raise HTTPException(status_code=404, detail="Download not found") from exc


@app.post("/api/downloads/clear-completed")
async def clear_completed():
    to_remove = [
        j.id
        for j in manager.list_jobs()
        if j.status in ("completed", "cancelled", "error")
    ]
    for jid in to_remove:
        await manager.delete_job(jid, delete_file=False)
    return {"removed": len(to_remove)}


@app.get("/api/downloads/{job_id}/stream")
async def stream_media(job_id: str):
    """Stream a completed audio/video file for the In-App Mini Player."""
    job = manager.jobs.get(job_id)
    if not job or not job.filepath or not Path(job.filepath).exists():
        raise HTTPException(status_code=404, detail="File not found")
    media_type, _ = mimetypes.guess_type(job.filepath)
    return FileResponse(
        path=job.filepath,
        media_type=media_type or "application/octet-stream",
        filename=Path(job.filepath).name,
    )


def _rewrite_m3u8_manifest(manifest_text: str, base_url: str, stream_id: str) -> str:
    """Rewrite HLS playlist segment & variant URIs so requests pass through AnyLink proxy."""
    out_lines: list[str] = []
    for raw_line in manifest_text.splitlines():
        line = raw_line.strip()
        if not line:
            out_lines.append(raw_line)
            continue
        if line.startswith("#"):
            # Rewrite URI="..." inside #EXT-X-KEY / #EXT-X-MAP / #EXT-X-MEDIA
            def _sub_uri(m: re.Match[str]) -> str:
                abs_u = urljoin(base_url, m.group(1))
                return f'URI="/api/inline-stream/{stream_id}/sub?u={quote(abs_u, safe="")}"'
            out_lines.append(re.sub(r'URI="([^"]+)"', _sub_uri, raw_line))
        else:
            abs_u = urljoin(base_url, line)
            out_lines.append(f"/api/inline-stream/{stream_id}/sub?u={quote(abs_u, safe='')}")
    return "\n".join(out_lines) + "\n"


async def _proxy_media_response(
    target_url: str,
    headers: dict[str, str],
    request: Request,
    stream_id: str,
):
    upstream_hdrs = with_origin_if_needed(headers)
    range_hdr = request.headers.get("range")
    if range_hdr:
        upstream_hdrs["Range"] = range_hdr

    timeout = aiohttp.ClientTimeout(total=None, connect=15, sock_read=30)
    session = aiohttp.ClientSession(timeout=timeout)
    try:
        resp = await session.get(target_url, headers=upstream_hdrs, allow_redirects=True)
        if resp.status >= 400:
            await resp.release()
            await session.close()
            raise HTTPException(status_code=502, detail=f"Upstream media returned HTTP {resp.status}")

        ct = (resp.headers.get("Content-Type") or "").split(";")[0].strip().lower()
        final_u = str(resp.url)
        first_chunk = await resp.content.read(1024)
        detected_kind = classify_stream_bytes(final_u, ct, first_chunk)
        if detected_kind == "hls":
            rest = await resp.content.read()
            text = (first_chunk + rest).decode("utf-8", errors="replace")
            await resp.release()
            await session.close()
            rewritten = _rewrite_m3u8_manifest(text, final_u, stream_id)
            return Response(
                content=rewritten,
                media_type="application/vnd.apple.mpegurl",
                headers={"Cache-Control": "no-store"},
            )

        out_headers: dict[str, str] = {}
        for h_name in ("Content-Length", "Content-Range", "Accept-Ranges"):
            h_val = resp.headers.get(h_name)
            if h_val:
                out_headers[h_name] = h_val
        if "Accept-Ranges" not in out_headers:
            out_headers["Accept-Ranges"] = "bytes"
        out_ct = ct or mimetypes.guess_type(final_u)[0] or "video/mp4"

        async def _iter_chunks():
            try:
                if first_chunk:
                    yield first_chunk
                async for chunk in resp.content.iter_chunked(65536):
                    if chunk:
                        yield chunk
            finally:
                await resp.release()
                await session.close()

        return StreamingResponse(
            _iter_chunks(),
            status_code=resp.status,
            media_type=out_ct,
            headers=out_headers,
        )
    except HTTPException:
        raise
    except Exception as exc:
        await session.close()
        raise HTTPException(status_code=502, detail=f"Stream error: {exc}") from exc


@app.post("/api/inline-stream")
async def create_inline_stream(req: InlineStreamRequest):
    """Resolve a remote video/audio/host link for instant inline playback without saving."""
    try:
        resolved = await manager.resolve_inline_stream(
            req.url,
            audio_only=req.audio_only,
            target_url=req.target_url,
            title=req.title,
            request_headers=req.request_headers,
        )
    except CaptchaBlockedError as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc
    except Exception as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc

    stream_id = uuid.uuid4().hex[:12]
    _inline_streams[stream_id] = resolved
    return {
        "stream_id": stream_id,
        "stream_url": f"/api/inline-stream/{stream_id}",
        "title": resolved["title"],
        "filename": resolved["filename"],
        "is_video": resolved["is_video"],
        "is_hls": resolved["is_hls"],
        "thumbnail": resolved["thumbnail"],
        "duration": resolved.get("duration"),
        "extractor": resolved["extractor"],
        "source_url": resolved["source_url"],
    }


async def _mux_av_stream_response(
    video_url: str,
    audio_url: str,
    headers: dict[str, str],
):
    """Live-mux separate video & audio streams (e.g. YouTube 1080p) into fragmented MP4 without saving to disk."""
    ffmpeg_bin = shutil.which("ffmpeg")
    if not ffmpeg_bin:
        raise HTTPException(status_code=500, detail="FFmpeg not available to mux inline stream")

    hdr_lines = [
        f"User-Agent: {headers.get('User-Agent') or 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36'}"
    ]
    for k, v in (headers or {}).items():
        if v and k.lower() not in ("user-agent", "host", "range"):
            hdr_lines.append(f"{k}: {v}")
    hdr_arg = "\r\n".join(hdr_lines) + "\r\n"

    cmd = [
        ffmpeg_bin,
        "-loglevel",
        "error",
        "-headers",
        hdr_arg,
        "-i",
        video_url,
        "-headers",
        hdr_arg,
        "-i",
        audio_url,
        "-map",
        "0:v:0",
        "-map",
        "1:a:0",
        "-c:v",
        "copy",
        "-c:a",
        "aac",
        "-f",
        "mp4",
        "-movflags",
        "frag_keyframe+empty_moov+default_base_moof",
        "pipe:1",
    ]
    creationflags = 0x08000000 if os.name == "nt" else 0
    proc = await asyncio.create_subprocess_exec(
        *cmd,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
        creationflags=creationflags,
    )

    async def _iter_mux():
        assert proc.stdout is not None
        try:
            while True:
                chunk = await proc.stdout.read(65536)
                if not chunk:
                    break
                yield chunk
        finally:
            if proc.returncode is None:
                try:
                    proc.kill()
                except Exception:
                    pass
            await proc.wait()

    return StreamingResponse(
        _iter_mux(),
        media_type="video/mp4",
        headers={"Cache-Control": "no-store"},
    )


@app.get("/api/inline-stream/{stream_id}")
async def serve_inline_stream(stream_id: str, request: Request):
    info = _inline_streams.get(stream_id)
    if not info:
        raise HTTPException(status_code=404, detail="Stream expired or not found")
    if info.get("audio_url"):
        return await _mux_av_stream_response(
            info["target_url"], info["audio_url"], info.get("request_headers") or {}
        )
    return await _proxy_media_response(
        info["target_url"], info.get("request_headers") or {}, request, stream_id
    )


@app.get("/api/inline-stream/{stream_id}/sub")
async def serve_inline_stream_sub(stream_id: str, u: str, request: Request):
    info = _inline_streams.get(stream_id)
    if not info:
        raise HTTPException(status_code=404, detail="Stream expired or not found")
    if not u.startswith(("http://", "https://")):
        raise HTTPException(status_code=400, detail="Invalid stream URL")
    return await _proxy_media_response(
        u, info.get("request_headers") or {}, request, stream_id
    )


@app.post("/api/downloads/{job_id}/open-folder")
async def open_folder(job_id: str):
    job = manager.jobs.get(job_id)
    if not job:
        raise HTTPException(status_code=404, detail="Download not found")
    target = Path(job.filepath) if job.filepath else Path(job.save_dir)
    if os.name == "nt":
        if target.is_file():
            subprocess.Popen(["explorer", "/select,", str(target)])
        else:
            folder = target if target.is_dir() else Path(job.save_dir)
            subprocess.Popen(["explorer", str(folder)])
    return {"ok": True}


@app.post("/api/downloads/{job_id}/open-file")
async def open_file(job_id: str):
    job = manager.jobs.get(job_id)
    if not job or not job.filepath or not Path(job.filepath).exists():
        raise HTTPException(status_code=404, detail="Downloaded file not found")
    if os.name == "nt":
        os.startfile(job.filepath)  # type: ignore[attr-defined]
    return {"ok": True}


@app.get("/api/settings")
async def get_settings():
    data = manager.settings.model_dump()
    data["has_terabox_cookie"] = bool(manager.session_terabox_ndus)
    return data


@app.post("/api/settings")
async def update_settings(payload: SettingsUpdate):
    updates = payload.model_dump(exclude_none=True)
    if "terabox_ndus" in updates:
        manager.session_terabox_ndus = updates.pop("terabox_ndus").strip()
    updated = manager.update_settings(updates)
    data = updated.model_dump()
    data["has_terabox_cookie"] = bool(manager.session_terabox_ndus)
    return data


@app.get("/api/extension/info")
async def extension_info():
    ext_dir = get_resource_root() / "extension"
    if not ext_dir.exists():
        ext_dir = BACKEND_DIR.parent / "extension"
    return {
        "path": str(ext_dir),
        "exists": ext_dir.exists(),
    }


@app.post("/api/pick-folder")
async def pick_folder():
    """Open a native OS folder selection dialog and return the chosen path."""
    if _desktop_pick_folder_cb is not None:
        chosen = await asyncio.to_thread(_desktop_pick_folder_cb, manager.settings.save_dir)
        if chosen:
            manager.update_settings({"save_dir": chosen})
        return {"save_dir": chosen or manager.settings.save_dir, "changed": bool(chosen)}

    def _browse_sync() -> str:
        if os.name == "nt":
            ps_script = (
                "Add-Type -AssemblyName System.Windows.Forms; "
                "$f = New-Object System.Windows.Forms.FolderBrowserDialog; "
                "$f.Description = 'Select AnyLink Download Folder'; "
                "$f.UseDescriptionForTitle = $true; "
                f"$f.SelectedPath = '{manager.settings.save_dir.replace(chr(39), chr(39)*2)}'; "
                "if ($f.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) { Write-Output $f.SelectedPath }"
            )
            res = subprocess.run(
                ["powershell", "-NoProfile", "-STA", "-Command", ps_script],
                capture_output=True,
                text=True,
                timeout=120,
                creationflags=0x08000000,
            )
            return res.stdout.strip()
        return ""

    chosen = await asyncio.to_thread(_browse_sync)
    if chosen:
        manager.update_settings({"save_dir": chosen})
    return {"save_dir": chosen or manager.settings.save_dir, "changed": bool(chosen)}


@app.websocket("/ws")
async def websocket_endpoint(websocket: WebSocket):
    await websocket.accept()
    queue: asyncio.Queue[dict[str, Any]] = asyncio.Queue()

    async def listener(event: dict[str, Any]) -> None:
        await queue.put(event)

    manager.add_listener(listener)
    try:
        settings_payload = manager.settings.model_dump()
        settings_payload["has_terabox_cookie"] = bool(manager.session_terabox_ndus)
        await websocket.send_json(
            {
                "type": "initial_state",
                "session_id": manager.session_id,
                "jobs": [j.model_dump() for j in manager.list_jobs()],
                "settings": settings_payload,
            }
        )

        async def sender() -> None:
            while True:
                msg = await queue.get()
                await websocket.send_json(msg)

        async def receiver() -> None:
            try:
                while True:
                    await websocket.receive_text()
            except WebSocketDisconnect:
                pass

        sender_task = asyncio.create_task(sender())
        receiver_task = asyncio.create_task(receiver())
        done, pending = await asyncio.wait(
            [sender_task, receiver_task], return_when=asyncio.FIRST_COMPLETED
        )
        for task in pending:
            task.cancel()
        await asyncio.gather(*done, *pending, return_exceptions=True)
    except WebSocketDisconnect:
        pass
    finally:
        manager.remove_listener(listener)


# Serve built React frontend in production
DIST_DIR = get_resource_root() / "frontend" / "dist"
if not DIST_DIR.exists():
    DIST_DIR = BACKEND_DIR.parent / "frontend" / "dist"
if DIST_DIR.exists():
    assets_dir = DIST_DIR / "assets"
    if assets_dir.exists():
        app.mount("/assets", StaticFiles(directory=str(assets_dir)), name="assets")

    @app.get("/{full_path:path}")
    async def serve_spa(full_path: str):
        if full_path.startswith("api/") or full_path == "ws":
            raise HTTPException(status_code=404, detail="Not found")
        candidate = DIST_DIR / full_path
        if full_path and candidate.is_file():
            return FileResponse(str(candidate))
        return FileResponse(str(DIST_DIR / "index.html"))
