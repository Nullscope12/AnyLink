from __future__ import annotations

import asyncio
import hashlib
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
from pathlib import Path

import aiohttp
from aiohttp import web
import uvicorn

BACKEND_DIR = Path(__file__).resolve().parents[1]
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

import downloader  # noqa: E402
from models import CreateDownloadRequest  # noqa: E402


def _make_range_app(payload: bytes) -> web.Application:
    async def handle_file(request: web.Request) -> web.StreamResponse:
        total = len(payload)
        range_hdr = request.headers.get("Range")
        if request.method == "HEAD":
            return web.Response(
                status=200,
                headers={
                    "Content-Length": str(total),
                    "Accept-Ranges": "bytes",
                    "Content-Type": "application/octet-stream",
                    "Content-Disposition": 'attachment; filename="sample_archive.bin"',
                },
            )
        if range_hdr and range_hdr.startswith("bytes="):
            spec = range_hdr.split("=", 1)[1]
            start_s, end_s = (spec.split("-", 1) + [""])[:2]
            start = int(start_s) if start_s else 0
            end = int(end_s) if end_s else total - 1
            end = min(end, total - 1)
            if start >= total:
                return web.Response(
                    status=416,
                    headers={"Content-Range": f"bytes */{total}"},
                )
            chunk_data = payload[start : end + 1]
            resp = web.StreamResponse(
                status=206,
                headers={
                    "Content-Length": str(len(chunk_data)),
                    "Content-Range": f"bytes {start}-{end}/{total}",
                    "Accept-Ranges": "bytes",
                    "Content-Type": "application/octet-stream",
                },
            )
            await resp.prepare(request)
            pos = 0
            while pos < len(chunk_data):
                await resp.write(chunk_data[pos : pos + 65536])
                pos += 65536
                await asyncio.sleep(0.01)
            await resp.write_eof()
            return resp

        resp = web.StreamResponse(
            status=200,
            headers={
                "Content-Length": str(total),
                "Accept-Ranges": "bytes",
                "Content-Type": "application/octet-stream",
            },
        )
        await resp.prepare(request)
        pos = 0
        while pos < total:
            await resp.write(payload[pos : pos + 65536])
            pos += 65536
            await asyncio.sleep(0.01)
        await resp.write_eof()
        return resp

    async def handle_video(request: web.Request) -> web.FileResponse:
        return web.FileResponse(request.app["video_path"])

    async def handle_landing_page(request: web.Request) -> web.Response:
        if request.query.get("pt") == "token123":
            raise web.HTTPFound("/sample.bin")
        html = """<!doctype html><html><body>
        <script>
        var link = "<a href='/landing/archive.rar?pt=token123'>DOWNLOAD NOW</a>";
        </script>
        </body></html>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_site_home(request: web.Request) -> web.Response:
        html = """<!doctype html><html><head><title>Course Hub</title></head><body>
        <video title="Intro Lesson" src="/clip.mp4"></video>
        <a href="/videos/lesson-2">Lesson 2</a>
        </body></html>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_site_lesson(request: web.Request) -> web.Response:
        html = """<!doctype html><html><head><title>Lesson 2</title></head><body>
        <iframe title="Bonus Stream" src="https://www.youtube.com/embed/dQw4w9WgXcQ"></iframe>
        <a href="/extra_demo.mp4">Download Extra Demo</a>
        </body></html>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_custom_embed(request: web.Request) -> web.Response:
        html = """<!doctype html><html><head><title>Custom Embed 22340</title></head><body>
        <script>
        player.setup({ file: "/clip.mp4", type: "mp4" });
        </script>
        </body></html>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_dynamic_embed(request: web.Request) -> web.Response:
        # Simulates a JS player that fetches the stream dynamically at runtime (exercises CDP sniffer!)
        html = """<!doctype html><html><head><title>Dynamic Fetch Player</title></head><body>
        <video id="v" controls autoplay muted></video>
        <script>
        fetch('/api/stream_info').then(r => r.json()).then(d => {
          document.getElementById('v').src = d.stream;
          document.getElementById('v').load();
        });
        </script>
        </body></html>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_stream_info(request: web.Request) -> web.Response:
        return web.json_response({"stream": "/clip.mp4"})

    async def handle_picture(request: web.Request) -> web.Response:
        png_bytes = b"\x89PNG\r\n\x1a\n" + os.urandom(256)
        return web.Response(
            body=png_bytes,
            headers={
                "Content-Type": "image/png",
                "Content-Disposition": 'attachment; filename="Sunset_Photo_4K.png"',
            },
        )

    async def handle_paginated_catalog(request: web.Request) -> web.Response:
        page = int(request.query.get("page", "1"))
        items = "".join(
            f'<a href="/embed/{page * 100 + i}">Catalog Video {page}-{i}</a>'
            for i in range(1, 7)
        )
        next_link = f'<a rel="next" href="/catalog?page={page + 1}">Next</a>' if page < 5 else ""
        return web.Response(
            text=f"<!doctype html><html><body>{items}{next_link}</body></html>",
            content_type="text/html",
        )

    async def handle_sitemap(request: web.Request) -> web.Response:
        host = request.host
        xml = f"""<?xml version="1.0" encoding="UTF-8"?>
        <urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
          <url><loc>http://{host}/sitemap_page</loc></url>
        </urlset>"""
        return web.Response(text=xml, content_type="application/xml")

    async def handle_sitemap_page(request: web.Request) -> web.Response:
        html = """<!doctype html><html><head><title>Sitemap Video</title></head><body>
        <script id="__NEXT_DATA__" type="application/json">{"title": "NextJS Hidden Video", "url": "https://streamable.com/abc123"}</script>
        </body></html>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_seg0(request: web.Request) -> web.FileResponse:
        return web.FileResponse(request.app["seg_path"])

    async def handle_hls_noext(request: web.Request) -> web.Response:
        m3u8 = (
            "#EXTM3U\n"
            "#EXT-X-VERSION:3\n"
            "#EXT-X-TARGETDURATION:4\n"
            "#EXTINF:2.0,\n"
            "/seg0.ts\n"
            "#EXT-X-ENDLIST\n"
        )
        return web.Response(text=m3u8, content_type="application/octet-stream")

    async def handle_empty_video(request: web.Request) -> web.Response:
        return web.Response(
            body=b"",
            headers={"Content-Type": "video/mp4", "Content-Length": "0"},
        )

    async def handle_oopif_outer(request: web.Request) -> web.Response:
        port = request.url.port
        html = f"""<!doctype html><html><head><title>Outer CrossOrigin Frame</title></head><body>
        <iframe src="http://localhost:{port}/embed/22340" allowfullscreen></iframe>
        </body></html>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_terabox_page(request: web.Request) -> web.Response:
        html = """<!doctype html><html><script>
        var s = "fn%28%22TEST_JSTOKEN_1234567890ABCDEF%22%29";
        var log = "dp-logid=9876543210123456";
        </script></html>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_terabox_list(request: web.Request) -> web.Response:
        shorturl = request.query.get("shorturl")
        if shorturl == "1PreviewOnlyShare":
            return web.json_response(
                {
                    "errno": 0,
                    "list": [
                        {
                            "fs_id": 2002,
                            "server_filename": "Short_Preview_Test.mp4",
                            "size": 50_000_000,
                            "isdir": 0,
                            "thumbs": {"url3": "https://data.terabox.com/thumb.jpg"},
                        }
                    ],
                }
            )
        if shorturl in ("1UpgradeTokenShare", "UpgradeTokenShare"):
            return web.json_response({"errno": -1})
        if shorturl in ("1FullChunkShare", "FullChunkShare"):
            return web.json_response({"errno": -1})
        assert shorturl == "1MockShareKey"
        assert request.query.get("jsToken") == "TEST_JSTOKEN_1234567890ABCDEF"
        assert "ndus=secret_ram_cookie" in request.headers.get("Cookie", "")
        host = request.host
        return web.json_response(
            {
                "errno": 0,
                "list": [
                    {
                        "fs_id": 1001,
                        "server_filename": "TeraBox_Course_Video.mp4",
                        "size": 123456,
                        "isdir": 0,
                        "dlink": f"http://{host}/clip.mp4",
                    }
                ],
            }
        )

    async def handle_xfs_free(request: web.Request) -> web.Response:
        if request.method == "POST":
            data = await request.post()
            op = data.get("op")
            if op == "download1":
                html = """<!doctype html><html><body>
                <form method="POST" action="/xfs/freefile">
                  <input type="hidden" name="op" value="download2">
                  <input type="hidden" name="id" value="abc123">
                  <input type="hidden" name="rand" value="xyz999">
                </form></body></html>"""
                return web.Response(text=html, content_type="text/html")
            if op == "download2":
                raise web.HTTPFound("/sample.bin")
        html = """<!doctype html><html><body>
        <form method="POST" action="/xfs/freefile">
          <input type="hidden" name="op" value="download1">
          <input type="hidden" name="id" value="abc123">
          <input type="submit" name="method_free" value="Free Download">
        </form></body></html>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_xfs_captcha(request: web.Request) -> web.Response:
        html = """<!doctype html><html><body>
        <div class="cf-turnstile" data-sitekey="mock-sitekey"></div>
        </body></html>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_dup_site(request: web.Request) -> web.Response:
        html = """<!doctype html><html><head><title>Dup Site</title></head><body>
        <video title="Shared Movie" src="/broken_404.mp4"></video>
        <iframe title="Shared Movie" src="/embed/22340"></iframe>
        </body></html>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_broken_404(request: web.Request) -> web.Response:
        return web.Response(status=404, text="Not Found")

    async def handle_terabox_wap(request: web.Request) -> web.Response:
        html = """<!doctype html><script>
        eval(decodeURIComponent(`fn("ABCDEF0123456789ABCDEF0123456789")`));
        </script>"""
        return web.Response(text=html, content_type="text/html")

    async def handle_terabox_shorturlinfo(request: web.Request) -> web.Response:
        su = request.query.get("shorturl")
        if su == "1UpgradeTokenShare":
            return web.json_response(
                {
                    "errno": 0,
                    "sign": "SIGN_TEST_999",
                    "timestamp": "1700000000",
                    "uk": "445566",
                    "shareid": "778899",
                    "list": [
                        {
                            "fs_id": 3003,
                            "server_filename": "Upgraded_Full_Movie.mp4",
                            "size": 250000,
                            "isdir": 0,
                        }
                    ],
                }
            )
        if su in ("1FullChunkShare", "FullChunkShare"):
            return web.json_response(
                {
                    "errno": 0,
                    "sign": "SIGN_CHUNK_888",
                    "timestamp": "1700001111",
                    "uk": "1122",
                    "shareid": "3344",
                    "list": [
                        {
                            "fs_id": 4004,
                            "server_filename": "Full_TeraBox_Movie.mp4",
                            "size": 500000,
                            "isdir": 0,
                        }
                    ],
                }
            )
        return web.json_response({"errno": -1})

    async def handle_terabox_download(request: web.Request) -> web.Response:
        if request.query.get("sign") == "SIGN_CHUNK_888":
            return web.json_response({"errno": -6})
        assert request.query.get("sign") == "SIGN_TEST_999"
        assert request.query.get("primaryid") == "778899"
        host = request.host
        return web.json_response({"errno": 0, "dlink": f"http://{host}/clip.mp4"})

    tb_stream_calls = {"n": 0}

    async def handle_terabox_streaming(request: web.Request) -> web.Response:
        if request.query.get("sign") != "SIGN_CHUNK_888":
            return web.json_response({"errno": 130})
        idx = tb_stream_calls["n"] % 2
        tb_stream_calls["n"] += 1
        host = request.host
        seg_sz = request.app["seg_path"].stat().st_size
        m3u8 = (
            "#EXTM3U\n"
            "#EXT-X-VERSION:3\n"
            "#EXT-X-TARGETDURATION:4\n"
            "#EXTINF:2.0,\n"
            f"http://{host}/tb_{idx}_ts/seg.ts?ts_size={seg_sz}\n"
        )
        return web.Response(text=m3u8, content_type="application/vnd.apple.mpegurl")

    async def handle_diskwala_app(request: web.Request) -> web.Response:
        html = """<!doctype html><html><head><title>Diskwala Player</title></head><body>
        <script id="__NEXT_DATA__" type="application/json">
        {"props":{"pageProps":{"fileInfo":{"name":"Diskwala_Sample_Film.mp4","size":25000,"url":"/clip.mp4"}}}}
        </script></body></html>"""
        return web.Response(text=html, content_type="text/html")

    flaky_state = {"dropped": False, "resumed_offset": 0}

    async def handle_flaky_bin(request: web.Request) -> web.StreamResponse:
        total = len(payload)
        range_hdr = request.headers.get("Range")
        if range_hdr and range_hdr.startswith("bytes="):
            spec = range_hdr.split("=", 1)[1]
            start_s, end_s = (spec.split("-", 1) + [""])[:2]
            start = int(start_s) if start_s else 0
            end = int(end_s) if end_s else total - 1
            end = min(end, total - 1)
            if start > 1000:
                flaky_state["resumed_offset"] = start
            chunk_data = payload[start : end + 1]
            resp = web.StreamResponse(
                status=206,
                headers={
                    "Content-Length": str(len(chunk_data)),
                    "Content-Range": f"bytes {start}-{end}/{total}",
                    "Accept-Ranges": "bytes",
                    "Content-Type": "application/octet-stream",
                },
            )
            await resp.prepare(request)
            await resp.write(chunk_data)
            await resp.write_eof()
            return resp

        resp = web.StreamResponse(
            status=200,
            headers={
                "Content-Length": str(total),
                "Accept-Ranges": "bytes",
                "Content-Type": "application/octet-stream",
            },
        )
        await resp.prepare(request)
        if not flaky_state["dropped"]:
            flaky_state["dropped"] = True
            await resp.write(payload[:1_000_000])
            # Simulate sudden mid-download network drop by closing transport before EOF
            if request.transport is not None:
                request.transport.abort()
            return resp
        await resp.write(payload)
        await resp.write_eof()
        return resp

    app = web.Application()
    app.router.add_route("*", "/sample.bin", handle_file)
    app.router.add_route("*", "/flaky.bin", handle_flaky_bin)
    app.router.add_route("*", "/clip.mp4", handle_video)
    app.router.add_route("*", "/seg0.ts", handle_seg0)
    app.router.add_route("*", "/hls_noext", handle_hls_noext)
    app.router.add_route("*", "/empty_video.mp4", handle_empty_video)
    app.router.add_route("*", "/outer-oopif", handle_oopif_outer)
    app.router.add_route("*", "/extra_demo.mp4", handle_video)
    app.router.add_route("*", "/landing/archive.rar", handle_landing_page)
    app.router.add_route("*", "/site", handle_site_home)
    app.router.add_route("*", "/videos/lesson-2", handle_site_lesson)
    app.router.add_route("*", "/embed/22340", handle_custom_embed)
    app.router.add_route("*", "/embed/dynamic", handle_dynamic_embed)
    app.router.add_route("*", "/api/stream_info", handle_stream_info)
    app.router.add_route("*", "/pic", handle_picture)
    app.router.add_route("*", "/catalog", handle_paginated_catalog)
    app.router.add_route("*", "/sitemap.xml", handle_sitemap)
    app.router.add_route("*", "/sitemap_page", handle_sitemap_page)
    app.router.add_route("*", "/xfs/freefile", handle_xfs_free)
    app.router.add_route("*", "/xfs/captchagate", handle_xfs_captcha)
    app.router.add_route("*", "/dup-site", handle_dup_site)
    app.router.add_route("*", "/broken_404.mp4", handle_broken_404)
    app.router.add_route("*", "/s/1MockShareKey", handle_terabox_page)
    app.router.add_route("*", "/s/1PreviewOnlyShare", handle_terabox_page)
    app.router.add_route("*", "/s/1UpgradeTokenShare", handle_terabox_page)
    app.router.add_route("*", "/s/1FullChunkShare", handle_terabox_page)
    app.router.add_route("*", "/wap/share/filelist", handle_terabox_wap)
    app.router.add_route("*", "/share/list", handle_terabox_list)
    app.router.add_route("*", "/api/shorturlinfo", handle_terabox_shorturlinfo)
    app.router.add_route("*", "/share/download", handle_terabox_download)
    app.router.add_route("*", "/share/streaming", handle_terabox_streaming)
    app.router.add_route("*", "/tb_0_ts/seg.ts", handle_seg0)
    app.router.add_route("*", "/tb_1_ts/seg.ts", handle_seg0)
    app.router.add_route("*", "/app/6aaf568817fa9fcfda4c128a", handle_diskwala_app)
    app["flaky_state"] = flaky_state
    return app


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


async def run_async_tests() -> None:
    tmp = Path(tempfile.mkdtemp(prefix="anylink_test_"))
    orig_data = downloader.DATA_DIR
    orig_state = downloader.STATE_FILE
    orig_settings = downloader.SETTINGS_FILE
    try:
        test_data = tmp / "data"
        downloader.DATA_DIR = test_data
        downloader.STATE_FILE = test_data / "state.json"
        downloader.SETTINGS_FILE = test_data / "settings.json"

        payload = os.urandom(2_500_000)
        expected_sha = hashlib.sha256(payload).hexdigest()

        clip_path = tmp / "source_clip.mp4"
        ffmpeg_bin = shutil.which("ffmpeg")
        assert ffmpeg_bin, "ffmpeg must be available on PATH"
        subprocess.run(
            [
                ffmpeg_bin,
                "-y",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:duration=2",
                "-f",
                "lavfi",
                "-i",
                "color=c=blue:s=320x240:d=2",
                "-shortest",
                str(clip_path),
            ],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        seg_path = tmp / "seg0.ts"
        subprocess.run(
            [ffmpeg_bin, "-y", "-i", str(clip_path), "-c", "copy", "-f", "mpegts", str(seg_path)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )

        srv_app = _make_range_app(payload)
        srv_app["video_path"] = clip_path
        srv_app["seg_path"] = seg_path
        runner = web.AppRunner(srv_app)
        await runner.setup()
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        port = site._server.sockets[0].getsockname()[1]  # type: ignore[union-attr]
        base_url = f"http://127.0.0.1:{port}"

        dl_dir = tmp / "downloads"
        dl_dir.mkdir()
        mgr = downloader.DownloadManager()
        mgr.update_settings({"save_dir": str(dl_dir), "auto_sort_folders": True})

        # 1. Probe direct binary link + duplicate detection check later
        probe = await mgr.probe_url(f"{base_url}/sample.bin")
        assert probe.kind == "direct"
        assert probe.filesize == len(payload)
        assert probe.supports_resume is True
        assert probe.duplicate_job_id is None

        # 2. Turbo 4-thread direct download -> pause -> resume -> SHA256 verify
        events: list[dict] = []

        async def capture(evt: dict) -> None:
            events.append(evt)

        mgr.add_listener(capture)
        turbo_job = await mgr.create_download(
            CreateDownloadRequest(
                url=f"{base_url}/sample.bin",
                mode="direct",
                turbo_threads=4,
            )
        )

        for _ in range(60):
            await asyncio.sleep(0.04)
            if mgr.jobs[turbo_job.id].downloaded_bytes > 100_000:
                break
        assert mgr.jobs[turbo_job.id].downloaded_bytes > 0

        paused = await mgr.pause_job(turbo_job.id)
        assert paused.status == "paused"
        assert 0 < paused.downloaded_bytes < len(payload)

        await mgr.resume_job(turbo_job.id)
        for _ in range(150):
            await asyncio.sleep(0.05)
            if mgr.jobs[turbo_job.id].status == "completed":
                break

        done_turbo = mgr.jobs[turbo_job.id]
        assert done_turbo.status == "completed", f"Turbo failed: {done_turbo.error}"
        assert done_turbo.total_bytes == len(payload)
        assert done_turbo.filepath and Path(done_turbo.filepath).exists()
        assert Path(done_turbo.filepath).parent.name == "Files"  # auto_sort_folders!
        actual_sha = hashlib.sha256(Path(done_turbo.filepath).read_bytes()).hexdigest()
        assert actual_sha == expected_sha, "Turbo resumed file checksum mismatch!"

        # Duplicate guard check
        dup_probe = await mgr.probe_url(f"{base_url}/sample.bin")
        assert dup_probe.duplicate_job_id == turbo_job.id

        # 2b. HTML File-Host Landing Page resolution (?pt= -> redirect -> /sample.bin)
        landing_probe = await mgr.probe_url(f"{base_url}/landing/archive.rar")
        assert landing_probe.kind == "direct"
        assert landing_probe.filename == "sample.bin"
        assert landing_probe.filesize == len(payload)
        assert landing_probe.supports_resume is True

        # 2c. Custom /embed/22340 player probe & download (saves in Videos/ with website title)
        embed_probe = await mgr.probe_url(f"{base_url}/embed/22340")
        assert embed_probe.kind == "direct"
        assert embed_probe.url.endswith("/clip.mp4")

        embed_job = await mgr.create_download(
            CreateDownloadRequest(url=f"{base_url}/embed/22340", mode="video")
        )
        for _ in range(100):
            await asyncio.sleep(0.05)
            if mgr.jobs[embed_job.id].status == "completed":
                break
        done_emb = mgr.jobs[embed_job.id]
        assert done_emb.status == "completed", f"Embed download failed: {done_emb.error}"
        assert done_emb.filepath and Path(done_emb.filepath).parent.name == "Videos"
        assert "Custom Embed 22340" in Path(done_emb.filepath).name

        # 2d. Dynamic JS fetch() embed player via headless Chrome/Edge CDP sniffer
        dyn_probe = await mgr.probe_url(f"{base_url}/embed/dynamic")
        assert dyn_probe.kind == "direct"
        assert dyn_probe.url.endswith("/clip.mp4")
        assert dyn_probe.filename == "Dynamic Fetch Player.mp4"

        # 2e. Picture download -> auto-sorted into Pictures/ with exact Content-Disposition filename
        pic_job = await mgr.create_download(
            CreateDownloadRequest(url=f"{base_url}/pic", mode="direct")
        )
        for _ in range(80):
            await asyncio.sleep(0.05)
            if mgr.jobs[pic_job.id].status == "completed":
                break
        done_pic = mgr.jobs[pic_job.id]
        assert done_pic.status == "completed", f"Picture failed: {done_pic.error}"
        assert done_pic.filepath and Path(done_pic.filepath).parent.name == "Pictures"
        assert Path(done_pic.filepath).name == "Sunset_Photo_4K.png"

        # 2f. Instant unprobed create_download returns immediately + special chars ($) don't collide
        instant_job = await mgr.create_download(
            CreateDownloadRequest(
                url=f"{base_url}/clip.mp4",
                mode="video",
                title="Boom Shaka (Official Music Video) _ KR$NA _ Dhanda Nyoliwala",
                filename="Boom Shaka (Official Music Video) _ KR$NA _ Dhanda Nyoliwala.mp4",
                kind="direct",
                supports_resume=True,
                total_bytes=clip_path.stat().st_size,
                turbo_threads=8,
            )
        )
        # Should return immediately in downloading/probing state
        assert instant_job.status in ("downloading", "probing", "completed")
        for _ in range(100):
            await asyncio.sleep(0.05)
            if mgr.jobs[instant_job.id].status == "completed":
                break
        done_inst = mgr.jobs[instant_job.id]
        assert done_inst.status == "completed", f"Instant special-char job failed: {done_inst.error}"
        assert done_inst.filepath and Path(done_inst.filepath).exists()
        assert "KR$NA" in Path(done_inst.filepath).name

        # 2g. Native TeraBox share/list + jsToken + RAM-only ndus cookie test
        import hosts as host_mod  # noqa: E402

        assert host_mod.is_terabox_url("https://1024terabox.com/s/1MockShareKey") is True
        tb_res = await host_mod.resolve_terabox(
            f"{base_url}/s/1MockShareKey",
            ndus_cookie="secret_ram_cookie",
            base_url_override=base_url,
        )
        assert len(tb_res["files"]) == 1
        assert tb_res["files"][0]["filename"] == "TeraBox_Course_Video.mp4"
        assert tb_res["files"][0]["url"].endswith("/clip.mp4")

        # 2h. TeraBox without full dlink rejects 30-second preview cleanly
        preview_rejected = False
        try:
            await host_mod.resolve_terabox(
                f"{base_url}/s/1PreviewOnlyShare",
                ndus_cookie="",
                base_url_override=base_url,
            )
        except Exception as tb_exc:
            preview_rejected = any(
                k in str(tb_exc).lower() for k in ("ndus", "30", "dlink", "cookie")
            )
        assert preview_rejected, "Expected TeraBox preview-only share without dlink to raise informative error"

        # 2i. logic.py packed JS unpacker + embed extractor + cross-origin OOPiF iframe resolution
        import logic as logic_mod  # noqa: E402

        packed_sample = (
            "<title>Packed Embed Movie</title><script>"
            "eval(function(p,a,c,k,e,d){return p}"
            "('0.1({\"2\":\"/3\"});',4,4,'jwplayer|setup|file|hls_noext'.split('|'),0,{}))"
            "</script>"
        )
        unpacked_js = logic_mod.unpack_packer_scripts(packed_sample)
        assert "/hls_noext" in unpacked_js
        cands, apis, iframes = logic_mod.extract_embed_candidates_advanced(base_url, packed_sample)
        assert any(u.endswith("/hls_noext") for u in cands), f"Expected /hls_noext in {cands}"

        oopif_probe = await mgr.probe_url(f"{base_url}/outer-oopif")
        assert oopif_probe.url.endswith("/clip.mp4"), f"Expected cross-origin OOPiF to resolve clip.mp4, got {oopif_probe.url}"

        # 2j. Disguised #EXTM3U manifest without .m3u8 extension remuxes into real non-empty MP4
        hls_job = await mgr.create_download(
            CreateDownloadRequest(
                url=f"{base_url}/hls_noext",
                mode="video",
                title="Disguised HLS Video",
                filename="Disguised HLS Video.mp4",
                kind="direct",
            )
        )
        for _ in range(120):
            await asyncio.sleep(0.05)
            if mgr.jobs[hls_job.id].status in ("completed", "error"):
                break
        done_hls = mgr.jobs[hls_job.id]
        assert done_hls.status == "completed", f"Disguised HLS download failed: {done_hls.error}"
        assert done_hls.filepath and Path(done_hls.filepath).exists()
        assert Path(done_hls.filepath).stat().st_size > 4096
        assert not Path(done_hls.filepath).read_bytes()[:16].startswith(b"#EXTM3U")

        # 2k. 0-byte video stream is rejected cleanly instead of saving empty MP4
        empty_job = await mgr.create_download(
            CreateDownloadRequest(
                url=f"{base_url}/empty_video.mp4",
                mode="video",
                title="Empty Broken Video",
                filename="Empty Broken Video.mp4",
                kind="direct",
            )
        )
        for _ in range(80):
            await asyncio.sleep(0.05)
            if mgr.jobs[empty_job.id].status in ("completed", "error"):
                break
        done_empty = mgr.jobs[empty_job.id]
        assert done_empty.status == "error", f"Expected empty 0-byte video to fail, got {done_empty.status}"
        assert not (dl_dir / "Videos" / "Empty Broken Video.mp4").exists()

        # 2l. XFileSharing multi-step form + Turnstile detection + FileCR worker + TeraBox token upgrade
        xfs_res = await host_mod.resolve_xfilesharing(
            f"{base_url}/xfs/freefile", base_url_override=base_url
        )
        assert xfs_res and xfs_res["files"][0]["url"].endswith("/sample.bin")
        assert xfs_res["files"][0]["single_connection"] is True

        xfs_captcha_caught = False
        try:
            await host_mod.resolve_xfilesharing(
                f"{base_url}/xfs/captchagate", base_url_override=base_url
            )
        except Exception as c_exc:
            xfs_captcha_caught = "captcha" in str(c_exc).lower() or "turnstile" in str(c_exc).lower()
        assert xfs_captcha_caught, "Expected Turnstile XFileSharing page to raise CaptchaBlockedError"

        fcr_res = await host_mod.resolve_filecr_worker(
            f"{base_url}/sample.bin", base_url_override=base_url
        )
        assert fcr_res and fcr_res["files"][0]["url"].endswith("/sample.bin")
        assert fcr_res["files"][0]["single_connection"] is True

        tb_upg = await host_mod.resolve_terabox(
            f"{base_url}/s/1UpgradeTokenShare",
            ndus_cookie="secret_ram_cookie",
            base_url_override=base_url,
        )
        assert tb_upg["files"][0]["filename"] == "Upgraded_Full_Movie.mp4"
        assert tb_upg["files"][0]["url"].endswith("/clip.mp4")

        # 2m. Crawler deduplicates Shared Movie (video + embed) into 1 entry & auto-fallback succeeds on broken primary
        import scanner as scanner_mod  # noqa: E402

        dup_scan = await scanner_mod.scan_website_videos(
            f"{base_url}/dup-site", deep_scan=False
        )
        assert len(dup_scan["videos"]) == 1, f"Expected 1 deduped video, got {dup_scan['videos']}"
        deduped = dup_scan["videos"][0]
        assert deduped["url"].endswith("/broken_404.mp4")
        assert any(u.endswith("/embed/22340") for u in deduped["fallback_urls"])

        fb_job = await mgr.create_download(
            CreateDownloadRequest(
                url=deduped["url"],
                mode="direct",
                kind="direct",
                title=deduped["title"],
                filename=deduped["filename"],
                fallback_urls=deduped["fallback_urls"],
            )
        )
        for _ in range(120):
            await asyncio.sleep(0.05)
            if mgr.jobs[fb_job.id].status in ("completed", "error"):
                break
        done_fb = mgr.jobs[fb_job.id]
        assert done_fb.status == "completed", f"Fallback recovery failed: {done_fb.error}"
        assert done_fb.filepath and Path(done_fb.filepath).exists()
        assert Path(done_fb.filepath).stat().st_size > 4096

        # 2n. TeraBox full-video HLS chunk collector (bypasses 30s limit even with zero ndus cookie)
        tb_chunk_res = await host_mod.resolve_terabox(
            f"{base_url}/s/1FullChunkShare",
            ndus_cookie="",
            base_url_override=base_url,
        )
        assert tb_chunk_res["files"][0]["stream_meta"]["engine"] == "terabox_hls_chunks"
        tb_chunk_f = tb_chunk_res["files"][0]
        tb_chunk_job = await mgr.create_download(
            CreateDownloadRequest(
                url=tb_chunk_f["url"],
                mode="video",
                kind="direct",
                title=tb_chunk_f["title"],
                filename=tb_chunk_f["filename"],
                request_headers=tb_chunk_f["request_headers"],
                stream_meta=tb_chunk_f["stream_meta"],
            )
        )
        for _ in range(160):
            await asyncio.sleep(0.05)
            if mgr.jobs[tb_chunk_job.id].status in ("completed", "error"):
                break
        done_tb_chunk = mgr.jobs[tb_chunk_job.id]
        assert done_tb_chunk.status == "completed", f"TeraBox chunk merge failed: {done_tb_chunk.error}"
        assert done_tb_chunk.filepath and Path(done_tb_chunk.filepath).parent.name == "Videos"
        assert Path(done_tb_chunk.filepath).stat().st_size > 4096

        # 2o. Local Diskwala resolver (no third-party proxy API)
        assert host_mod.is_diskwala_url("https://www.diskwala.com/app/6aaf568817fa9fcfda4c128a") is True
        dw_res = await host_mod.resolve_diskwala(
            f"{base_url}/app/6aaf568817fa9fcfda4c128a",
            base_url_override=base_url,
        )
        assert dw_res and dw_res["files"][0]["filename"] == "Diskwala_Sample_Film.mp4"
        assert dw_res["files"][0]["url"].endswith("/clip.mp4")

        # 2p. Network drop / interface swap auto-resumes from exact stopped byte offset (never restarts from 0)
        flaky_job = await mgr.create_download(
            CreateDownloadRequest(
                url=f"{base_url}/flaky.bin",
                mode="direct",
                kind="direct",
                title="Flaky Network Archive",
                filename="flaky_resume.bin",
                turbo_threads=1,
            )
        )
        for _ in range(160):
            await asyncio.sleep(0.05)
            if mgr.jobs[flaky_job.id].status in ("completed", "error"):
                break
        done_flaky = mgr.jobs[flaky_job.id]
        assert done_flaky.status == "completed", f"Network drop resume failed: {done_flaky.error}"
        assert done_flaky.filepath and Path(done_flaky.filepath).exists()
        assert hashlib.sha256(Path(done_flaky.filepath).read_bytes()).hexdigest() == expected_sha
        assert srv_app["flaky_state"]["resumed_offset"] >= 900_000, f"Expected mid-file Range resume, got {srv_app['flaky_state']}"

        # 3. Direct MP4 -> trimmed MP3 into Music/ subfolder
        mp3_job = await mgr.create_download(
            CreateDownloadRequest(
                url=f"{base_url}/clip.mp4",
                mode="audio_mp3",
                mp3_bitrate="192",
                trim_start="00:00",
                trim_end="00:01",
            )
        )
        for _ in range(120):
            await asyncio.sleep(0.05)
            if mgr.jobs[mp3_job.id].status == "completed":
                break
        done_mp3 = mgr.jobs[mp3_job.id]
        assert done_mp3.status == "completed", f"Trimmed MP3 failed: {done_mp3.error}"
        assert done_mp3.filepath and done_mp3.filepath.endswith(".mp3")
        assert Path(done_mp3.filepath).parent.name == "Music"

        await runner.cleanup()
        print("PASS: Turbo 4x Pause/Resume + Auto-Sort + Duplicate Guard + Trimmed MP3")

        # 4. Live FastAPI + WebSocket + Batch + Stream + Extension Info
        import app as backend_app  # noqa: E402

        backend_app.manager = mgr  # wire isolated manager for API smoke test
        api_port = _free_port()
        config = uvicorn.Config(
            backend_app.app, host="127.0.0.1", port=api_port, log_level="warning"
        )
        server = uvicorn.Server(config)
        srv_thread = threading.Thread(target=server.run, daemon=True)
        srv_thread.start()

        api_base = f"http://127.0.0.1:{api_port}"
        async with aiohttp.ClientSession() as session:
            for _ in range(30):
                try:
                    async with session.get(f"{api_base}/api/health") as r:
                        if r.status == 200:
                            break
                except Exception:
                    await asyncio.sleep(0.1)

            async with session.get(f"{api_base}/api/extension/info") as r:
                assert r.status == 200
                assert (await r.json())["exists"] is True

            async with session.get(f"{api_base}/api/downloads/{done_mp3.id}/stream") as r:
                assert r.status == 200
                body = await r.read()
                assert len(body) > 500

            async with session.post(f"{api_base}/api/downloads/pause-all") as r:
                assert r.status == 200

            # Site Video Scanner gating: disabled -> 403, enabled -> discovers videos across pages
            async with session.post(
                f"{api_base}/api/scan-site",
                json={"url": f"{base_url}/site", "deep_scan": True},
            ) as r:
                assert r.status == 403

            async with session.post(
                f"{api_base}/api/settings",
                json={"site_scanner_enabled": True},
            ) as r:
                assert r.status == 200
                assert (await r.json())["site_scanner_enabled"] is True

            # Restart mock site temporarily for live /api/scan-site HTTP test
            scan_runner = web.AppRunner(srv_app)
            await scan_runner.setup()
            scan_site = web.TCPSite(scan_runner, "127.0.0.1", 0)
            await scan_site.start()
            scan_port = scan_site._server.sockets[0].getsockname()[1]  # type: ignore[union-attr]

            async with session.post(
                f"{api_base}/api/scan-site",
                json={"url": f"http://127.0.0.1:{scan_port}/site", "deep_scan": True},
            ) as r:
                assert r.status == 200
                scan_data = await r.json()
                assert scan_data["pages_scanned"] >= 2
                titles = [v["title"] for v in scan_data["videos"]]
                assert "Intro Lesson" in titles
                assert "Bonus Stream" in titles
                assert "Download Extra Demo" in titles
                assert any(v["filesize"] and v["filesize"] > 0 for v in scan_data["videos"])

            # Verify paginated catalog > 14 videos (30 videos across 5 pages)
            async with session.post(
                f"{api_base}/api/scan-site",
                json={"url": f"http://127.0.0.1:{scan_port}/catalog?page=1", "deep_scan": True, "max_pages": 25},
            ) as r:
                assert r.status == 200
                cat_data = await r.json()
                assert len(cat_data["videos"]) == 30, f"Expected 30 paginated videos, got {len(cat_data['videos'])}"
            # Verify Whole Site (max_pages=0) picks up sitemap.xml + __NEXT_DATA__ inline JSON
            async with session.post(
                f"{api_base}/api/scan-site",
                json={"url": f"http://127.0.0.1:{scan_port}/catalog?page=1", "deep_scan": True, "max_pages": 0},
            ) as r:
                assert r.status == 200
                whole_data = await r.json()
                whole_titles = [v["title"] for v in whole_data["videos"]]
                assert len(whole_data["videos"]) >= 31
                assert "NextJS Hidden Video" in whole_titles
            await scan_runner.cleanup()

            async with session.ws_connect(f"ws://127.0.0.1:{api_port}/ws") as ws:
                msg = await ws.receive_json()
                assert msg["type"] == "initial_state"
                assert "session_id" in msg and msg["session_id"]

        server.should_exit = True
        srv_thread.join(timeout=3)

        # Verify shutdown / fresh restart clears all stored links, cookies, and state.json
        assert len(mgr.jobs) == 0 or not downloader.STATE_FILE.exists(), "Expected shutdown to clear state.json"
        assert mgr.session_terabox_ndus == ""
        restarted_mgr = downloader.DownloadManager()
        assert len(restarted_mgr.jobs) == 0
        assert not downloader.STATE_FILE.exists()
        assert restarted_mgr.session_terabox_ndus == ""
        print("PASS: FastAPI v2 APIs + Media Stream + Extension Info + WebSocket + Fresh Shutdown Wipe")
    finally:
        downloader.DATA_DIR = orig_data
        downloader.STATE_FILE = orig_state
        downloader.SETTINGS_FILE = orig_settings
        shutil.rmtree(tmp, ignore_errors=True)


def run_cloud_and_parity_tests() -> None:
    import base64
    import codecs
    import hashlib
    import json
    import cloud_hosts
    import hosts
    import resolver

    # 1. GreenMotors / GadgetsWeb decode chain
    target = "https://hubcloud.mov/drive/lqullftrgurg5uz"
    b64_u = base64.b64encode(target.encode()).decode()
    s4 = base64.b64encode(json.dumps({"o": b64_u}).encode()).decode()
    rot = codecs.encode(s4, "rot_13")
    s2 = base64.b64encode(rot.encode()).decode()
    s1 = base64.b64encode(s2.encode()).decode()
    assert cloud_hosts.decode_greenmotors_url(f"<script>s('o','{s1}',180*1000);</script>") == target

    # 2. HubCloud server parsing filters ads & prioritizes FSL / r2.dev
    hc_html = """
    <a href="https://t.me/spam">Download Telegram</a>
    <a href="https://winexch.com/promo">Download Fast Server</a>
    <a href="https://hubcloud.mov/drive/zd/abc">Download [TBOX Server]</a>
    <a href="https://pub-999.r2.dev/hub/movie.mkv">Download [FSLv2 Server]</a>
    <a href="https://pixeldrain.dev/u/xyz999">Download [PixelServer]</a>
    """
    srvs = cloud_hosts.parse_hubcloud_server_links(hc_html, "https://gamerxyt.com/hubcloud.php?id=1")
    assert len(srvs) == 3
    assert srvs[0]["label"] == "FSLv2 Server" and srvs[0]["is_direct"] is True
    assert srvs[1]["label"] == "PixelServer" and srvs[1]["is_direct"] is False
    assert srvs[2]["label"] == "TBOX Server" and srvs[2]["is_direct"] is False

    # 3. 4KHDHub quality cards grouping
    hub_html = """
    <div class="file-title">Revenge.2017.2160p.WEB-DL.DV.HDR.HEVC.mkv</div>
    <div><a href="https://greenmotors.club/?id=aaa">Download HubCloud</a><a href="https://greenmotors.club/?id=bbb">Download HubDrive</a></div>
    <div class="file-title">Revenge.2017.1080p.BluRay.H.264.mkv</div>
    <div><a href="https://hubcloud.mov/drive/xyz123">Download HubCloud</a><a href="https://t.me/noise">Join</a></div>
    """
    cards = cloud_hosts.parse_4khdhub_cards(hub_html, "https://4khdhub.lol/revenge-movie-8866/")
    assert len(cards) == 2
    assert cards[0]["quality_folder"].startswith("2160P DV HDR") and len(cards[0]["links"]) == 2
    assert cards[1]["quality_folder"].startswith("1080P H.264") and len(cards[1]["links"]) == 1

    # 4. VidBox single-quoted & double-quoted entity data-sources + Flux/Crate inner servers
    vb_single = """<div data-sources='[{"name":"Flux","url":"/boxed/wzr9x/1"},{"name":"Crate","url":"/boxed/vb/1"}]'></div>"""
    vb_srcs = cloud_hosts.extract_vidbox_sources(vb_single, "https://vidbox.cx/film/the-nun-2018")
    assert len(vb_srcs) == 2 and vb_srcs[0]["url"] == "https://vidbox.cx/boxed/wzr9x/1"
    vb_double = """<div data-sources="[{&quot;name&quot;:&quot;Flux&quot;,&quot;url&quot;:&quot;/boxed/abc/1&quot;}]"></div>"""
    assert len(cloud_hosts.extract_vidbox_sources(vb_double, "https://vidbox.cx/film/test")) == 1
    assert cloud_hosts.extract_vidbox_inner_servers(r'<script>var C={"u":"https:\/\/embedo.cc\/movie\/123"};</script>', "Flux")[0]["url"] == "https://embedo.cc/movie/123"
    crate = cloud_hosts.extract_vidbox_inner_servers(r'<b>Alpha</b><b>Beta</b><script>var C={"u":["https:\/\/vidcore.io\/e\/1","https:\/\/www.vidup.to\/e\/2"]};</script>', "Crate")
    assert len(crate) == 2 and crate[0]["url"] == "https://vidcore.io/e/1" and crate[1]["url"] == "https://www.vidup.to/e/2"

    # 5. X/Twitter FxTwitter parser (single + multi-media)
    fx_single = json.dumps({
        "tweet": {
            "id": "1890",
            "text": "Cool clip https://t.co/abc",
            "author": {"screen_name": "tester"},
            "media": {"videos": [{"id": "v1", "type": "video", "variants": [
                {"content_type": "video/mp4", "bitrate": 800000, "url": "https://video.twimg.com/low.mp4"},
                {"content_type": "video/mp4", "bitrate": 2200000, "url": "https://video.twimg.com/hd.mp4"},
            ]}]},
        }
    })
    parsed_x = hosts.parse_fxtwitter_json(fx_single, "https://x.com/tester/status/1890")
    assert parsed_x and parsed_x["files"][0]["url"] == "https://video.twimg.com/hd.mp4"

    # 6. Gofile SHA-256 website token + rewrite_share_url pixeldrain.dev / tmpfiles.org
    expected_wt = hashlib.sha256(b"TestUA::en-US::tok123::100::12af056dacea0b").hexdigest()
    assert hosts.compute_gofile_website_token("TestUA", "tok123", epoch_seconds=14400 * 100, salt="12af056dacea0b") == expected_wt
    assert resolver.rewrite_share_url("https://pixeldrain.dev/u/s2yKTpXS") == "https://pixeldrain.dev/api/file/s2yKTpXS?download"
    assert resolver.rewrite_share_url("https://tmpfiles.org/12345/demo.mp4") == "https://tmpfiles.org/dl/12345/demo.mp4"

    # 7. Stream classification, Origin header derivation & optimal turbo threads
    assert resolver.classify_stream_bytes("https://cdn.x/token", "application/octet-stream", b"#EXTM3U\n#EXT-X-VERSION:3") == "hls"
    assert resolver.classify_stream_bytes("https://cdn.x/fake.mp4", "video/mp4", b"<!DOCTYPE html><html>err</html>") == "html"
    assert resolver.classify_stream_bytes("https://cdn.x/v", "application/octet-stream", b"\x00\x00\x00\x18ftypisom") == "media"
    hdrs = resolver.with_origin_if_needed({"Referer": "https://vidcore.io/e/1"})
    assert hdrs["Origin"] == "https://vidcore.io"
    assert downloader.optimal_turbo_threads("https://pixeldrain.dev/api/file/x?download", 4_000_000_000, 16) == 4
    assert downloader.optimal_turbo_threads("https://gofile.io/d/abc/file.mkv", 500_000_000, 16) == 6
    assert downloader.optimal_turbo_threads("https://pub-1.r2.dev/movie.mkv", 500_000_000, 16) == 16
    assert downloader.step_down_turbo_threads(16) == 8
    print("PASS: CloudHostResolver + X/Gofile/Pixeldrain/Stream Magic + Optimal Turbo Threads")


if __name__ == "__main__":
    run_cloud_and_parity_tests()
    asyncio.run(run_async_tests())
