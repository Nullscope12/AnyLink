"""Windows Desktop Application entrypoint for AnyLink Universal Downloader."""
from __future__ import annotations

import ctypes
import io
import json
import os
import socket
import subprocess
import sys
import threading
import time
import urllib.request
from pathlib import Path
from typing import Any


if getattr(sys, "frozen", False):
    ROOT_DIR = Path(sys._MEIPASS)  # type: ignore[attr-defined]
    EXE_DIR = Path(sys.executable).resolve().parent
else:
    ROOT_DIR = Path(__file__).resolve().parent.parent
    EXE_DIR = ROOT_DIR

# Ensure bundled ffmpeg/ffprobe and native DLLs (curl_cffi.libs) are visible before worker/GUI imports
_extra_paths = [
    str(ROOT_DIR),
    str(ROOT_DIR / "ffmpeg"),
    str(ROOT_DIR / "curl_cffi.libs"),
    str(EXE_DIR),
    str(EXE_DIR / "ffmpeg"),
    str(EXE_DIR / "_internal" / "curl_cffi.libs"),
]
os.environ["PATH"] = os.pathsep.join(_extra_paths + [os.environ.get("PATH", "")])
if os.name == "nt" and hasattr(os, "add_dll_directory"):
    for _dll_dir in _extra_paths:
        if os.path.isdir(_dll_dir):
            try:
                os.add_dll_directory(_dll_dir)
            except Exception:
                pass


# Handle bundled worker subprocesses (--anylink-worker yt_dlp / gallery_dl) before GUI init
if len(sys.argv) >= 3 and sys.argv[1] == "--anylink-worker":
    worker_mod = sys.argv[2]
    sys.argv = [worker_mod, *sys.argv[3:]]
    if worker_mod == "yt_dlp":
        import yt_dlp

        sys.exit(yt_dlp.main())
    elif worker_mod == "gallery_dl":
        import gallery_dl

        sys.exit(gallery_dl.main())
    elif worker_mod == "diag":
        import traceback
        for name in ("curl_cffi", "curl_cffi.requests", "_cffi_backend", "certifi", "yt_dlp.networking._curlcffi"):
            try:
                m = __import__(name, fromlist=["*"])
                print(f"OK {name}: {getattr(m, '__version__', getattr(m, '__file__', 'loaded'))}")
            except Exception:
                print(f"FAIL {name}:")
                traceback.print_exc()
        sys.exit(0)
    sys.exit(1)


def _get_desktop_data_dir() -> Path:
    local_app_data = os.environ.get("LOCALAPPDATA") or str(Path.home() / "AppData" / "Local")
    d = Path(local_app_data) / "AnyLink"
    d.mkdir(parents=True, exist_ok=True)
    return d


def _ensure_safe_stdio() -> None:
    """In PyInstaller --noconsole mode, stdout/stderr are None and break uvicorn logging."""
    if sys.stdout is not None and sys.stderr is not None:
        return
    try:
        log_path = _get_desktop_data_dir() / "desktop.log"
        log_fh = open(log_path, "a", encoding="utf-8", buffering=1)
    except Exception:
        log_fh = io.StringIO()  # type: ignore[assignment]
    if sys.stdout is None:
        sys.stdout = log_fh  # type: ignore[assignment]
    if sys.stderr is None:
        sys.stderr = log_fh  # type: ignore[assignment]


_ensure_safe_stdio()

BACKEND_DIR = ROOT_DIR / "backend"
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

import pystray
import uvicorn
import webview
from PIL import Image

from app import app as fastapi_app, manager as download_manager, set_desktop_callbacks


INSTANCE_FILE = _get_desktop_data_dir() / "instance.json"
APP_TITLE = "AnyLink Universal Downloader"


def _set_windows_app_id() -> None:
    if os.name != "nt":
        return
    try:
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(
            "AnyLink.UniversalDownloader.Desktop"
        )
    except Exception:
        pass


def _find_icon_paths() -> tuple[Path | None, Path | None]:
    candidates_dir = [
        ROOT_DIR / "desktop" / "assets",
        ROOT_DIR / "assets",
        EXE_DIR / "desktop" / "assets",
    ]
    ico_path: Path | None = None
    png_path: Path | None = None
    for base in candidates_dir:
        if not ico_path and (base / "anylink.ico").is_file():
            ico_path = base / "anylink.ico"
        if not png_path and (base / "anylink.png").is_file():
            png_path = base / "anylink.png"
    return ico_path, png_path


def _find_free_port(preferred: int = 8765) -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        if sock.connect_ex(("127.0.0.1", preferred)) != 0:
            return preferred
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def _wake_existing_instance() -> bool:
    """If an AnyLink desktop instance is already running, focus it and return True."""
    if os.environ.get("ANYLINK_ALLOW_MULTI") == "1":
        return False
    if not INSTANCE_FILE.exists():
        return False
    try:
        info = json.loads(INSTANCE_FILE.read_text(encoding="utf-8"))
        port = int(info.get("port", 0))
        if port <= 0:
            return False
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/health", timeout=1.0) as resp:
            data = json.loads(resp.read().decode("utf-8", errors="ignore"))
        if resp.status == 200 and data.get("service") == "AnyLink" and data.get("desktop"):
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/desktop/show",
                data=b"{}",
                method="POST",
            )
            urllib.request.urlopen(req, timeout=1.5).read()
            return True
    except Exception:
        pass
    return False


def _write_instance_file(port: int) -> None:
    try:
        INSTANCE_FILE.write_text(
            json.dumps({"pid": os.getpid(), "port": port}),
            encoding="utf-8",
        )
    except Exception:
        pass


def _remove_instance_file() -> None:
    try:
        if INSTANCE_FILE.exists():
            info = json.loads(INSTANCE_FILE.read_text(encoding="utf-8"))
            if info.get("pid") == os.getpid():
                INSTANCE_FILE.unlink(missing_ok=True)
    except Exception:
        pass


def _read_clipboard_text_win32() -> str:
    if os.name != "nt":
        return ""
    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32
    CF_UNICODETEXT = 13
    if not user32.OpenClipboard(0):
        return ""
    try:
        handle = user32.GetClipboardData(CF_UNICODETEXT)
        if not handle:
            return ""
        ptr = kernel32.GlobalLock(handle)
        if not ptr:
            return ""
        try:
            return ctypes.wstring_at(ptr) or ""
        finally:
            kernel32.GlobalUnlock(handle)
    except Exception:
        return ""
    finally:
        try:
            user32.CloseClipboard()
        except Exception:
            pass


def _apply_windows_window_chrome(ico_path: Path | None) -> None:
    """Apply dark title bar and Win32 window icon to the active AnyLink window."""
    if os.name != "nt":
        return
    try:
        user32 = ctypes.windll.user32
        hwnd = user32.FindWindowW(None, APP_TITLE)
        if not hwnd:
            return
        # Enable dark mode title bar on Windows 10 (1809+) / Windows 11
        dwmapi = ctypes.windll.dwmapi
        use_dark = ctypes.c_int(1)
        for attr in (20, 19):
            dwmapi.DwmSetWindowAttribute(
                hwnd, attr, ctypes.byref(use_dark), ctypes.sizeof(use_dark)
            )
        # Set small & big Win32 icons from anylink.ico
        if ico_path and ico_path.is_file():
            IMAGE_ICON = 1
            LR_LOADFROMFILE = 0x0010
            LR_DEFAULTSIZE = 0x0040
            WM_SETICON = 0x0080
            hicon_big = user32.LoadImageW(
                0, str(ico_path), IMAGE_ICON, 0, 0, LR_LOADFROMFILE | LR_DEFAULTSIZE
            )
            hicon_small = user32.LoadImageW(
                0, str(ico_path), IMAGE_ICON, 16, 16, LR_LOADFROMFILE
            )
            if hicon_big:
                user32.SendMessageW(hwnd, WM_SETICON, 1, hicon_big)
            if hicon_small:
                user32.SendMessageW(hwnd, WM_SETICON, 0, hicon_small)
    except Exception:
        pass


class AnyLinkDesktopApp:
    """Manages embedded FastAPI server, native WebView2 window, tray icon, and clipboard watcher."""

    def __init__(self, port: int) -> None:
        self.port = port
        self.url = f"http://127.0.0.1:{port}"
        self.ico_path, self.png_path = _find_icon_paths()
        self.window: webview.Window | None = None
        self.tray: pystray.Icon | None = None
        self.server: uvicorn.Server | None = None
        self.quitting = False
        self.clipboard_watch_enabled = True
        self._stop_event = threading.Event()
        self._server_ready = threading.Event()

    def start_backend(self) -> None:
        config = uvicorn.Config(
            fastapi_app,
            host="127.0.0.1",
            port=self.port,
            log_level="warning",
            log_config=None,
            access_log=False,
        )
        self.server = uvicorn.Server(config)

        def _run_server() -> None:
            assert self.server is not None
            self.server.run()

        t = threading.Thread(target=_run_server, name="AnyLinkBackend", daemon=True)
        t.start()

        for _ in range(80):
            try:
                with urllib.request.urlopen(f"{self.url}/api/health", timeout=0.5) as resp:
                    if resp.status == 200:
                        self._server_ready.set()
                        return
            except Exception:
                time.sleep(0.15)
        raise RuntimeError("AnyLink local backend failed to start in time.")

    def show_window(self) -> None:
        if self.window is None:
            return
        try:
            self.window.show()
            self.window.restore()
            if os.name == "nt":
                hwnd = ctypes.windll.user32.FindWindowW(None, APP_TITLE)
                if hwnd:
                    ctypes.windll.user32.ShowWindow(hwnd, 9)  # SW_RESTORE
                    ctypes.windll.user32.SetForegroundWindow(hwnd)
        except Exception:
            pass

    def pick_folder(self, current_dir: str = "") -> str:
        if self.window is None:
            return ""
        try:
            dialog_type = getattr(getattr(webview, "FileDialog", None), "FOLDER", 20)
            result = self.window.create_file_dialog(
                dialog_type,
                directory=current_dir or download_manager.settings.save_dir,
            )
            if result and len(result) > 0:
                return str(result[0])
        except Exception:
            pass
        return ""

    def open_downloads_folder(self) -> None:
        folder = Path(download_manager.settings.save_dir)
        folder.mkdir(parents=True, exist_ok=True)
        if os.name == "nt":
            subprocess.Popen(["explorer", str(folder)])

    def _toggle_clipboard_watch(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        self.clipboard_watch_enabled = not self.clipboard_watch_enabled
        try:
            icon.update_menu()
        except Exception:
            pass

    def _on_window_closing(self) -> bool:
        """Minimize to Windows system tray on close unless user chose Quit."""
        if self.quitting or self.tray is None:
            return True
        try:
            self.window.hide()  # type: ignore[union-attr]
            return False  # Cancel close, keep running in tray
        except Exception:
            return True

    def quit_app(self) -> None:
        if self.quitting:
            return
        self.quitting = True
        self._stop_event.set()
        try:
            download_manager.clear_session_data()
        except Exception:
            pass
        _remove_instance_file()
        if self.tray is not None:
            try:
                self.tray.stop()
            except Exception:
                pass
        if self.server is not None:
            try:
                self.server.should_exit = True
            except Exception:
                pass
        if self.window is not None:
            try:
                self.window.destroy()
            except Exception:
                pass

    def _start_tray(self) -> None:
        try:
            img_path = self.png_path or self.ico_path
            tray_img = Image.open(img_path) if img_path else Image.new("RGBA", (64, 64), (56, 189, 248, 255))
            menu = pystray.Menu(
                pystray.MenuItem("Open AnyLink", lambda _icon, _item: self.show_window(), default=True),
                pystray.MenuItem("Open Downloads Folder", lambda _icon, _item: self.open_downloads_folder()),
                pystray.MenuItem(
                    "Clipboard Link Watcher",
                    self._toggle_clipboard_watch,
                    checked=lambda _item: self.clipboard_watch_enabled,
                ),
                pystray.Menu.SEPARATOR,
                pystray.MenuItem("Quit AnyLink", lambda _icon, _item: self.quit_app()),
            )
            self.tray = pystray.Icon("AnyLink", tray_img, APP_TITLE, menu)
            threading.Thread(target=self.tray.run, name="AnyLinkTray", daemon=True).start()
        except Exception:
            self.tray = None

    def _start_clipboard_watcher(self) -> None:
        if os.name != "nt":
            return

        def _watch_loop() -> None:
            user32 = ctypes.windll.user32
            last_seq = user32.GetClipboardSequenceNumber()
            last_sent_url = ""
            while not self._stop_event.is_set():
                time.sleep(0.75)
                if not self.clipboard_watch_enabled or self.window is None:
                    continue
                try:
                    seq = user32.GetClipboardSequenceNumber()
                    if seq == last_seq:
                        continue
                    last_seq = seq
                    raw = _read_clipboard_text_win32().strip()
                    if (
                        raw
                        and "\n" not in raw
                        and len(raw) < 2048
                        and (raw.startswith("http://") or raw.startswith("https://"))
                        and not raw.startswith(("http://127.0.0.1", "http://localhost"))
                        and raw != last_sent_url
                    ):
                        last_sent_url = raw
                        js_payload = json.dumps({"url": raw})
                        self.window.evaluate_js(
                            f"window.dispatchEvent(new CustomEvent('anylink:clipboard-url', {{ detail: {js_payload} }}));"
                        )
                except Exception:
                    pass

        threading.Thread(target=_watch_loop, name="AnyLinkClipboard", daemon=True).start()

    def run(self) -> None:
        _set_windows_app_id()
        set_desktop_callbacks(
            pick_folder_cb=self.pick_folder,
            show_window_cb=self.show_window,
        )
        self.start_backend()
        _write_instance_file(self.port)

        self.window = webview.create_window(
            APP_TITLE,
            url=self.url,
            width=1280,
            height=840,
            min_size=(920, 620),
            resizable=True,
            background_color="#0b0f19",
            text_select=True,
        )
        self.window.events.closing += self._on_window_closing

        def _on_ready() -> None:
            _apply_windows_window_chrome(self.ico_path)
            self._start_tray()
            self._start_clipboard_watcher()
            if os.environ.get("ANYLINK_DESKTOP_SMOKE_TEST") == "1":
                def _auto_quit() -> None:
                    time.sleep(2.5)
                    self.quit_app()
                threading.Thread(target=_auto_quit, daemon=True).start()

        try:
            webview.start(
                _on_ready,
                gui="edgechromium" if os.name == "nt" else None,
                icon=str(self.ico_path) if self.ico_path else None,
                debug=False,
            )
        finally:
            self.quit_app()


def main() -> None:
    if _wake_existing_instance():
        sys.exit(0)
    port = int(os.environ.get("ANYLINK_PORT") or _find_free_port(8765))
    desktop = AnyLinkDesktopApp(port=port)
    desktop.run()


if __name__ == "__main__":
    main()
